use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jstring};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use zeroize::Zeroizing;

use crate::crypto::{
    compute_sync_key_id_internal, constant_time_eq_internal, decrypt_from_sync_internal,
    derive_key_argon2, encrypt_for_sync_internal, generate_pin_hash_internal,
    generate_random_key_internal, lock_database_internal, sha256_hex_internal,
    unlock_with_biometric_internal, unwrap_sync_envelope_internal, verify_and_unlock_internal,
    wrap_sync_envelope_internal, MAX_JNI_INPUT_BYTES,
};
use crate::dashboard_metrics::{
    classify_birth_control_internal, compute_cycle_stats_json_internal,
    compute_dashboard_snapshot_internal,
};
use crate::domain::{
    analyze_cycle_history_internal, calculate_next_cycle_contextual_native_internal,
    calculate_next_cycle_native_internal, calculate_phase_internal,
    get_partner_permissions_internal, save_partner_permissions_internal, PartnerPermissions,
};
use crate::symptom_cycle::analyze_symptom_cycle_native_internal;
use crate::sync_codec::{build_partner_payload_internal, validate_sync_payload_internal};
use crate::validation::sanitize_entry_input_internal;

fn jstring_to_bounded_string(env: &mut JNIEnv, jstr: &JString) -> Result<String, &'static str> {
    if jstr.is_null() {
        return Err("JNI string is null");
    }
    let s: String = env
        .get_string(jstr)
        .map_err(|_| "Failed to get JNI string")?
        .into();
    if s.len() > MAX_JNI_INPUT_BYTES {
        return Err("JNI input exceeds size limit");
    }
    Ok(s)
}

fn jbytearray_to_bounded_vec(env: &JNIEnv, arr: &JByteArray) -> Result<Vec<u8>, &'static str> {
    if arr.is_null() {
        return Err("JNI byte array is null");
    }
    let len = env
        .get_array_length(arr)
        .map_err(|_| "Failed to read JNI byte array length")?;
    let Ok(len_usize) = usize::try_from(len) else {
        return Err("JNI byte array length invalid");
    };
    if len_usize > MAX_JNI_INPUT_BYTES {
        return Err("JNI byte array length exceeds limit");
    }
    env.convert_byte_array(arr)
        .map_err(|_| "Failed to convert JNI byte array")
}

#[allow(clippy::needless_pass_by_value)]
fn with_jni_json_io<F>(mut env: JNIEnv, jstr: JString, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv, &str) -> String,
{
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(input) = jstring_to_bounded_string(&mut env, &jstr) else {
            return std::ptr::null_mut();
        };
        let output = f(&mut env, &input);
        match env.new_string(output) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[allow(clippy::needless_pass_by_value)]
fn with_jni_bytes_io<F>(env: JNIEnv, arr: JByteArray, f: F) -> jbyteArray
where
    F: FnOnce(&JNIEnv, &[u8]) -> Zeroizing<Vec<u8>>,
{
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw) = jbytearray_to_bounded_vec(&env, &arr) else {
            return std::ptr::null_mut();
        };
        let input = Zeroizing::new(raw);
        let output = f(&env, &input);
        if output.is_empty() {
            return std::ptr::null_mut();
        }
        match env.byte_array_from_slice(&output) {
            Ok(jarr) => jarr.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[allow(clippy::needless_pass_by_value)]
fn run_sync_crypto_jni(
    mut env: JNIEnv,
    data_json: JString,
    shared_key_base64: JString,
    transform_fn: impl FnOnce(&str, &str) -> Zeroizing<String>,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw_data) = jstring_to_bounded_string(&mut env, &data_json) else {
            return std::ptr::null_mut();
        };
        let data = Zeroizing::new(raw_data);
        let Ok(raw_key) = jstring_to_bounded_string(&mut env, &shared_key_base64) else {
            return std::ptr::null_mut();
        };
        let key = Zeroizing::new(raw_key);
        let result = transform_fn(&data, &key);
        match env.new_string(&*result) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_calculate_1cycle_1phase(
    env: JNIEnv,
    _class: JClass,
    last_period_date: JString,
    avg_cycle_length: i32,
) -> jstring {
    with_jni_json_io(env, last_period_date, |_env, date_str| {
        let today = jiff::Zoned::now().date();
        calculate_phase_internal(date_str, avg_cycle_length, today)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_analyze_1cycle_1history(
    env: JNIEnv,
    _class: JClass,
    dates_csv: JString,
) -> jstring {
    with_jni_json_io(env, dates_csv, |_env, csv_str| {
        analyze_cycle_history_internal(csv_str)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_generate_1pin_1hash(
    env: JNIEnv,
    _class: JClass,
    pin: JByteArray,
) -> jbyteArray {
    with_jni_bytes_io(env, pin, |_env, pin_bytes| {
        let Ok(pin_str) = std::str::from_utf8(pin_bytes) else {
            return Zeroizing::new(Vec::new());
        };
        Zeroizing::new(generate_pin_hash_internal(pin_str))
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_verify_1and_1unlock(
    env: JNIEnv,
    _class: JClass,
    pin_hash: JByteArray,
    input_pin: JByteArray,
    derivation_salt: JByteArray,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw_hash) = jbytearray_to_bounded_vec(&env, &pin_hash) else {
            return 0;
        };
        let hash_bytes = Zeroizing::new(raw_hash);
        let Ok(raw_pin) = jbytearray_to_bounded_vec(&env, &input_pin) else {
            return 0;
        };
        let pin_bytes = Zeroizing::new(raw_pin);
        let Ok(raw_salt) = jbytearray_to_bounded_vec(&env, &derivation_salt) else {
            return 0;
        };
        let salt_bytes = Zeroizing::new(raw_salt);
        let unlocked = std::str::from_utf8(&pin_bytes)
            .is_ok_and(|pin_str| verify_and_unlock_internal(&hash_bytes, pin_str, &salt_bytes));
        u8::from(unlocked)
    }))
    .unwrap_or(0)
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_derive_1key(
    env: JNIEnv,
    _class: JClass,
    pin: JByteArray,
    derivation_salt: JByteArray,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw_pin) = jbytearray_to_bounded_vec(&env, &pin) else {
            return std::ptr::null_mut();
        };
        let pin_bytes = Zeroizing::new(raw_pin);
        let Ok(raw_salt) = jbytearray_to_bounded_vec(&env, &derivation_salt) else {
            return std::ptr::null_mut();
        };
        let salt_bytes = Zeroizing::new(raw_salt);
        let Ok(pin_str) = std::str::from_utf8(&pin_bytes) else {
            return std::ptr::null_mut();
        };
        let derived = derive_key_argon2(pin_str, &salt_bytes);
        if derived.is_empty() {
            return std::ptr::null_mut();
        }
        match env.byte_array_from_slice(&derived) {
            Ok(arr) => arr.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_unlock_1with_1biometric(
    env: JNIEnv,
    _class: JClass,
    key_bytes: JByteArray,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw_bytes) = jbytearray_to_bounded_vec(&env, &key_bytes) else {
            return 0;
        };
        let bytes = Zeroizing::new(raw_bytes);
        u8::from(unlock_with_biometric_internal(&bytes))
    }))
    .unwrap_or(0)
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_lock_1database(_env: JNIEnv, _class: JClass) {
    let _ = catch_unwind(AssertUnwindSafe(lock_database_internal));
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_save_1partner_1permissions(
    _env: JNIEnv,
    _class: JClass,
    share_cycle_phase: jboolean,
    share_flow_intensity: jboolean,
    share_symptoms_moods: jboolean,
    share_birth_control: jboolean,
    share_pregnancy_tests: jboolean,
    share_sexual_activity: jboolean,
    share_notes: jboolean,
    share_reminders: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let perms = PartnerPermissions {
            share_cycle_phase: share_cycle_phase != 0,
            share_flow_intensity: share_flow_intensity != 0,
            share_symptoms_moods: share_symptoms_moods != 0,
            share_birth_control: share_birth_control != 0,
            share_pregnancy_tests: share_pregnancy_tests != 0,
            share_sexual_activity: share_sexual_activity != 0,
            share_notes: share_notes != 0,
            share_reminders: share_reminders != 0,
        };
        save_partner_permissions_internal(perms);
    }));
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_get_1partner_1permissions_1json(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let perms = get_partner_permissions_internal();
        let json = serde_json::to_string(&perms).unwrap_or_default();
        match env.new_string(json) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_generate_1random_1key(
    env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let key = generate_random_key_internal();
        match env.byte_array_from_slice(&key) {
            Ok(arr) => arr.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_calculateNextCycleNative(
    env: JNIEnv,
    _class: JClass,
    history_json: JString,
) -> jstring {
    with_jni_json_io(env, history_json, |_env, history_str| {
        calculate_next_cycle_native_internal(history_str)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_calculate_1next_1cycle_1contextual(
    env: JNIEnv,
    _class: JClass,
    request_json: JString,
) -> jstring {
    with_jni_json_io(env, request_json, |_env, json| {
        calculate_next_cycle_contextual_native_internal(json)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_analyze_1symptom_1cycle(
    mut env: JNIEnv,
    _class: JClass,
    history_json: JString,
    latest_bleeding_date: JString,
    prior_cycle_length: i32,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(history_str) = jstring_to_bounded_string(&mut env, &history_json) else {
            return std::ptr::null_mut();
        };
        let bleed_str = if latest_bleeding_date.is_null() {
            String::new()
        } else {
            jstring_to_bounded_string(&mut env, &latest_bleeding_date).unwrap_or_default()
        };
        let output =
            analyze_symptom_cycle_native_internal(&history_str, &bleed_str, prior_cycle_length);
        match env.new_string(output) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_encrypt_1for_1sync(
    env: JNIEnv,
    _class: JClass,
    payload_json: JString,
    shared_key_base64: JString,
) -> jstring {
    run_sync_crypto_jni(env, payload_json, shared_key_base64, |p, k| {
        Zeroizing::new(encrypt_for_sync_internal(p, k).unwrap_or_default())
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_decrypt_1from_1sync(
    env: JNIEnv,
    _class: JClass,
    encrypted_base64: JString,
    shared_key_base64: JString,
) -> jstring {
    run_sync_crypto_jni(env, encrypted_base64, shared_key_base64, |e, k| {
        decrypt_from_sync_internal(e, k).unwrap_or_default()
    })
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct UnwrappedEnvelopeJson {
    key_id: Option<String>,
    ciphertext: String,
}

fn bytes_to_jstring(env: &JNIEnv, arr: &JByteArray, f: impl FnOnce(&[u8]) -> String) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let raw = jbytearray_to_bounded_vec(env, arr).ok()?;
        let bytes = Zeroizing::new(raw);
        env.new_string(f(&bytes)).ok().map(JString::into_raw)
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_sha256_1hex(
    env: JNIEnv,
    _class: JClass,
    input: JByteArray,
) -> jstring {
    bytes_to_jstring(&env, &input, sha256_hex_internal)
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_compute_1sync_1key_1id(
    env: JNIEnv,
    _class: JClass,
    key_bytes: JByteArray,
) -> jstring {
    bytes_to_jstring(&env, &key_bytes, compute_sync_key_id_internal)
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_constant_1time_1equals(
    mut env: JNIEnv,
    _class: JClass,
    a: JString,
    b: JString,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw_a) = jstring_to_bounded_string(&mut env, &a) else {
            return 0;
        };
        let a_str = Zeroizing::new(raw_a);
        let Ok(raw_b) = jstring_to_bounded_string(&mut env, &b) else {
            return 0;
        };
        let b_str = Zeroizing::new(raw_b);
        u8::from(constant_time_eq_internal(a_str.as_bytes(), b_str.as_bytes()))
    }))
    .unwrap_or(0)
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_wrap_1sync_1envelope(
    mut env: JNIEnv,
    _class: JClass,
    key_bytes: JByteArray,
    ciphertext_base64: JString,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(raw_key) = jbytearray_to_bounded_vec(&env, &key_bytes) else {
            return std::ptr::null_mut();
        };
        let key = Zeroizing::new(raw_key);
        let Ok(cipher) = jstring_to_bounded_string(&mut env, &ciphertext_base64) else {
            return std::ptr::null_mut();
        };
        let wrapped = wrap_sync_envelope_internal(&key, &cipher);
        match env.new_string(wrapped) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_unwrap_1sync_1envelope(
    env: JNIEnv,
    _class: JClass,
    raw_blob: JString,
) -> jstring {
    with_jni_json_io(env, raw_blob, |_env, blob| {
        let (key_id, ciphertext) = unwrap_sync_envelope_internal(blob);
        serde_json::to_string(&UnwrappedEnvelopeJson { key_id, ciphertext }).unwrap_or_default()
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_sanitize_1entry_1input(
    env: JNIEnv,
    _class: JClass,
    entry_json: JString,
) -> jstring {
    with_jni_json_io(env, entry_json, |_env, json| {
        sanitize_entry_input_internal(json)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_validate_1sync_1payload(
    env: JNIEnv,
    _class: JClass,
    request_json: JString,
) -> jstring {
    with_jni_json_io(env, request_json, |_env, json| {
        validate_sync_payload_internal(json)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_build_1partner_1payload(
    env: JNIEnv,
    _class: JClass,
    request_json: JString,
) -> jstring {
    with_jni_json_io(env, request_json, |_env, json| {
        build_partner_payload_internal(json)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_classify_1birth_1control(
    env: JNIEnv,
    _class: JClass,
    input_json: JString,
) -> jstring {
    with_jni_json_io(env, input_json, |_env, json| {
        classify_birth_control_internal(json)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_compute_1cycle_1stats(
    env: JNIEnv,
    _class: JClass,
    request_json: JString,
) -> jstring {
    with_jni_json_io(env, request_json, |_env, json| {
        compute_cycle_stats_json_internal(json)
    })
}

#[no_mangle]
#[allow(clippy::needless_pass_by_value)]
pub extern "system" fn Java_com_bloom_ffi_RustBridge_compute_1dashboard_1snapshot(
    env: JNIEnv,
    _class: JClass,
    request_json: JString,
) -> jstring {
    with_jni_json_io(env, request_json, |_env, json| {
        compute_dashboard_snapshot_internal(json)
    })
}
