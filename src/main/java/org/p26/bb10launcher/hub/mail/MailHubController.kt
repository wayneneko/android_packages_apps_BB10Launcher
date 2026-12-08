/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.app.ForegroundServiceStartNotAllowedException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.p26.bb10launcher.hub.ExternalMailBridge
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.hub.HubItem
import org.p26.bb10launcher.hub.HubPersistenceTier
import org.p26.bb10launcher.hub.HubSource
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Central BB10 Hub Phase 2 Native Email, IMAP IDLE Push, Smart Folder Filing, Remote Search,
 * and Global Attachment View controller.
 *
 * Implements [ExternalMailBridge] directly so `HubRepository.attachExternalMailBridge(...)`
 * fuses native email messages seamlessly into the unified Hub timeline, Unseen Splat / GPIO LED,
 * Peek counts, search index, and Priority Hub engine.
 */
class MailHubController private constructor(context: Context) : ExternalMailBridge {

    private val appContext: Context = context.applicationContext
    private val db = MailDatabaseHelper(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idleWorkersMutex = Mutex()

    private val _accountsFlow = MutableStateFlow<List<MailAccount>>(emptyList())
    val accountsFlow: StateFlow<List<MailAccount>> = _accountsFlow.asStateFlow()

    private val _mailItems = MutableStateFlow<List<HubItem>>(emptyList())
    override val mailItems: StateFlow<List<HubItem>> = _mailItems.asStateFlow()

    private val _isSyncingFlow = MutableStateFlow(false)
    val isSyncingFlow: StateFlow<Boolean> = _isSyncingFlow.asStateFlow()

    private val idleJobs = ConcurrentHashMap<Long, Job>()
    private var periodicSyncJob: Job? = null

    @Volatile
    private var initialLoadDone: Boolean = false

    @Volatile
    private var isFgsRunning: Boolean = false

    @Volatile
    private var pendingFgsStartOnResume: Boolean = false

    init {
        MailOAuth2Helper.lazyOAuthClientSecretProvider = { accountId ->
            db.getDecryptedOAuthClientSecret(accountId)
        }
        scope.launch {
            reloadStateFromDb()
            initialLoadDone = true
            refreshIdlePushWorkers()
            ensureForegroundServiceState()
            startPeriodicSyncLoop()
            if (_accountsFlow.value.isNotEmpty()) {
                syncAllAccounts(markNewUnreadAsUnseen = false)
            }
        }
    }

    // =========================================================================
    // ExternalMailBridge Implementation
    // =========================================================================

    override fun onMarkRead(itemKey: String, read: Boolean) {
        markMessageRead(itemKey, read)
    }

    override fun onSetFlagged(itemKey: String, flagged: Boolean) {
        setMessageFlagged(itemKey, flagged)
    }

    override fun onDelete(itemKey: String) {
        deleteMessage(itemKey)
    }

    override suspend fun onRefreshAll() {
        syncAllAccounts(markNewUnreadAsUnseen = true)
    }

    // =========================================================================
    // Accounts & Connection Management
    // =========================================================================

    fun getAccounts(): List<MailAccount> = _accountsFlow.value

    fun getCachedAccount(accountId: Long): MailAccount? {
        return _accountsFlow.value.firstOrNull { it.id == accountId }
    }

    fun getAccount(accountId: Long): MailAccount? {
        return _accountsFlow.value.firstOrNull { it.id == accountId } ?: db.getAccountById(accountId)
    }

    suspend fun getAccountAsync(accountId: Long): MailAccount? = withContext(Dispatchers.IO) {
        getAccount(accountId)
    }

    fun getAccountForHubKey(mailKey: String): MailAccount? {
        val parsed = MailKeyCodec.decode(mailKey) ?: return null
        return getAccount(parsed.accountId)
    }

    fun getMessageByHubKey(mailKey: String): MailMessageRecord? {
        val parsed = MailKeyCodec.decode(mailKey) ?: return null
        return db.getMessage(parsed.accountId, parsed.folderPath, parsed.uid)
    }

    suspend fun getMessageByHubKeyAsync(mailKey: String): MailMessageRecord? =
        withContext(Dispatchers.IO) {
            getMessageByHubKey(mailKey)
        }

    fun getDecryptedSecret(accountId: Long): String = db.getDecryptedSecret(accountId)

    internal fun countIdleEnabledAccountsSync(): Int {
        val list = if (initialLoadDone) _accountsFlow.value else db.getAllAccounts()
        return list.count { it.protocol == MailProtocol.IMAP && it.idlePushEnabled }
    }

    fun clearAllUnseen() {
        scope.launch {
            db.clearAllUnseen()
            reloadStateFromDb()
        }
    }

    suspend fun testAccountConnection(account: MailAccount, plainSecret: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val effectiveSecret = plainSecret.ifEmpty {
                    if (account.id > 0L) db.getDecryptedSecret(account.id) else ""
                }
                if (effectiveSecret.isEmpty()) {
                    throw IOException("Password / App Password / Token is empty")
                }
                when (account.protocol) {
                    MailProtocol.IMAP -> {
                        ImapClient(account, effectiveSecret).use { imap ->
                            imap.connectAndAuthenticate()
                            val inbox = imap.selectFolder("INBOX")
                            if (account.smtpHost.isNotBlank()) {
                                SmtpClient(account, effectiveSecret).use { smtp ->
                                    smtp.connectAndAuthenticate()
                                }
                            }
                            "IMAP OK (INBOX: ${inbox.exists}) + SMTP OK"
                        }
                    }
                    MailProtocol.POP3 -> {
                        Pop3Client(account, effectiveSecret).use { pop ->
                            pop.connectAndAuthenticate()
                        }
                        if (account.smtpHost.isNotBlank()) {
                            SmtpClient(account, effectiveSecret).use { smtp ->
                                smtp.connectAndAuthenticate()
                            }
                        }
                        "POP3 OK + SMTP OK"
                    }
                    MailProtocol.JMAP -> {
                        val jmap = JmapClient(account, effectiveSecret)
                        val session = jmap.discoverSession()
                        val folders = jmap.listFolders()
                        "JMAP OK (${folders.size} mailboxes, account=${session.mailAccountId})"
                    }
                }
            }
        }

    suspend fun saveAccount(account: MailAccount, plainSecret: String?): Result<MailAccount> =
        withContext(Dispatchers.IO) {
            runCatching {
                val savedId = db.upsertAccount(account, plainSecret)
                val saved = db.getAccountById(savedId)
                    ?: throw IOException("Failed to load saved mail account id=$savedId")
                if (saved.protocol == MailProtocol.JMAP) {
                    val secret = db.getDecryptedSecret(savedId)
                    if (secret.isNotEmpty()) {
                        runCatching {
                            JmapClient(saved, secret).setVacationResponse(
                                enabled = saved.jmapOutOfOfficeEnabled,
                                textBody = saved.jmapOutOfOfficeBody,
                            )
                        }
                    }
                }
                reloadStateFromDb()
                refreshIdlePushWorkers()
                ensureForegroundServiceState()
                scope.launch {
                    syncAccount(savedId, markNewUnreadAsUnseen = false)
                }
                saved
            }
        }

    suspend fun deleteAccount(accountId: Long) = withContext(Dispatchers.IO) {
        idleWorkersMutex.withLock {
            idleJobs.remove(accountId)?.cancel()
        }
        db.deleteAccount(accountId)
        reloadStateFromDb()
        ensureForegroundServiceState()
    }

    suspend fun queryJmapVacationState(accountId: Long): Result<JmapClient.VacationState> =
        withContext(Dispatchers.IO) {
            runCatching {
                val acc = getAccount(accountId) ?: throw IOException("Account not found")
                val secret = db.getDecryptedSecret(accountId)
                val state = JmapClient(acc, secret).getVacationResponse()
                if (state.supported) {
                    db.updateAccountOutOfOffice(accountId, state.isEnabled, state.textBody)
                    reloadStateFromDb()
                }
                state
            }
        }

    suspend fun updateJmapOutOfOffice(
        accountId: Long,
        enabled: Boolean,
        body: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val acc = getAccount(accountId) ?: throw IOException("Account not found")
            val secret = db.getDecryptedSecret(accountId)
            JmapClient(acc, secret).setVacationResponse(enabled, body)
            db.updateAccountOutOfOffice(accountId, enabled, body)
            reloadStateFromDb()
        }
    }

    // =========================================================================
    // Sync, ForegroundService Lifecycle & Persistent IMAP IDLE Push
    // =========================================================================

    suspend fun syncAllAccounts(markNewUnreadAsUnseen: Boolean = true) = withContext(Dispatchers.IO) {
        val accounts = db.getAllAccounts()
        if (accounts.isEmpty()) {
            reloadStateFromDb()
            return@withContext
        }
        _isSyncingFlow.value = true
        try {
            for (acc in accounts) {
                syncAccountInternal(acc, markNewUnreadAsUnseen)
            }
        } finally {
            _isSyncingFlow.value = false
            reloadStateFromDb()
        }
    }

    suspend fun syncAccount(accountId: Long, markNewUnreadAsUnseen: Boolean = true) =
        withContext(Dispatchers.IO) {
            val acc = db.getAccountById(accountId) ?: return@withContext
            _isSyncingFlow.value = true
            try {
                syncAccountInternal(acc, markNewUnreadAsUnseen)
            } finally {
                _isSyncingFlow.value = false
                reloadStateFromDb()
            }
        }

    private fun syncAccountInternal(account: MailAccount, markNewUnreadAsUnseen: Boolean) {
        val secret = db.getDecryptedSecret(account.id)
        if (secret.isEmpty()) return

        try {
            when (account.protocol) {
                MailProtocol.IMAP -> {
                    ImapClient(account, secret).use { imap ->
                        imap.connectAndAuthenticate()
                        val folders = imap.listFolders()
                        db.replaceFolders(account.id, folders)

                        val inboxFolder = folders.firstOrNull { it.role == MailFolderRole.INBOX }?.fullPath ?: "INBOX"
                        val inboxMsgs = imap.fetchRecentMessages(inboxFolder, limit = 40)
                        db.upsertMessages(account.id, inboxFolder, inboxMsgs, markNewUnreadAsUnseen)

                        val sentFolder = folders.firstOrNull { it.role == MailFolderRole.SENT }?.fullPath
                        if (!sentFolder.isNullOrBlank() && sentFolder != inboxFolder) {
                            val sentMsgs = runCatching { imap.fetchRecentMessages(sentFolder, limit = 15) }
                                .getOrDefault(emptyList())
                            db.upsertMessages(account.id, sentFolder, sentMsgs, markNewUnreadAsUnseen = false)
                        }
                    }
                }
                MailProtocol.POP3 -> {
                    Pop3Client(account, secret).use { pop ->
                        pop.connectAndAuthenticate()
                        db.replaceFolders(
                            account.id,
                            listOf(
                                MailFolder(
                                    accountId = account.id,
                                    fullPath = "INBOX",
                                    displayName = "Inbox",
                                    role = MailFolderRole.INBOX,
                                ),
                            ),
                        )
                        val msgs = pop.fetchRecentMessages(limit = 35)
                        db.upsertMessages(account.id, "INBOX", msgs, markNewUnreadAsUnseen)
                    }
                }
                MailProtocol.JMAP -> {
                    val jmap = JmapClient(account, secret)
                    val folders = jmap.listFolders()
                    db.replaceFolders(account.id, folders)
                    val inbox = folders.firstOrNull { it.role == MailFolderRole.INBOX }
                    val msgs = jmap.fetchMessages(folders = folders, targetFolder = inbox, limit = 45)
                    for ((folderPath, group) in msgs.groupBy { it.folderPath }) {
                        val isInbox = folderPath.equals("INBOX", ignoreCase = true)
                        db.upsertMessages(
                            accountId = account.id,
                            folderPath = folderPath,
                            messages = group,
                            markNewUnreadAsUnseen = markNewUnreadAsUnseen && isInbox,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Mail sync failed for ${account.email}: ${t.message}")
        }
    }

    /**
     * Called strictly by [MailSyncService.onStartCommand] once the FGS has promoted itself to
     * foreground; starts/refreshes IDLE workers WITHOUT re-triggering [ensureForegroundServiceState].
     */
    fun onForegroundServiceStarted() {
        isFgsRunning = true
        pendingFgsStartOnResume = false
        scope.launch {
            refreshIdlePushWorkers()
        }
    }

    /**
     * Called by [MailSyncService.onDestroy] and [MailSyncService.onTimeout] when the FGS stops.
     */
    fun onForegroundServiceStopped(timedOut: Boolean = false) {
        isFgsRunning = false
        if (timedOut) {
            pendingFgsStartOnResume = true
        }
    }

    /**
     * Called when `LauncherActivity` enters `TOP` (`onResume()`), allowing safe FGS promotion or
     * recovery after a background `ForegroundServiceStartNotAllowedException` or 6-hour FGS timeout.
     */
    fun onAppResumed() {
        scope.launch {
            refreshIdlePushWorkers()
            if (!isFgsRunning || pendingFgsStartOnResume) {
                ensureForegroundServiceState()
            }
        }
    }

    fun startBackgroundSyncAndIdle() {
        scope.launch {
            refreshIdlePushWorkers()
            ensureForegroundServiceState()
        }
    }

    fun stopAllIdleLoops() {
        scope.launch {
            idleWorkersMutex.withLock {
                for ((_, job) in idleJobs) {
                    job.cancel()
                }
                idleJobs.clear()
            }
        }
    }

    private fun startPeriodicSyncLoop() {
        if (periodicSyncJob?.isActive == true) return
        periodicSyncJob = scope.launch {
            while (isActive) {
                val accounts = db.getAllAccounts()
                val minIntervalMin = accounts.minOfOrNull { it.syncIntervalMin }?.coerceIn(5, 120) ?: 15
                delay(minIntervalMin * 60_000L)
                if (accounts.isNotEmpty()) {
                    syncAllAccounts(markNewUnreadAsUnseen = true)
                }
            }
        }
    }

    private suspend fun refreshIdlePushWorkers() {
        idleWorkersMutex.withLock {
            val accounts = db.getAllAccounts()
            val eligibleIds = accounts
                .filter { it.protocol == MailProtocol.IMAP && it.idlePushEnabled }
                .map { it.id }
                .toSet()

            val staleIds = idleJobs.keys.filter { it !in eligibleIds }
            for (id in staleIds) {
                idleJobs.remove(id)?.cancel()
            }

            for (acc in accounts) {
                if (acc.id !in eligibleIds) continue
                val existing = idleJobs[acc.id]
                if (existing?.isActive == true) continue
                existing?.cancel()

                val job = scope.launch {
                    var backoffMs = 5_000L
                    while (isActive) {
                        val freshAcc = db.getAccountById(acc.id) ?: break
                        if (freshAcc.protocol != MailProtocol.IMAP || !freshAcc.idlePushEnabled) break
                        val secret = db.getDecryptedSecret(acc.id)
                        if (secret.isEmpty()) break

                        val imap = ImapClient(freshAcc, secret)
                        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                            imap.forceCloseSocket()
                        }
                        try {
                            imap.use { client ->
                                client.connectAndAuthenticate()
                                backoffMs = 5_000L
                                client.runIdlePushLoop(
                                    folderPath = "INBOX",
                                    shouldContinue = { isActive },
                                    onServerChanged = {
                                        syncAccount(freshAcc.id, markNewUnreadAsUnseen = true)
                                    },
                                )
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.w(
                                TAG,
                                "IMAP IDLE disconnected for ${freshAcc.email}: ${t.message}; retry in ${backoffMs}ms",
                            )
                            delay(backoffMs)
                            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                        } finally {
                            cancelHandle?.dispose()
                        }
                    }
                }
                idleJobs[acc.id] = job
            }
        }
    }

    private fun ensureForegroundServiceState() {
        val hasIdleAccount = countIdleEnabledAccountsSync() > 0
        val intent = Intent(appContext, MailSyncService::class.java)
        if (hasIdleAccount) {
            if (isFgsRunning) return
            try {
                appContext.startForegroundService(intent)
                pendingFgsStartOnResume = false
            } catch (notAllowed: ForegroundServiceStartNotAllowedException) {
                pendingFgsStartOnResume = true
                Log.i(TAG, "Deferring MailSyncService FGS promotion until app is foregrounded: ${notAllowed.message}")
            } catch (t: Throwable) {
                pendingFgsStartOnResume = true
                Log.w(TAG, "Unable to start MailSyncService FGS right now: ${t.message}")
            }
        } else {
            pendingFgsStartOnResume = false
            if (isFgsRunning) {
                runCatching { appContext.stopService(intent) }
                isFgsRunning = false
            }
        }
    }

    // =========================================================================
    // Message Mutations (Read / Flag / Delete / Folder Filing / Smart Suggestions)
    // =========================================================================

    fun markMessageRead(mailKey: String, read: Boolean) {
        val parsed = MailKeyCodec.decode(mailKey) ?: return
        scope.launch {
            val msg = db.getMessage(parsed.accountId, parsed.folderPath, parsed.uid)
            db.setMessageRead(parsed.accountId, parsed.folderPath, parsed.uid, read)
            reloadStateFromDb()

            val acc = db.getAccountById(parsed.accountId) ?: return@launch
            val secret = db.getDecryptedSecret(parsed.accountId)
            if (secret.isEmpty()) return@launch
            runCatching {
                when (acc.protocol) {
                    MailProtocol.IMAP -> {
                        ImapClient(acc, secret).use { imap ->
                            imap.connectAndAuthenticate()
                            imap.setFlag(parsed.folderPath, parsed.uid, "\\Seen", read)
                        }
                    }
                    MailProtocol.JMAP -> {
                        val remoteId = msg?.remoteJmapId.orEmpty()
                        if (remoteId.isNotEmpty()) {
                            JmapClient(acc, secret).setEmailKeyword(remoteId, "\$seen", read)
                        }
                    }
                    MailProtocol.POP3 -> Unit
                }
            }.onFailure { Log.w(TAG, "Remote markRead failed: ${it.message}") }
        }
    }

    fun setMessageFlagged(mailKey: String, flagged: Boolean) {
        val parsed = MailKeyCodec.decode(mailKey) ?: return
        scope.launch {
            val msg = db.getMessage(parsed.accountId, parsed.folderPath, parsed.uid)
            db.setMessageFlagged(parsed.accountId, parsed.folderPath, parsed.uid, flagged)
            reloadStateFromDb()

            val acc = db.getAccountById(parsed.accountId) ?: return@launch
            val secret = db.getDecryptedSecret(parsed.accountId)
            if (secret.isEmpty()) return@launch
            runCatching {
                when (acc.protocol) {
                    MailProtocol.IMAP -> {
                        ImapClient(acc, secret).use { imap ->
                            imap.connectAndAuthenticate()
                            imap.setFlag(parsed.folderPath, parsed.uid, "\\Flagged", flagged)
                        }
                    }
                    MailProtocol.JMAP -> {
                        val remoteId = msg?.remoteJmapId.orEmpty()
                        if (remoteId.isNotEmpty()) {
                            JmapClient(acc, secret).setEmailKeyword(remoteId, "\$flagged", flagged)
                        }
                    }
                    MailProtocol.POP3 -> Unit
                }
            }.onFailure { Log.w(TAG, "Remote setFlagged failed: ${it.message}") }
        }
    }

    fun deleteMessage(mailKey: String) {
        val parsed = MailKeyCodec.decode(mailKey) ?: return
        scope.launch {
            val msg = db.getMessage(parsed.accountId, parsed.folderPath, parsed.uid)
            db.deleteMessage(parsed.accountId, parsed.folderPath, parsed.uid)
            reloadStateFromDb()

            val acc = db.getAccountById(parsed.accountId) ?: return@launch
            val secret = db.getDecryptedSecret(parsed.accountId)
            if (secret.isEmpty()) return@launch
            runCatching {
                when (acc.protocol) {
                    MailProtocol.IMAP -> {
                        ImapClient(acc, secret).use { imap ->
                            imap.connectAndAuthenticate()
                            val folders = db.getFolders(acc.id)
                            val trash = folders.firstOrNull { it.role == MailFolderRole.TRASH }?.fullPath
                            if (!trash.isNullOrBlank() && trash != parsed.folderPath) {
                                imap.moveMessage(parsed.folderPath, parsed.uid, trash)
                            } else {
                                imap.deleteMessage(parsed.folderPath, parsed.uid)
                            }
                        }
                    }
                    MailProtocol.POP3 -> {
                        Pop3Client(acc, secret).use { pop ->
                            pop.connectAndAuthenticate()
                            pop.deleteMessageByUid(parsed.uid)
                        }
                    }
                    MailProtocol.JMAP -> {
                        val remoteId = msg?.remoteJmapId.orEmpty()
                        if (remoteId.isNotEmpty()) {
                            val jmap = JmapClient(acc, secret)
                            val trash = db.getFolders(acc.id).firstOrNull { it.role == MailFolderRole.TRASH }
                            if (trash != null && trash.remoteMailboxId.isNotEmpty() && trash.fullPath != parsed.folderPath) {
                                jmap.moveEmailToMailbox(remoteId, trash.remoteMailboxId)
                            } else {
                                jmap.destroyEmail(remoteId)
                            }
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "Remote delete failed: ${it.message}") }
        }
    }

    suspend fun getFoldersForAccount(accountId: Long, forceRefresh: Boolean = false): List<MailFolder> =
        withContext(Dispatchers.IO) {
            val cached = db.getFolders(accountId)
            if (!forceRefresh && cached.isNotEmpty()) return@withContext cached
            val acc = db.getAccountById(accountId) ?: return@withContext cached
            val secret = db.getDecryptedSecret(accountId)
            if (secret.isEmpty()) return@withContext cached

            val fresh = runCatching {
                when (acc.protocol) {
                    MailProtocol.IMAP -> ImapClient(acc, secret).use {
                        it.connectAndAuthenticate()
                        it.listFolders()
                    }
                    MailProtocol.JMAP -> JmapClient(acc, secret).listFolders()
                    MailProtocol.POP3 -> listOf(
                        MailFolder(accountId, "INBOX", "Inbox", MailFolderRole.INBOX),
                    )
                }
            }.getOrDefault(cached)

            if (fresh.isNotEmpty()) {
                db.replaceFolders(accountId, fresh)
            }
            fresh
        }

    fun getSuggestedFolders(
        fromAddress: String,
        accountId: Long? = null,
        limit: Int = 3,
    ): List<MailFolder> {
        val targetAccId = accountId ?: _accountsFlow.value.firstOrNull()?.id ?: return emptyList()
        return getSuggestedFolders(targetAccId, fromAddress, limit)
    }

    fun getSuggestedFolders(
        accountId: Long,
        fromAddress: String,
        limit: Int = 3,
    ): List<MailFolder> {
        val allFolders = db.getFolders(accountId)
        if (allFolders.isEmpty()) return emptyList()
        val folderByPath = allFolders.associateBy { it.fullPath }

        val result = ArrayList<MailFolder>(limit)
        val predictedPaths = db.querySuggestedFolderPaths(accountId, fromAddress, limit)
        for (path in predictedPaths) {
            val f = folderByPath[path]
            if (f != null && result.none { it.fullPath == f.fullPath }) {
                result.add(f)
            }
        }

        if (result.size < limit) {
            allFolders.firstOrNull { it.role == MailFolderRole.ARCHIVE }?.let { arch ->
                if (result.none { it.fullPath == arch.fullPath }) result.add(arch)
            }
        }
        if (result.size < limit) {
            for (custom in allFolders.filter { it.role == MailFolderRole.CUSTOM }) {
                if (result.size >= limit) break
                if (result.none { it.fullPath == custom.fullPath }) result.add(custom)
            }
        }
        return result.take(limit)
    }

    suspend fun moveMessageToFolder(mailKey: String, targetFolder: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val parsed = MailKeyCodec.decode(mailKey)
                    ?: throw IOException("Invalid mail key: $mailKey")
                if (parsed.folderPath == targetFolder) return@runCatching
                val acc = db.getAccountById(parsed.accountId)
                    ?: throw IOException("Account not found")
                val secret = db.getDecryptedSecret(parsed.accountId)
                val msg = db.getMessage(parsed.accountId, parsed.folderPath, parsed.uid)

                when (acc.protocol) {
                    MailProtocol.IMAP -> {
                        ImapClient(acc, secret).use { imap ->
                            imap.connectAndAuthenticate()
                            imap.moveMessage(parsed.folderPath, parsed.uid, targetFolder)
                        }
                    }
                    MailProtocol.JMAP -> {
                        val remoteId = msg?.remoteJmapId.orEmpty()
                        val targetMbox = db.getFolders(acc.id).firstOrNull { it.fullPath == targetFolder }
                        if (remoteId.isNotEmpty() && targetMbox != null && targetMbox.remoteMailboxId.isNotEmpty()) {
                            JmapClient(acc, secret).moveEmailToMailbox(remoteId, targetMbox.remoteMailboxId)
                        }
                    }
                    MailProtocol.POP3 -> {
                        throw IOException("POP3 does not support server folders")
                    }
                }

                if (msg != null) {
                    if (msg.fromAddress.isNotBlank()) {
                        db.recordFolderFiling(acc.id, msg.fromAddress, targetFolder)
                    }
                    db.deleteMessage(acc.id, parsed.folderPath, parsed.uid)
                    db.upsertMessages(
                        accountId = acc.id,
                        folderPath = targetFolder,
                        messages = listOf(msg.copy(folderPath = targetFolder, isRead = true)),
                        markNewUnreadAsUnseen = false,
                    )
                }
                reloadStateFromDb()
            }
        }

    // =========================================================================
    // Outbound Send & Remote Server Search (`UID SEARCH` / JMAP `Email/query`)
    // =========================================================================

    suspend fun sendMail(draft: OutgoingMailDraft): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val acc = db.getAccountById(draft.accountId)
                ?: throw IOException("Sending account not configured")
            val secret = db.getDecryptedSecret(acc.id)
            if (secret.isEmpty()) {
                throw IOException("Missing credentials for ${acc.email}")
            }

            if (acc.protocol == MailProtocol.JMAP && acc.smtpHost.isBlank()) {
                val folders = getFoldersForAccount(acc.id)
                JmapClient(acc, secret).sendDraftViaJmapOrSmtp(appContext, draft, folders)
            } else {
                SmtpClient(acc, secret).use { smtp ->
                    smtp.connectAndAuthenticate()
                    smtp.sendDraft(appContext, draft)
                }
            }

            scope.launch {
                delay(1500L)
                syncAccount(acc.id, markNewUnreadAsUnseen = false)
            }
            Unit
        }
    }

    suspend fun sendQuickReply(mailKey: String, replyText: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val msg = getMessageByHubKey(mailKey)
                ?: return@withContext Result.failure(IOException("Original email not found"))
            val acc = getAccount(msg.accountId)
                ?: return@withContext Result.failure(IOException("Account not found"))
            val targetAddr = msg.fromAddress.ifBlank {
                return@withContext Result.failure(IOException("No reply address"))
            }
            val subj = if (msg.subject.startsWith("Re:", ignoreCase = true)) {
                msg.subject
            } else {
                "Re: ${msg.subject}"
            }
            val bodyWithSig = if (acc.signature.isNotBlank()) {
                "$replyText\n\n-- \n${acc.signature}"
            } else {
                replyText
            }
            val refs = listOf(msg.references, msg.messageIdHeader)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            sendMail(
                OutgoingMailDraft(
                    accountId = acc.id,
                    toList = listOf(targetAddr),
                    subject = subj,
                    plainBody = bodyWithSig,
                    inReplyTo = msg.messageIdHeader.ifBlank { null },
                    references = refs.ifBlank { null },
                ),
            )
        }

    suspend fun searchRemoteServer(
        query: String,
        accountId: Long? = null,
    ): List<MailMessageRecord> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val targets = if (accountId != null) {
            listOfNotNull(db.getAccountById(accountId))
        } else {
            db.getAllAccounts()
        }
        val combined = ArrayList<MailMessageRecord>()

        for (acc in targets) {
            val secret = db.getDecryptedSecret(acc.id)
            if (secret.isEmpty()) continue
            val found = runCatching {
                when (acc.protocol) {
                    MailProtocol.IMAP -> {
                        ImapClient(acc, secret).use { imap ->
                            imap.connectAndAuthenticate()
                            imap.searchRemote("INBOX", trimmed, maxResults = 30)
                        }
                    }
                    MailProtocol.JMAP -> {
                        val jmap = JmapClient(acc, secret)
                        val folders = db.getFolders(acc.id).ifEmpty { jmap.listFolders() }
                        jmap.fetchMessages(folders, targetFolder = null, textQuery = trimmed, limit = 30)
                    }
                    MailProtocol.POP3 -> emptyList()
                }
            }.getOrElse { err ->
                Log.w(TAG, "Remote search failed on ${acc.email}: ${err.message}")
                emptyList()
            }

            if (found.isNotEmpty()) {
                for ((folderPath, group) in found.groupBy { it.folderPath }) {
                    db.upsertMessages(acc.id, folderPath, group, markNewUnreadAsUnseen = false)
                }
                combined.addAll(found)
            }
        }

        if (combined.isNotEmpty()) {
            reloadStateFromDb()
        }
        combined.sortedByDescending { it.timestampMs }
    }

    suspend fun searchRemoteServerAsHubItems(
        query: String,
        accountId: Long? = null,
    ): List<HubItem> {
        val records = searchRemoteServer(query, accountId)
        val accountsById = _accountsFlow.value.associateBy { it.id }
        val myUserId = Process.myUserHandle().identifier
        return records.mapNotNull { rec ->
            val acc = accountsById[rec.accountId] ?: db.getAccountById(rec.accountId) ?: return@mapNotNull null
            mapToHubItem(acc, rec, myUserId)
        }
    }

    // =========================================================================
    // Private FileProvider Attachment Download & Scoped Hub Attachment Indexer
    // =========================================================================

    suspend fun downloadMailAttachment(
        accountId: Long,
        folderPath: String,
        uid: Long,
        partId: String,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val msg = db.getMessage(accountId, folderPath, uid)
                ?: throw IOException("Message not found")
            val att = msg.attachments.firstOrNull { it.partId == partId }
                ?: msg.attachments.firstOrNull()
                ?: throw IOException("Attachment metadata not found")

            val attachmentsRoot = File(appContext.filesDir, "mail_attachments").apply { mkdirs() }
            val rootCanonical = attachmentsRoot.canonicalPath

            val existingLocalFile = att.localPath?.let { path ->
                val f = File(path)
                if (f.isFile && f.length() > 0L && f.canonicalPath.startsWith(rootCanonical)) f else null
            }
            if (existingLocalFile != null) {
                return@runCatching FileProvider.getUriForFile(
                    appContext,
                    fileProviderAuthority(),
                    existingLocalFile,
                )
            }

            val acc = db.getAccountById(accountId) ?: throw IOException("Account not found")
            val secret = db.getDecryptedSecret(accountId)
            val bytes = when (acc.protocol) {
                MailProtocol.IMAP -> ImapClient(acc, secret).use { imap ->
                    imap.connectAndAuthenticate()
                    imap.downloadAttachmentBytes(folderPath, uid, att.partId)
                }
                MailProtocol.POP3 -> Pop3Client(acc, secret).use { pop ->
                    pop.connectAndAuthenticate()
                    pop.downloadAttachmentBytes(uid, att.partId)
                }
                MailProtocol.JMAP -> {
                    val blobId = att.remoteBlobId.orEmpty()
                    JmapClient(acc, secret).downloadBlob(blobId, att.fileName, att.mimeType)
                }
            } ?: throw IOException("Failed to download attachment bytes from server")

            val cacheDir = File(attachmentsRoot, "$accountId/$uid").apply { mkdirs() }
            val safeName = sanitizeAttachmentFileName(att.fileName, att.partId)
            val localFile = File(cacheDir, safeName)
            localFile.writeBytes(bytes)

            val privateProviderUri = FileProvider.getUriForFile(
                appContext,
                fileProviderAuthority(),
                localFile,
            )

            db.updateAttachmentCache(
                accountId = accountId,
                folderPath = folderPath,
                uid = uid,
                partId = att.partId,
                localPath = localFile.absolutePath,
                contentUri = privateProviderUri.toString(),
            )
            privateProviderUri
        }
    }

    private fun fileProviderAuthority(): String = "${appContext.packageName}.fileprovider"

    private fun sanitizeAttachmentFileName(rawFileName: String, partId: String): String {
        val cleaned = rawFileName
            .replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5 ()]"), "_")
            .trim()
            .trimStart('.')
        val safePart = partId.replace(Regex("[^a-zA-Z0-9._\\-]"), "_").ifBlank { "1" }
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
            "attachment_$safePart"
        } else {
            cleaned
        }
    }

    /**
     * Scoped Phase 2 Global Attachment Indexer covering Native Email attachments, MMS media parts,
     * and Hub-saved / Bluetooth received attachments.
     */
    suspend fun queryAllHubAttachments(
        category: String? = null,
        query: String = "",
    ): List<HubAttachmentEntry> = withContext(Dispatchers.IO) {
        val entries = ArrayList<HubAttachmentEntry>()
        val accountsById = db.getAllAccounts().associateBy { it.id }
        val attachmentsRootCanonical = runCatching {
            File(appContext.filesDir, "mail_attachments").canonicalPath
        }.getOrDefault("")

        // 1. Native Email attachments (stored privately under filesDir/mail_attachments via FileProvider)
        for (msg in db.queryMessagesWithAttachments()) {
            val acc = accountsById[msg.accountId]
            val accLabel = acc?.displayName?.ifBlank { acc.email } ?: "Email"
            val accColor = acc?.colorArgb ?: BB10AccountColors.CYAN
            for (att in msg.attachments) {
                val cat = AttachmentCategorizer.categorize(att.fileName, att.mimeType)
                val localFile = att.localPath?.let { p ->
                    val f = File(p)
                    if (f.isFile && f.length() > 0L &&
                        (attachmentsRootCanonical.isEmpty() || f.canonicalPath.startsWith(attachmentsRootCanonical))
                    ) {
                        f
                    } else {
                        null
                    }
                }
                val resolvedUri = if (localFile != null) {
                    runCatching {
                        FileProvider.getUriForFile(appContext, fileProviderAuthority(), localFile).toString()
                    }.getOrNull() ?: att.contentUri
                } else {
                    att.contentUri?.takeIf { it.startsWith("content://${fileProviderAuthority()}") }
                }
                entries.add(
                    HubAttachmentEntry(
                        id = "mail_att:${msg.accountId}:${msg.folderPath}:${msg.uid}:${att.partId}",
                        fileName = att.fileName,
                        mimeType = att.mimeType,
                        sizeBytes = att.sizeBytes,
                        timestampMs = msg.timestampMs,
                        category = cat,
                        source = HubAttachmentSource.MAIL,
                        sourceLabel = accLabel,
                        senderOrOwner = msg.fromName.ifBlank { msg.fromAddress.ifBlank { msg.subject } },
                        accountColorArgb = accColor,
                        contentUri = resolvedUri,
                        localFilePath = localFile?.absolutePath,
                        mailAccountId = msg.accountId,
                        mailFolderPath = msg.folderPath,
                        mailUid = msg.uid,
                        mailPartId = att.partId,
                        isDownloaded = localFile != null && !resolvedUri.isNullOrBlank(),
                    ),
                )
            }
        }

        // 2. MMS media parts (`content://mms/part`)
        runCatching {
            val partUri = Uri.parse("content://mms/part")
            appContext.contentResolver.query(
                partUri,
                arrayOf("_id", "mid", "ct", "name", "cl", "_data"),
                "ct IS NOT NULL AND ct != 'text/plain' AND ct != 'application/smil'",
                null,
                "_id DESC",
            )?.use { c ->
                var count = 0
                while (c.moveToNext() && count < 100) {
                    val partId = c.getLong(0)
                    val mime = c.getString(2).orEmpty()
                    val name = c.getString(3)
                        ?: c.getString(4)
                        ?: "mms_$partId.${mime.substringAfter('/', "dat")}"
                    val dataPath = c.getString(5)
                    val size = dataPath?.let { runCatching { File(it).length() }.getOrDefault(0L) } ?: 0L
                    val itemUri = ContentUris.withAppendedId(partUri, partId).toString()
                    entries.add(
                        HubAttachmentEntry(
                            id = "mms_part:$partId",
                            fileName = name,
                            mimeType = mime,
                            sizeBytes = size,
                            timestampMs = System.currentTimeMillis() - count * 60_000L,
                            category = AttachmentCategorizer.categorize(name, mime),
                            source = HubAttachmentSource.MMS,
                            sourceLabel = "MMS",
                            senderOrOwner = "MMS",
                            accountColorArgb = 0xFFD9A31E.toInt(),
                            contentUri = itemUri,
                            isDownloaded = true,
                        ),
                    )
                    count++
                }
            }
        }

        // 3. Hub-saved & Bluetooth received files only (no indiscriminate scan of unrelated downloads)
        runCatching {
            appContext.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.MIME_TYPE,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.DATE_MODIFIED,
                    MediaStore.Downloads.RELATIVE_PATH,
                ),
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? OR " +
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? OR " +
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("%BB10Hub%", "%bluetooth%", "%Bluetooth%"),
                "${MediaStore.Downloads.DATE_MODIFIED} DESC",
            )?.use { c ->
                var count = 0
                while (c.moveToNext() && count < 100) {
                    val id = c.getLong(0)
                    val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    val mime = c.getString(2).orEmpty().ifBlank { "application/octet-stream" }
                    val size = c.getLong(3)
                    val dateSec = c.getLong(4)
                    val relPath = c.getString(5).orEmpty()
                    val isBt = relPath.contains("bluetooth", ignoreCase = true)
                    val uriStr = ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        id,
                    ).toString()

                    entries.add(
                        HubAttachmentEntry(
                            id = "hub_dl:$id",
                            fileName = name,
                            mimeType = mime,
                            sizeBytes = size,
                            timestampMs = if (dateSec > 0L) dateSec * 1000L else System.currentTimeMillis(),
                            category = AttachmentCategorizer.categorize(name, mime),
                            source = if (isBt) HubAttachmentSource.BLUETOOTH else HubAttachmentSource.DOWNLOAD,
                            sourceLabel = if (isBt) "Bluetooth" else "BB10 Hub",
                            senderOrOwner = relPath.trim('/'),
                            accountColorArgb = BB10AccountColors.CYAN,
                            contentUri = uriStr,
                            isDownloaded = true,
                        ),
                    )
                    count++
                }
            }
        }

        val normCat = category?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val normQuery = query.trim().lowercase(Locale.ROOT)

        entries.asSequence()
            .filter { entry ->
                when (normCat) {
                    "", "ALL", "全部" -> true
                    "PDF_DOC", "DOCUMENT", "PDF" ->
                        entry.category == HubAttachmentCategory.PDF ||
                            entry.category == HubAttachmentCategory.DOCUMENT
                    "SPREADSHEET" -> entry.category == HubAttachmentCategory.SPREADSHEET
                    "IMAGE" -> entry.category == HubAttachmentCategory.IMAGE
                    "ARCHIVE_OTHER", "ARCHIVE", "AUDIO_OTHER" ->
                        entry.category == HubAttachmentCategory.ARCHIVE ||
                            entry.category == HubAttachmentCategory.AUDIO_OTHER
                    else -> entry.category.name == normCat
                }
            }
            .filter { entry ->
                if (normQuery.isEmpty()) {
                    true
                } else {
                    entry.fileName.lowercase(Locale.ROOT).contains(normQuery) ||
                        entry.senderOrOwner.lowercase(Locale.ROOT).contains(normQuery) ||
                        entry.sourceLabel.lowercase(Locale.ROOT).contains(normQuery)
                }
            }
            .sortedByDescending { it.timestampMs }
            .toList()
    }

    suspend fun queryGlobalAttachments(
        category: String? = null,
        query: String = "",
    ): List<HubAttachmentEntry> = queryAllHubAttachments(category, query)

    // =========================================================================
    // Internal State Mapping -> StateFlow<List<HubItem>>
    // =========================================================================

    private fun reloadStateFromDb() {
        val accounts = db.getAllAccounts()
        _accountsFlow.value = accounts
        if (accounts.isEmpty()) {
            _mailItems.value = emptyList()
            return
        }
        val accountsById = accounts.associateBy { it.id }
        val messages = db.queryTimelineMessages(limit = 500)
        val myUserId = Process.myUserHandle().identifier

        val mapped = messages.mapNotNull { msg ->
            val acc = accountsById[msg.accountId] ?: return@mapNotNull null
            mapToHubItem(acc, msg, myUserId)
        }
        _mailItems.value = mapped
    }

    private fun mapToHubItem(
        account: MailAccount,
        msg: MailMessageRecord,
        userId: Int,
    ): HubItem {
        val isSelfSent = msg.fromAddress.equals(account.email, ignoreCase = true) ||
            msg.folderPath.contains("sent", ignoreCase = true) ||
            msg.folderPath.contains("已发送")
        val isInbox = msg.folderPath.equals("INBOX", ignoreCase = true)

        val rowTitle = if (isSelfSent && msg.toList.isNotEmpty()) {
            msg.toList.first()
        } else {
            msg.fromName.ifBlank { msg.fromAddress.ifBlank { account.email } }
        }
        val subjectLine = msg.subject.ifBlank { "(No Subject)" }
        val previewBody = if (msg.snippet.isNotBlank()) {
            "$subjectLine — ${msg.snippet}"
        } else {
            subjectLine
        }

        val fullDetailText = buildFullDetailText(msg, subjectLine)

        return HubItem(
            id = msg.hubKey,
            source = HubSource.NOTIFICATION,
            category = HubCategory.EMAIL,
            packageName = appContext.packageName,
            appName = account.displayName.ifBlank { account.email },
            userId = userId,
            title = rowTitle,
            body = previewBody,
            fullBody = fullDetailText,
            subText = "${account.displayName.ifBlank { account.email }} • ${ImapClient.decodeModifiedUtf7(msg.folderPath)}",
            timestampMs = msg.timestampMs,
            isRead = msg.isRead,
            isUnseen = msg.isUnseen,
            isPriority = msg.isHighImportance,
            persistenceTier = HubPersistenceTier.PERSIST_CONVERSATION,
            isActiveNotification = false,
            isIncoming = !isSelfSent,
            contactAddress = msg.fromAddress.ifBlank { null },
            canInlineReply = true,
            isFlagged = msg.isFlagged,
            isFiled = !isInbox && !isSelfSent,
            hasAttachments = msg.attachments.isNotEmpty(),
            hasHighImportanceHeader = msg.isHighImportance,
            accountColorArgb = account.colorArgb,
            folderName = ImapClient.decodeModifiedUtf7(msg.folderPath),
        )
    }

    private fun buildFullDetailText(
        msg: MailMessageRecord,
        subjectLine: String,
    ): String {
        val sb = StringBuilder()
        sb.append(subjectLine).append("\n")
        val fromDisp = if (msg.fromName.isNotBlank() && msg.fromAddress.isNotBlank() && msg.fromName != msg.fromAddress) {
            "${msg.fromName} <${msg.fromAddress}>"
        } else {
            msg.fromAddress.ifBlank { msg.fromName }
        }
        if (fromDisp.isNotBlank()) {
            sb.append("From: ").append(fromDisp).append("\n")
        }
        if (msg.toList.isNotEmpty()) {
            sb.append("To: ").append(msg.toList.joinToString(", ")).append("\n")
        }
        if (msg.ccList.isNotEmpty()) {
            sb.append("Cc: ").append(msg.ccList.joinToString(", ")).append("\n")
        }
        when (msg.securityStatus) {
            MailSecurityStatus.SMIME_SIGNED ->
                sb.append("[S/MIME Signed Message (Unverified)]\n")
            MailSecurityStatus.OPENPGP_ARMORED ->
                sb.append("[OpenPGP Signed / Encrypted Message]\n")
            MailSecurityStatus.NONE -> Unit
        }
        if (msg.attachments.isNotEmpty()) {
            sb.append("Attachments (${msg.attachments.size}): ")
            sb.append(msg.attachments.joinToString(", ") { "${it.fileName} (${formatBytes(it.sizeBytes)})" })
            sb.append("\n")
        }
        sb.append("\n")
        val readableBody = msg.plainBody.ifBlank {
            if (msg.htmlBody.isNotBlank()) MimeParserAndBuilder.htmlToReadableText(msg.htmlBody)
            else msg.snippet
        }
        sb.append(readableBody)
        return sb.toString().trim()
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        return String.format(Locale.US, "%.1f MB", kb / 1024.0)
    }

    companion object {
        private const val TAG = "MailHubController"

        @Volatile
        private var instance: MailHubController? = null

        fun getInstance(context: Context): MailHubController {
            return instance ?: synchronized(this) {
                instance ?: MailHubController(context.applicationContext).also { instance = it }
            }
        }
    }
}
