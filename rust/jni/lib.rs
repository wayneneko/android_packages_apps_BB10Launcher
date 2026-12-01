// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Thin, panic-safe JNI entrypoint layer (`libbb10_core_jni.so`) bridging
//! `org.p26.bb10launcher.nativecore.BB10NativeCore` to `bb10_core` via compact
//! Little-Endian binary wire buffers.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::sync::Once;

use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;

static LOGGER_INIT: Once = Once::new();

fn ensure_initialized() {
    LOGGER_INIT.call_once(|| {
        #[cfg(target_os = "android")]
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("BB10RustCore"),
        );
        bb10_core::init_core();
        log::info!("BB10RustCore JNI bridge initialized");
    });
}

/// Initializes Android logcat routing (`Tag = "BB10RustCore"`) and warms up the native engine.
#[no_mangle]
pub extern "system" fn Java_org_p26_bb10launcher_nativecore_BB10NativeCore_nativeInit<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        ensure_initialized();
    }));
}

/// Executes a binary wire operation identified by `op_code` on `payload` and returns
/// a binary wire response `jbyteArray` (or `null` on unrecoverable JNI allocation error).
#[no_mangle]
pub extern "system" fn Java_org_p26_bb10launcher_nativecore_BB10NativeCore_nativeCallWire<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    op_code: jint,
    payload: JByteArray<'local>,
) -> jbyteArray {
    let outcome = catch_unwind(AssertUnwindSafe(|| -> jbyteArray {
        ensure_initialized();

        if payload.is_null() {
            let err_frame = bb10_core::encode_error_frame();
            return env
                .byte_array_from_slice(&err_frame)
                .map(|arr| arr.into_raw())
                .unwrap_or(ptr::null_mut());
        }

        let req_bytes = match env.convert_byte_array(&payload) {
            Ok(bytes) => bytes,
            Err(err) => {
                log::error!("convert_byte_array failed for op={}: {}", op_code, err);
                return ptr::null_mut();
            }
        };

        let resp_bytes = bb10_core::handle_wire_call(op_code, &req_bytes);
        match env.byte_array_from_slice(&resp_bytes) {
            Ok(arr) => arr.into_raw(),
            Err(err) => {
                log::error!("byte_array_from_slice failed for op={}: {}", op_code, err);
                ptr::null_mut()
            }
        }
    }));

    match outcome {
        Ok(array_ptr) => array_ptr,
        Err(_) => {
            log::error!(
                "Caught panic across JNI boundary in nativeCallWire(op={})",
                op_code
            );
            ptr::null_mut()
        }
    }
}
