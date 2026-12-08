/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.security.KeyChain
import android.util.Log
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * BB10 Hub Enterprise Crypto & Identity Helper:
 * 1. Android System `KeyChain` S/MIME certificate alias selector & inspector.
 * 2. Detached CMS / PKCS#7 (`application/pkcs7-signature`) signing hook using `KeyChain.getPrivateKey`
 *    + `java.security.Signature` (`SHA256withRSA` / `SHA256withECDSA`).
 * 3. S/MIME (`pkcs7-signature`) & OpenPGP (`-----BEGIN PGP ...`) message status inspection +
 *    OpenKeychain (`org.sufficientlysecure.keychain` / `org.openintents.openpgp`) handoff check.
 */
object MailCryptoHelper {
    private const val TAG = "MailCryptoHelper"
    private const val OPENKEYCHAIN_PACKAGE = "org.sufficientlysecure.keychain"
    private const val OPENPGP_SERVICE_ACTION = "org.openintents.openpgp.IOpenPgpService2"

    /**
     * Prompts the system Android `KeyChain` certificate picker so the user can bind a personal or
     * enterprise S/MIME signing certificate to an email account.
     */
    fun chooseCertificateAlias(
        activity: Activity,
        preselectedAlias: String?,
        onAliasSelected: (String?) -> Unit,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        try {
            KeyChain.choosePrivateKeyAlias(
                activity,
                { alias ->
                    mainHandler.post { onAliasSelected(alias) }
                },
                null,
                null,
                null,
                -1,
                preselectedAlias?.takeIf { it.isNotBlank() },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "KeyChain.choosePrivateKeyAlias unavailable", t)
            mainHandler.post { onAliasSelected(null) }
        }
    }

    /**
     * Reads human-readable Subject CN & expiration date for a chosen `KeyChain` certificate alias.
     * Must be called on a background thread (`KeyChain.getCertificateChain` blocks).
     */
    fun describeCertificateAlias(context: Context, alias: String): String {
        if (alias.isBlank()) return ""
        return try {
            val chain = KeyChain.getCertificateChain(context.applicationContext, alias)
            val leaf = chain?.firstOrNull() ?: return alias
            val subject = leaf.subjectX500Principal?.name.orEmpty()
            val cn = extractDnAttribute(subject, "CN").ifBlank { alias }
            val expFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            "$cn (exp ${expFmt.format(leaf.notAfter)})"
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to inspect certificate alias=$alias", t)
            alias
        }
    }

    private fun extractDnAttribute(dn: String, key: String): String {
        for (part in dn.split(',')) {
            val trimmed = part.trim()
            if (trimmed.startsWith("$key=", ignoreCase = true)) {
                return trimmed.substring(key.length + 1).trim()
            }
        }
        return ""
    }

    /**
     * Inspects MIME Content-Type and message text for S/MIME or OpenPGP armored blocks.
     */
    fun inspectMessageSecurity(
        rawContentType: String,
        plainBody: String,
        htmlBody: String,
    ): MailSecurityStatus {
        val ct = rawContentType.lowercase(Locale.ROOT)
        if (ct.contains("pkcs7-signature") ||
            ct.contains("pkcs7-mime") ||
            ct.contains("x-pkcs7")
        ) {
            return MailSecurityStatus.SMIME_SIGNED
        }
        if (ct.contains("pgp-signature") ||
            ct.contains("pgp-encrypted") ||
            plainBody.contains("-----BEGIN PGP SIGNED MESSAGE-----") ||
            plainBody.contains("-----BEGIN PGP MESSAGE-----") ||
            htmlBody.contains("-----BEGIN PGP MESSAGE-----")
        ) {
            return MailSecurityStatus.OPENPGP_ARMORED
        }
        return MailSecurityStatus.NONE
    }

    /**
     * Checks whether OpenKeychain (`org.sufficientlysecure.keychain`) or any OpenPGP API provider
     * is installed on the device.
     */
    fun isOpenKeychainAvailable(context: Context): Boolean {
        val pm = context.packageManager
        val pkgInstalled = runCatching {
            pm.getPackageInfo(OPENKEYCHAIN_PACKAGE, 0) != null
        }.getOrDefault(false)
        if (pkgInstalled) return true
        val svcIntent = Intent(OPENPGP_SERVICE_ACTION)
        return runCatching {
            pm.queryIntentServices(svcIntent, 0).isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * Builds a safe `ACTION_SEND` text handoff intent targeting OpenKeychain when available so
     * users can decrypt/verify armored PGP messages in one tap.
     */
    fun buildOpenKeychainDecryptIntent(context: Context, armoredText: String): Intent? {
        if (!isOpenKeychainAvailable(context) || armoredText.isBlank()) return null
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(OPENKEYCHAIN_PACKAGE)
            putExtra(Intent.EXTRA_TEXT, armoredText)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Produces a detached DER-encoded CMS / PKCS#7 `SignedData` signature over [canonicalMimeBytes]
     * using the Android `KeyChain` private key and certificate chain for [alias].
     * Must be invoked on an IO thread.
     */
    fun signMimeDetachedPkcs7(
        context: Context,
        alias: String,
        canonicalMimeBytes: ByteArray,
    ): ByteArray? {
        if (alias.isBlank()) return null
        return try {
            val appCtx = context.applicationContext
            val privateKey: PrivateKey = KeyChain.getPrivateKey(appCtx, alias) ?: return null
            val chain: Array<X509Certificate> = KeyChain.getCertificateChain(appCtx, alias) ?: return null
            val leaf = chain.firstOrNull() ?: return null

            val isEc = privateKey is ECPrivateKey ||
                privateKey.algorithm.equals("EC", ignoreCase = true)
            val jcaAlg = if (isEc) "SHA256withECDSA" else "SHA256withRSA"
            val signatureBytes = Signature.getInstance(jcaAlg).run {
                initSign(privateKey)
                update(canonicalMimeBytes)
                sign()
            }

            buildDetachedCmsSignedDataDer(
                leafCert = leaf,
                certChain = chain,
                signatureBytes = signatureBytes,
                isEcdsa = isEc,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "S/MIME KeyChain detached signing failed for alias=$alias", t)
            null
        }
    }

    // Minimal DER ASN.1 CMS SignedData (RFC 5652) builder for detached SHA-256 signatures
    private fun buildDetachedCmsSignedDataDer(
        leafCert: X509Certificate,
        certChain: Array<X509Certificate>,
        signatureBytes: ByteArray,
        isEcdsa: Boolean,
    ): ByteArray {
        // OIDs:
        // signedData: 1.2.840.113549.1.7.2
        val oidSignedData = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x07, 0x02)
        // data: 1.2.840.113549.1.7.1
        val oidData = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x07, 0x01)
        // sha-256: 2.16.840.1.101.3.4.2.1
        val oidSha256 = byteArrayOf(0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01)
        // rsaEncryption: 1.2.840.113549.1.1.1  OR ecdsa-with-SHA256: 1.2.840.10045.4.3.2
        val oidSigAlg = if (isEcdsa) {
            byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
        } else {
            byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01)
        }

        val sha256AlgId = derTag(0x30, oidSha256 + byteArrayOf(0x05, 0x00))
        val sigAlgId = if (isEcdsa) {
            derTag(0x30, oidSigAlg)
        } else {
            derTag(0x30, oidSigAlg + byteArrayOf(0x05, 0x00))
        }

        val version1 = derInteger(BigInteger.ONE)
        val digestAlgs = derTag(0x31, sha256AlgId)
        val encapContentInfo = derTag(0x30, oidData)

        val certsBuf = ByteArrayOutputStream()
        for (cert in certChain) {
            certsBuf.write(cert.encoded)
        }
        val certificatesImplicit0 = derTag(0xA0, certsBuf.toByteArray())

        val issuerDer = leafCert.issuerX500Principal.encoded
        val serialDer = derInteger(leafCert.serialNumber)
        val issuerAndSerial = derTag(0x30, issuerDer + serialDer)
        val sigOctetString = derTag(0x04, signatureBytes)

        val signerInfo = derTag(
            0x30,
            version1 + issuerAndSerial + sha256AlgId + sigAlgId + sigOctetString,
        )
        val signerInfos = derTag(0x31, signerInfo)

        val signedData = derTag(
            0x30,
            version1 + digestAlgs + encapContentInfo + certificatesImplicit0 + signerInfos,
        )
        return derTag(0x30, oidSignedData + derTag(0xA0, signedData))
    }

    private fun derInteger(value: BigInteger): ByteArray {
        return derTag(0x02, value.toByteArray())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 8)
        out.write(tag)
        val len = content.size
        if (len < 128) {
            out.write(len)
        } else {
            val lenBytes = ArrayList<Int>(4)
            var tmp = len
            while (tmp > 0) {
                lenBytes.add(0, tmp and 0xFF)
                tmp = tmp ushr 8
            }
            out.write(0x80 or lenBytes.size)
            for (b in lenBytes) out.write(b)
        }
        out.write(content)
        return out.toByteArray()
    }
}
