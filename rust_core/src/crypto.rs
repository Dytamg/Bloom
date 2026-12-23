use argon2::{
    password_hash::phc::PasswordHash,
    Argon2, PasswordHasher, PasswordVerifier,
};
use base64::{engine::general_purpose, Engine as _};
use chacha20poly1305::{
    aead::{Aead, KeyInit},
    XChaCha20Poly1305, XNonce,
};
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};
use std::sync::Mutex;
use subtle::ConstantTimeEq;
use zeroize::{Zeroize, Zeroizing};

pub const MAX_JNI_INPUT_BYTES: usize = 1024 * 1024; // 1MB upper bound
pub const MIN_SALT_BYTES: usize = 16;
pub const SYNC_ENVELOPE_PREFIX: &str = "BLOOM_V2:";
const SYNC_KEY_ID_PREFIX: &[u8] = b"bloom_sync_key_id_v1:";

pub static MASTER_KEY: Mutex<Option<Zeroizing<Vec<u8>>>> = Mutex::new(None);

fn lock_master_key() -> std::sync::MutexGuard<'static, Option<Zeroizing<Vec<u8>>>> {
    match MASTER_KEY.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    }
}

#[must_use]
pub fn generate_pin_hash_internal(pin: &str) -> Vec<u8> {
    if pin.is_empty() || pin.len() > 1024 {
        return Vec::new();
    }
    let argon2 = Argon2::default();
    match argon2.hash_password(pin.as_bytes()) {
        Ok(hash) => hash.to_string().into_bytes(),
        Err(_) => Vec::new(),
    }
}

#[must_use]
pub fn verify_and_unlock_internal(
    pin_hash: &[u8],
    input_pin: &str,
    derivation_salt: &[u8],
) -> bool {
    if pin_hash.is_empty()
        || pin_hash.len() > MAX_JNI_INPUT_BYTES
        || input_pin.is_empty()
        || input_pin.len() > 1024
        || derivation_salt.len() < MIN_SALT_BYTES
        || derivation_salt.len() > 256
    {
        return false;
    }
    let Ok(hash_str) = std::str::from_utf8(pin_hash) else {
        return false;
    };
    let Ok(parsed_hash) = PasswordHash::new(hash_str) else {
        return false;
    };
    if Argon2::default()
        .verify_password(input_pin.as_bytes(), &parsed_hash)
        .is_err()
    {
        return false;
    }
    let derived = derive_key_argon2(input_pin, derivation_salt);
    if derived.is_empty() {
        return false;
    }
    let mut guard = lock_master_key();
    *guard = Some(derived);
    true
}

#[must_use]
pub fn derive_key_argon2(pin: &str, salt: &[u8]) -> Zeroizing<Vec<u8>> {
    if pin.is_empty()
        || pin.len() > 1024
        || salt.len() < MIN_SALT_BYTES
        || salt.len() > 256
    {
        return Zeroizing::new(Vec::new());
    }
    let mut output = Zeroizing::new(vec![0u8; 32]);
    if Argon2::default()
        .hash_password_into(pin.as_bytes(), salt, &mut output)
        .is_ok()
    {
        output
    } else {
        Zeroizing::new(Vec::new())
    }
}

#[must_use]
pub fn unlock_with_biometric_internal(key_bytes: &[u8]) -> bool {
    if key_bytes.len() != 32 {
        return false;
    }
    let mut guard = lock_master_key();
    *guard = Some(Zeroizing::new(key_bytes.to_vec()));
    true
}

pub fn lock_database_internal() {
    let mut guard = lock_master_key();
    if let Some(mut key) = guard.take() {
        key.zeroize();
    }
    *guard = None;
}

#[must_use]
pub fn encrypt_data(data: &str, id: &str, secret_key: &[u8]) -> Vec<u8> {
    if data.len() > MAX_JNI_INPUT_BYTES || id.len() > 256 || secret_key.len() != 32 {
        return Vec::new();
    }
    let Ok(cipher) = XChaCha20Poly1305::new_from_slice(secret_key) else {
        return Vec::new();
    };
    let mut nonce_bytes = [0u8; 24];
    OsRng.fill_bytes(&mut nonce_bytes);
    let nonce = XNonce::from(nonce_bytes);

    let mut combined_plaintext = Zeroizing::new(Vec::with_capacity(id.len() + 1 + data.len()));
    combined_plaintext.extend_from_slice(id.as_bytes());
    combined_plaintext.push(b':');
    combined_plaintext.extend_from_slice(data.as_bytes());

    match cipher.encrypt(&nonce, combined_plaintext.as_slice()) {
        Ok(ciphertext) => {
            let mut result = Vec::with_capacity(24 + ciphertext.len());
            result.extend_from_slice(&nonce_bytes);
            result.extend_from_slice(&ciphertext);
            result
        }
        Err(_) => Vec::new(),
    }
}

#[must_use]
pub fn decrypt_payload_internal(
    encrypted_data: &[u8],
    id: &str,
    secret_key: &[u8],
) -> Option<Zeroizing<String>> {
    if encrypted_data.len() < 24
        || encrypted_data.len() > MAX_JNI_INPUT_BYTES + 24
        || id.len() > 256
        || secret_key.len() != 32
    {
        return None;
    }
    let cipher = XChaCha20Poly1305::new_from_slice(secret_key).ok()?;
    let nonce_arr: [u8; 24] = encrypted_data[0..24].try_into().ok()?;
    let nonce = XNonce::from(nonce_arr);
    let ciphertext = &encrypted_data[24..];

    let decrypted = Zeroizing::new(cipher.decrypt(&nonce, ciphertext).ok()?);
    let expected_prefix = format!("{id}:");
    if !decrypted.starts_with(expected_prefix.as_bytes()) {
        return None;
    }
    let payload_bytes = Zeroizing::new(decrypted[expected_prefix.len()..].to_vec());
    std::str::from_utf8(&payload_bytes)
        .ok()
        .map(|s| Zeroizing::new(s.to_owned()))
}

#[must_use]
pub fn generate_random_key_internal() -> Zeroizing<Vec<u8>> {
    let mut key = vec![0u8; 32];
    OsRng.fill_bytes(&mut key);
    Zeroizing::new(key)
}

fn decode_sync_cipher(shared_key_base64: &str) -> Option<XChaCha20Poly1305> {
    if shared_key_base64.len() > 256 {
        return None;
    }
    let key_vec = Zeroizing::new(general_purpose::STANDARD.decode(shared_key_base64).ok()?);
    if key_vec.len() != 32 {
        return None;
    }
    let mut key_arr = Zeroizing::new([0u8; 32]);
    key_arr.copy_from_slice(&key_vec);
    Some(XChaCha20Poly1305::new((&*key_arr).into()))
}

#[must_use]
pub fn encrypt_for_sync_internal(payload: &str, shared_key_base64: &str) -> Option<String> {
    if payload.len() > MAX_JNI_INPUT_BYTES {
        return None;
    }
    let cipher = decode_sync_cipher(shared_key_base64)?;
    let mut nonce_bytes = [0u8; 24];
    OsRng.fill_bytes(&mut nonce_bytes);
    let nonce = XNonce::from(nonce_bytes);

    let ciphertext = cipher.encrypt(&nonce, payload.as_bytes()).ok()?;
    let mut result = Vec::with_capacity(24 + ciphertext.len());
    result.extend_from_slice(&nonce_bytes);
    result.extend_from_slice(&ciphertext);
    Some(general_purpose::STANDARD.encode(&result))
}

#[must_use]
pub fn decrypt_from_sync_internal(
    encrypted_base64: &str,
    shared_key_base64: &str,
) -> Option<Zeroizing<String>> {
    if encrypted_base64.len() > MAX_JNI_INPUT_BYTES {
        return None;
    }
    let decoded = Zeroizing::new(general_purpose::STANDARD.decode(encrypted_base64).ok()?);
    if decoded.len() < 24 {
        return None;
    }
    let cipher = decode_sync_cipher(shared_key_base64)?;
    let nonce_arr: [u8; 24] = decoded[0..24].try_into().ok()?;
    let nonce = XNonce::from(nonce_arr);

    let decrypted = Zeroizing::new(cipher.decrypt(&nonce, &decoded[24..]).ok()?);
    std::str::from_utf8(&decrypted)
        .ok()
        .map(|s| Zeroizing::new(s.to_owned()))
}

fn bytes_to_lower_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[usize::from(b >> 4)] as char);
        out.push(HEX[usize::from(b & 0x0f)] as char);
    }
    out
}

#[must_use]
pub fn sha256_hex_internal(input: &[u8]) -> String {
    let digest = Sha256::digest(input);
    bytes_to_lower_hex(&digest)
}

#[must_use]
pub fn compute_sync_key_id_internal(key: &[u8]) -> String {
    let mut buf = Zeroizing::new(Vec::with_capacity(SYNC_KEY_ID_PREFIX.len() + key.len()));
    buf.extend_from_slice(SYNC_KEY_ID_PREFIX);
    buf.extend_from_slice(key);
    let mut hex = sha256_hex_internal(&buf);
    hex.truncate(16);
    hex
}

#[must_use]
pub fn constant_time_eq_internal(a: &[u8], b: &[u8]) -> bool {
    let max_len = a.len().max(b.len());
    let mut mismatch = subtle::Choice::from(u8::from(a.len() != b.len()));
    for i in 0..max_len {
        let byte_a = a.get(i).copied().unwrap_or(0);
        let byte_b = b.get(i).copied().unwrap_or(0);
        mismatch |= !byte_a.ct_eq(&byte_b);
    }
    bool::from(!mismatch)
}

#[must_use]
pub fn wrap_sync_envelope_internal(key: &[u8], ciphertext_base64: &str) -> String {
    let key_id = compute_sync_key_id_internal(key);
    format!("{SYNC_ENVELOPE_PREFIX}{key_id}:{ciphertext_base64}")
}

#[must_use]
pub fn unwrap_sync_envelope_internal(raw_blob: &str) -> (Option<String>, String) {
    let Some(after_prefix) = raw_blob.strip_prefix(SYNC_ENVELOPE_PREFIX) else {
        return (None, raw_blob.to_owned());
    };
    let Some(colon_idx) = after_prefix.find(':') else {
        return (None, raw_blob.to_owned());
    };
    if colon_idx == 0 {
        return (None, raw_blob.to_owned());
    }
    (
        Some(after_prefix[..colon_idx].to_owned()),
        after_prefix[colon_idx + 1..].to_owned(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::TEST_MUTEX;

    #[test]
    fn test_argon2id_determinism_and_distinct_salts() {
        let key_a1 = derive_key_argon2("987654", b"salt_alpha_123456");
        let key_a2 = derive_key_argon2("987654", b"salt_alpha_123456");
        let key_b = derive_key_argon2("987654", b"salt_beta__123456");

        assert_eq!(key_a1.len(), 32);
        assert_eq!(key_a1, key_a2);
        assert_ne!(key_a1, key_b);
        assert!(derive_key_argon2("", b"salt_alpha_123456").is_empty());
        assert!(derive_key_argon2("987654", b"").is_empty());
        assert!(derive_key_argon2("987654", b"15_byte_salt___").is_empty());
        assert_eq!(derive_key_argon2("987654", b"16_byte_salt____").len(), 32);
        assert!(derive_key_argon2(&"1".repeat(1025), b"salt_alpha_123456").is_empty());
    }

    #[test]
    fn test_pin_hash_and_verify_rejects_empty_pin_short_salt_and_corrupt_phc() {
        let _lock = TEST_MUTEX.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        assert_eq!(generate_pin_hash_internal(""), Vec::<u8>::new());
        let valid_hash = generate_pin_hash_internal("123456");
        assert_ne!(valid_hash, Vec::<u8>::new());

        let valid_salt = b"valid_16_byte_salt";
        assert!(!verify_and_unlock_internal(&valid_hash, "", valid_salt));
        assert!(!verify_and_unlock_internal(&valid_hash, "123456", b""));
        assert!(!verify_and_unlock_internal(&valid_hash, "123456", b"short_15_bytes_"));
        assert!(!verify_and_unlock_internal(b"", "123456", valid_salt));
        assert!(!verify_and_unlock_internal(b"not_a_phc_hash", "123456", valid_salt));
        assert!(!verify_and_unlock_internal(&[0xff, 0xfe], "123456", valid_salt));
        assert!(verify_and_unlock_internal(&valid_hash, "123456", b"16_byte_salt____"));
        lock_database_internal();
    }

    #[test]
    fn test_unlock_with_biometric_internal_validates_key_length() {
        let _lock = TEST_MUTEX.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        lock_database_internal();

        assert!(!unlock_with_biometric_internal(&[]));
        assert!(!unlock_with_biometric_internal(&[1u8; 31]));
        assert!(!unlock_with_biometric_internal(&[1u8; 33]));
        assert!(MASTER_KEY.lock().unwrap_or_else(std::sync::PoisonError::into_inner).is_none());

        let key = [42u8; 32];
        assert!(unlock_with_biometric_internal(&key));
        {
            let guard = MASTER_KEY.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            assert_eq!(guard.as_ref().map(|k| k.as_slice()), Some(key.as_slice()));
        }
        lock_database_internal();
        assert!(MASTER_KEY.lock().unwrap_or_else(std::sync::PoisonError::into_inner).is_none());
    }

    #[test]
    fn test_xchacha20_poly1305_roundtrip_and_wrong_key() {
        let key = generate_random_key_internal();
        let wrong_key = generate_random_key_internal();
        let plaintext = r#"{"entries":[{"date":"2026-02-01","intensity":3}]}"#;

        let encrypted = encrypt_data(plaintext, "partner_abc", &key);
        assert!(encrypted.len() > 24);

        let decrypted = decrypt_payload_internal(&encrypted, "partner_abc", &key);
        assert_eq!(decrypted.as_deref().map(String::as_str), Some(plaintext));

        assert!(decrypt_payload_internal(&encrypted, "partner_abc", &wrong_key).is_none());
        assert!(decrypt_payload_internal(&encrypted, "wrong_partner", &key).is_none());
    }

    #[test]
    fn test_decrypt_payload_and_sync_truncated_malformed_inputs() {
        let key = generate_random_key_internal();
        let key_b64 = general_purpose::STANDARD.encode(&*key);

        assert!(decrypt_payload_internal(&[], "partner", &key).is_none());
        assert!(decrypt_payload_internal(&[0u8; 23], "partner", &key).is_none());
        assert!(decrypt_payload_internal(&[0u8; 24], "partner", &key).is_none());
        assert!(decrypt_payload_internal(&[0u8; 40], "partner", &key[..31]).is_none());

        let non_utf8 = XChaCha20Poly1305::new_from_slice(&key)
            .unwrap()
            .encrypt(&XNonce::from([7u8; 24]), b"partner:\xff\xfe".as_slice())
            .unwrap();
        let mut framed = vec![7u8; 24];
        framed.extend_from_slice(&non_utf8);
        assert!(decrypt_payload_internal(&framed, "partner", &key).is_none());

        assert!(decrypt_from_sync_internal("not-valid-base64!!!", &key_b64).is_none());
        let short_b64 = general_purpose::STANDARD.encode([0u8; 23]);
        assert!(decrypt_from_sync_internal(&short_b64, &key_b64).is_none());
        assert!(encrypt_for_sync_internal("hello", "invalid_key").is_none());
    }

    #[test]
    fn test_one_bit_tamper_rejection() {
        let key = generate_random_key_internal();
        let key_b64 = general_purpose::STANDARD.encode(&*key);
        let plaintext = "sensitive_cycle_payload";

        let mut encrypted = encrypt_data(plaintext, "partner_1", &key);
        let last = encrypted.len() - 1;
        encrypted[last] ^= 0x01;
        assert!(decrypt_payload_internal(&encrypted, "partner_1", &key).is_none());

        let sync_b64 = encrypt_for_sync_internal(plaintext, &key_b64).unwrap();
        let mut sync_bytes = general_purpose::STANDARD.decode(&sync_b64).unwrap();
        sync_bytes[25] ^= 0x01;
        let tampered_b64 = general_purpose::STANDARD.encode(&sync_bytes);
        assert!(decrypt_from_sync_internal(&tampered_b64, &key_b64).is_none());
    }

    #[test]
    fn test_oversized_payload_rejection() {
        let key = generate_random_key_internal();
        let key_b64 = general_purpose::STANDARD.encode(&*key);
        let oversized = "X".repeat(MAX_JNI_INPUT_BYTES + 1);
        let oversized_bytes = vec![0u8; MAX_JNI_INPUT_BYTES + 25];

        assert_eq!(encrypt_data(&oversized, "partner_1", &key), Vec::<u8>::new());
        assert!(decrypt_payload_internal(&oversized_bytes, "partner_1", &key).is_none());
        assert!(encrypt_for_sync_internal(&oversized, &key_b64).is_none());
        assert!(decrypt_from_sync_internal(&oversized, &key_b64).is_none());
    }

    #[test]
    fn test_sha256_hex_matches_known_nist_vectors() {
        assert_eq!(
            sha256_hex_internal(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex_internal(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }

    #[test]
    fn test_sync_envelope_key_id_wrap_unwrap_and_ct_eq() {
        let key_a = [1u8; 32];
        let key_b = [2u8; 32];
        let id_a1 = compute_sync_key_id_internal(&key_a);
        let id_a2 = compute_sync_key_id_internal(&key_a);
        let id_b = compute_sync_key_id_internal(&key_b);
        assert_eq!(id_a1.len(), 16);
        assert_eq!(id_a1, id_a2);
        assert_ne!(id_a1, id_b);

        let wrapped = wrap_sync_envelope_internal(&key_a, "ciphertext_payload");
        assert!(wrapped.starts_with(&format!("{SYNC_ENVELOPE_PREFIX}{id_a1}:")));
        assert_eq!(
            unwrap_sync_envelope_internal(&wrapped),
            (Some(id_a1), "ciphertext_payload".to_owned())
        );
        assert_eq!(
            unwrap_sync_envelope_internal("legacy_base64_blob"),
            (None, "legacy_base64_blob".to_owned())
        );
        assert_eq!(
            unwrap_sync_envelope_internal("BLOOM_V2::missing_id"),
            (None, "BLOOM_V2::missing_id".to_owned())
        );
        assert_eq!(
            unwrap_sync_envelope_internal("BLOOM_V2:no_colon"),
            (None, "BLOOM_V2:no_colon".to_owned())
        );

        assert!(constant_time_eq_internal(b"", b""));
        assert!(constant_time_eq_internal(b"a1b2c3d4e5f60708", b"a1b2c3d4e5f60708"));
        assert!(!constant_time_eq_internal(b"a1b2c3d4e5f60708", b"a1b2c3d4e5f60709"));
        assert!(!constant_time_eq_internal(b"a1b2c3d4", b"a1b2c3d4e5f60708"));
        assert!(!constant_time_eq_internal(b"a1b2c3d4e5f60708", b"a1b2c3d4"));
        assert!(!constant_time_eq_internal(b"", b"a"));
        assert!(!constant_time_eq_internal(b"a", b""));
    }
}
