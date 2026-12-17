package com.bloom.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.bloom.sync.SyncProviderMode
import com.bloom.sync.SyncRole
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private data class LockoutSlotSpec(
    val attemptsSlot: String,
    val wallUntilSlot: String,
    val remainingMsSlot: String,
    val lastElapsedSlot: String,
    val legacyWallKey: String,
    val legacyElapsedKey: String,
    val maxDurationMs: Long
)

private data class LockoutSnapshot(
    val wallUntilMs: Long,
    val remainingMs: Long,
    val lastElapsedMs: Long
)

actual class SecureStorageManager(private val context: Context) {
    private val sharedPreferences: android.content.SharedPreferences =
        context.getSharedPreferences("bloom_secure_vault", Context.MODE_PRIVATE)

    private val keystoreAlias = "bloom_direct_aes_key"

    private companion object {
        const val V2_PREFIX = "v2:"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        const val MAX_PIN_LOCKOUT_MS = 86_400_000L

        val PIN_LOCKOUT_SPEC = LockoutSlotSpec(
            attemptsSlot = "failed_pin_attempts",
            wallUntilSlot = "pin_lockout_until_wallclock",
            remainingMsSlot = "pin_lockout_remaining_ms",
            lastElapsedSlot = "pin_lockout_last_elapsed",
            legacyWallKey = "pin_lockout_until",
            legacyElapsedKey = "pin_lockout_elapsed",
            maxDurationMs = MAX_PIN_LOCKOUT_MS
        )

        val SYNC_LOCKOUT_SPEC = LockoutSlotSpec(
            attemptsSlot = "sync_code_failed_attempts",
            wallUntilSlot = "sync_code_lockout_until_wallclock",
            remainingMsSlot = "sync_code_lockout_remaining_ms",
            lastElapsedSlot = "sync_code_lockout_last_elapsed",
            legacyWallKey = "sync_code_lockout_until",
            legacyElapsedKey = "sync_code_lockout_elapsed",
            maxDurationMs = PairingRateLimiter.LOCKOUT_300S_MS
        )
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(keystoreAlias, null) as? SecretKey)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                keystoreAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGenerator.generateKey()
    }

    private fun saveSecretBytesOrThrow(slot: String, bytes: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        cipher.updateAAD(slot.encodeToByteArray())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(bytes)
        val combined = iv + ciphertext
        try {
            val encoded = V2_PREFIX + android.util.Base64.encodeToString(combined, android.util.Base64.NO_WRAP)
            val committed = sharedPreferences.edit().putString(slot, encoded).commit()
            if (!committed) {
                throw IllegalStateException("SharedPreferences commit failed for $slot")
            }
        } finally {
            combined.fill(0)
            ciphertext.fill(0)
            iv.fill(0)
        }
    }

    private fun saveSecretBytes(slot: String, bytes: ByteArray): Boolean {
        return try {
            saveSecretBytesOrThrow(slot, bytes)
            true
        } catch (e: Exception) {
            android.util.Log.e("SecureStorage", "Failed to save secret bytes for $slot", e)
            false
        }
    }

    private fun readRawSlotString(slot: String): String? {
        return try {
            sharedPreferences.getString(slot, null)
        } catch (_: ClassCastException) {
            null
        }
    }

    private fun decodeSlotPayload(raw: String, isV2: Boolean): ByteArray {
        val encoded = if (isV2) raw.removePrefix(V2_PREFIX) else raw
        val flags = if (isV2) android.util.Base64.NO_WRAP else android.util.Base64.DEFAULT
        return android.util.Base64.decode(encoded, flags)
    }

    private fun decryptSecretPayload(slot: String, raw: String): ByteArray {
        val isV2 = raw.startsWith(V2_PREFIX)
        val combined = decodeSlotPayload(raw, isV2)
        if (combined.size < GCM_IV_BYTES + 1) {
            throw AEADBadTagException("Corrupt encrypted payload for $slot")
        }
        val iv = combined.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            if (isV2) cipher.updateAAD(slot.encodeToByteArray())
            val plain = cipher.doFinal(ciphertext)
            if (!isV2) runCatching { saveSecretBytesOrThrow(slot, plain) }
            plain
        } finally {
            combined.fill(0)
            iv.fill(0)
            ciphertext.fill(0)
        }
    }

    private fun handleDecryptFailure(slot: String, e: Exception): Nothing? {
        return when (e) {
            is KeyPermanentlyInvalidatedException,
            is AEADBadTagException -> {
                sharedPreferences.edit().remove(slot).commit()
                android.util.Log.e("SecureStorage", "Cleared permanently invalid slot $slot", e)
                null
            }
            is KeyStoreException,
            is ProviderException -> {
                android.util.Log.e("SecureStorage", "Transient KeyStore error reading $slot", e)
                throw e
            }
            else -> {
                android.util.Log.e("SecureStorage", "Failed to read secret bytes for $slot", e)
                null
            }
        }
    }

    private fun getSecretBytesOrThrow(slot: String): ByteArray? {
        val raw = readRawSlotString(slot) ?: return null
        return try {
            decryptSecretPayload(slot, raw)
        } catch (e: Exception) {
            handleDecryptFailure(slot, e)
        }
    }

    private fun getSecretBytes(slot: String): ByteArray? {
        return try {
            getSecretBytesOrThrow(slot)
        } catch (e: Exception) {
            android.util.Log.e("SecureStorage", "Transient error reading secret bytes for $slot", e)
            null
        }
    }

    actual fun savePinHash(hash: ByteArray) {
        saveSecretBytes("pin_hash", hash)
    }

    actual fun getPinHash(): ByteArray? {
        return getSecretBytes("pin_hash")
    }

    actual fun saveMasterKey(key: ByteArray) {
        saveSecretBytesOrThrow("master_key", key)
    }

    internal fun getMasterKeyOrThrow(): ByteArray? {
        return getSecretBytesOrThrow("master_key")
    }

    actual fun getMasterKey(): ByteArray? {
        return getSecretBytes("master_key")
    }

    actual fun saveUserId(id: String) {
        sharedPreferences.edit().putString("user_id", id).commit()
    }

    actual fun getUserId(): String? {
        return sharedPreferences.getString("user_id", null)
    }

    actual fun saveTargetSyncId(id: String) {
        sharedPreferences.edit().putString("target_sync_id", id).commit()
    }

    actual fun getTargetSyncId(): String? {
        return sharedPreferences.getString("target_sync_id", null)
    }

    actual fun saveSyncSecretKey(key: ByteArray) {
        saveSecretBytes("sync_secret_key", key)
    }

    actual fun getSyncSecretKey(): ByteArray? {
        return getSecretBytes("sync_secret_key")
    }

    actual fun saveRecoverySecretKey(key: ByteArray) {
        saveSecretBytes("recovery_secret_key", key)
    }

    actual fun getRecoverySecretKey(): ByteArray? {
        return getSecretBytes("recovery_secret_key")
    }

    actual fun saveRecoverySafUri(uri: String?) {
        putOrRemoveString("recovery_saf_uri", uri)
    }

    actual fun getRecoverySafUri(): String? {
        return sharedPreferences.getString("recovery_saf_uri", null)
    }

    actual fun savePartnerEmail(email: String) {
        sharedPreferences.edit().putString("partner_email", email).commit()
    }

    actual fun getPartnerEmail(): String? {
        return sharedPreferences.getString("partner_email", null)
    }

    actual fun setAuthFlowActive(active: Boolean) {
        sharedPreferences.edit()
            .putBoolean("auth_flow_active", active)
            .putLong("auth_flow_active_ts", if (active) android.os.SystemClock.elapsedRealtime() else 0L)
            .commit()
    }

    actual fun isAuthFlowActive(): Boolean {
        val active = sharedPreferences.getBoolean("auth_flow_active", false)
        if (!active) return false
        val ts = sharedPreferences.getLong("auth_flow_active_ts", 0L)
        if (android.os.SystemClock.elapsedRealtime() - ts > 5 * 60 * 1000L) {
            setAuthFlowActive(false)
            return false
        }
        return true
    }

    actual fun setBiometricsEnabled(enabled: Boolean) {
        sharedPreferences.edit().putBoolean("biometrics_enabled", enabled).commit()
    }

    actual fun isBiometricsEnabled(): Boolean {
        return sharedPreferences.getBoolean("biometrics_enabled", false)
    }

    actual fun saveDerivationSalt(salt: ByteArray) {
        saveSecretBytes("derivation_salt", salt)
    }

    actual fun getDerivationSalt(): ByteArray? {
        return getSecretBytes("derivation_salt")
    }

    actual fun savePartnerPermissionsJson(json: String) {
        sharedPreferences.edit().putString("partner_permissions_json", json).commit()
    }

    actual fun getPartnerPermissionsJson(): String? {
        return sharedPreferences.getString("partner_permissions_json", null)
    }

    actual fun saveThemePreference(themeName: String) {
        sharedPreferences.edit().putString("theme_preference", themeName).commit()
    }

    actual fun getThemePreference(): String? {
        return sharedPreferences.getString("theme_preference", null)
    }

    actual fun clearAll() {
        sharedPreferences.edit().clear().commit()
    }

    actual fun copyToClipboardSecurely(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        if (text.isEmpty() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
            return
        }
        val clip = android.content.ClipData.newPlainText("Copied Text", text)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        clipboard.setPrimaryClip(clip)
    }

    private fun readLegacyNumber(key: String): Long? {
        return (sharedPreferences.all[key] as? Number)?.toLong()
    }

    private fun readEncryptedLong(slot: String): Long? {
        val bytes = getSecretBytes(slot) ?: return null
        return try {
            bytes.decodeToString().toLongOrNull()
        } finally {
            bytes.fill(0)
        }
    }

    private fun saveEncryptedLong(slot: String, value: Long): Boolean {
        val payload = value.toString().encodeToByteArray()
        return try {
            saveSecretBytes(slot, payload)
        } finally {
            payload.fill(0)
        }
    }

    private fun readLockoutAttempts(spec: LockoutSlotSpec): Int {
        readEncryptedLong(spec.attemptsSlot)?.let { return it.toInt().coerceAtLeast(0) }
        val legacy = readLegacyNumber(spec.attemptsSlot)?.toInt()?.coerceAtLeast(0) ?: return 0
        saveEncryptedLong(spec.attemptsSlot, legacy.toLong())
        return legacy
    }

    private fun readEncryptedSnapshot(spec: LockoutSlotSpec): LockoutSnapshot? {
        val wall = readEncryptedLong(spec.wallUntilSlot)
        val rem = readEncryptedLong(spec.remainingMsSlot)
        val last = readEncryptedLong(spec.lastElapsedSlot)
        if (wall == null && rem == null && last == null) return null
        return LockoutSnapshot(wall ?: 0L, rem ?: 0L, last ?: -1L)
    }

    private fun clearLegacyLockoutKeys(spec: LockoutSlotSpec) {
        if (sharedPreferences.contains(spec.legacyWallKey) || sharedPreferences.contains(spec.legacyElapsedKey)) {
            sharedPreferences.edit().remove(spec.legacyWallKey).remove(spec.legacyElapsedKey).commit()
        }
    }

    private fun persistLockoutSnapshot(spec: LockoutSlotSpec, snapshot: LockoutSnapshot): Boolean {
        val saved = saveEncryptedLong(spec.wallUntilSlot, snapshot.wallUntilMs) &&
            saveEncryptedLong(spec.remainingMsSlot, snapshot.remainingMs) &&
            saveEncryptedLong(spec.lastElapsedSlot, snapshot.lastElapsedMs)
        if (saved) clearLegacyLockoutKeys(spec)
        return saved
    }

    private fun computeLegacyRemainingMs(
        legacyWall: Long?,
        legacyElapsed: Long?,
        nowWall: Long,
        nowElapsed: Long,
        maxDurationMs: Long
    ): Long {
        val fromElapsed = if (legacyElapsed != null && legacyElapsed > nowElapsed) legacyElapsed - nowElapsed else 0L
        val fromWall = if (legacyWall != null && legacyWall > nowWall) legacyWall - nowWall else 0L
        return maxOf(fromElapsed, fromWall).coerceAtMost(maxDurationMs)
    }

    private fun migrateLegacyLockoutSnapshot(
        spec: LockoutSlotSpec,
        nowWall: Long,
        nowElapsed: Long
    ): LockoutSnapshot? {
        val legacyWall = readLegacyNumber(spec.legacyWallKey)
        val legacyElapsed = readLegacyNumber(spec.legacyElapsedKey)
        if (legacyWall == null && legacyElapsed == null) return null
        val remaining = computeLegacyRemainingMs(legacyWall, legacyElapsed, nowWall, nowElapsed, spec.maxDurationMs)
        val snapshot = LockoutSnapshot(if (remaining > 0L) nowWall + remaining else 0L, remaining, nowElapsed)
        persistLockoutSnapshot(spec, snapshot)
        return snapshot
    }

    private fun computeRemainingAfterElapsed(
        snapshot: LockoutSnapshot,
        nowWall: Long,
        nowElapsed: Long,
        maxDurationMs: Long
    ): Long {
        if (snapshot.remainingMs > 0L) {
            val delta = if (snapshot.lastElapsedMs in 0L..nowElapsed) nowElapsed - snapshot.lastElapsedMs else nowElapsed
            return (snapshot.remainingMs - delta).coerceAtLeast(0L)
        }
        if (snapshot.wallUntilMs > nowWall) {
            return (snapshot.wallUntilMs - nowWall).coerceIn(0L, maxDurationMs)
        }
        return 0L
    }

    private fun resolveActiveRemainingMs(spec: LockoutSlotSpec, nowWall: Long, nowElapsed: Long): Long {
        val snapshot = readEncryptedSnapshot(spec)
            ?: migrateLegacyLockoutSnapshot(spec, nowWall, nowElapsed)
            ?: return 0L
        val remaining = computeRemainingAfterElapsed(snapshot, nowWall, nowElapsed, spec.maxDurationMs)
        if (remaining != snapshot.remainingMs || (remaining > 0L && nowElapsed != snapshot.lastElapsedMs)) {
            val nextWall = if (remaining > 0L) nowWall + remaining else 0L
            val nextElapsed = if (remaining > 0L) nowElapsed else 0L
            persistLockoutSnapshot(spec, LockoutSnapshot(nextWall, remaining, nextElapsed))
        }
        return remaining
    }

    private fun clearLockoutForSpec(spec: LockoutSlotSpec) {
        saveEncryptedLong(spec.attemptsSlot, 0L)
        persistLockoutSnapshot(spec, LockoutSnapshot(0L, 0L, 0L))
        clearLegacyLockoutKeys(spec)
    }

    actual fun getFailedPinAttempts(): Int = readLockoutAttempts(PIN_LOCKOUT_SPEC)

    actual fun saveFailedPinAttempts(attempts: Int) {
        saveEncryptedLong(PIN_LOCKOUT_SPEC.attemptsSlot, attempts.coerceAtLeast(0).toLong())
    }

    actual fun getPinLockoutUntil(): Long {
        val nowWall = System.currentTimeMillis()
        val remaining = resolveActiveRemainingMs(PIN_LOCKOUT_SPEC, nowWall, android.os.SystemClock.elapsedRealtime())
        return if (remaining > 0L) nowWall + remaining else 0L
    }

    actual fun savePinLockoutUntil(timestampMs: Long) {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val durationMs = if (timestampMs > 0L) (timestampMs - nowWall).coerceIn(0L, MAX_PIN_LOCKOUT_MS) else 0L
        val wallUntil = if (durationMs > 0L) timestampMs else 0L
        val lastElapsed = if (durationMs > 0L) nowElapsed else 0L
        persistLockoutSnapshot(PIN_LOCKOUT_SPEC, LockoutSnapshot(wallUntil, durationMs, lastElapsed))
    }

    actual fun clearLockoutState() = clearLockoutForSpec(PIN_LOCKOUT_SPEC)

    actual fun getSyncCodeFailedAttempts(): Int = readLockoutAttempts(SYNC_LOCKOUT_SPEC)

    actual fun recordSyncCodeFailedAttempt(): Long {
        val attempts = (getSyncCodeFailedAttempts() + 1).coerceAtLeast(1)
        val nowWall = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val prevRemaining = resolveActiveRemainingMs(SYNC_LOCKOUT_SPEC, nowWall, nowElapsed)
        val prevUntil = if (prevRemaining > 0L) nowWall + prevRemaining else 0L
        val lockUntilWallMs = PairingRateLimiter.computeLockoutUntilMs(attempts, nowWall, prevUntil)
        saveEncryptedLong(SYNC_LOCKOUT_SPEC.attemptsSlot, attempts.toLong())
        val durationMs = (lockUntilWallMs - nowWall).coerceIn(0L, PairingRateLimiter.LOCKOUT_300S_MS)
        val wallUntil = if (durationMs > 0L) lockUntilWallMs else 0L
        val lastElapsed = if (durationMs > 0L) nowElapsed else 0L
        persistLockoutSnapshot(SYNC_LOCKOUT_SPEC, LockoutSnapshot(wallUntil, durationMs, lastElapsed))
        return lockUntilWallMs
    }

    actual fun getSyncCodeLockoutRemainingSeconds(): Long {
        val nowWall = System.currentTimeMillis()
        val remaining = resolveActiveRemainingMs(SYNC_LOCKOUT_SPEC, nowWall, android.os.SystemClock.elapsedRealtime())
        return if (remaining > 0L) PairingRateLimiter.remainingLockoutSeconds(nowWall + remaining, nowWall) else 0L
    }

    actual fun resetSyncCodeFailedAttempts() = clearLockoutForSpec(SYNC_LOCKOUT_SPEC)

    actual fun isSyncCodeLockedOut(): Boolean = getSyncCodeLockoutRemainingSeconds() > 0L

    actual fun saveLastSyncTimestamp(timestampMs: Long) {
        sharedPreferences.edit().putLong("last_sync_timestamp", timestampMs).commit()
    }

    actual fun getLastSyncTimestamp(): Long {
        return sharedPreferences.getLong("last_sync_timestamp", 0L)
    }

    actual fun savePrimarySyncFileId(fileId: String?) {
        if (fileId == null) {
            sharedPreferences.edit().remove("primary_sync_file_id").commit()
        } else {
            sharedPreferences.edit().putString("primary_sync_file_id", fileId).commit()
        }
    }

    actual fun getPrimarySyncFileId(): String? {
        return sharedPreferences.getString("primary_sync_file_id", null)
    }

    actual fun saveLastSuccessfulSyncWallclock(timestampMs: Long) {
        sharedPreferences.edit().putLong("last_successful_sync_wallclock", timestampMs).commit()
    }

    actual fun getLastSuccessfulSyncWallclock(): Long {
        return sharedPreferences.getLong("last_successful_sync_wallclock", 0L)
    }

    actual fun setPendingSyncUpload(pending: Boolean) {
        sharedPreferences.edit().putBoolean("pending_sync_upload", pending).commit()
    }

    actual fun hasPendingSyncUpload(): Boolean {
        return sharedPreferences.getBoolean("pending_sync_upload", false)
    }

    private fun putOrRemoveString(key: String, value: String?) {
        if (value == null) {
            sharedPreferences.edit().remove(key).commit()
        } else {
            sharedPreferences.edit().putString(key, value).commit()
        }
    }

    actual fun saveSyncProviderMode(mode: SyncProviderMode) {
        sharedPreferences.edit().putString("sync_provider_mode", mode.name).commit()
    }

    actual fun getSyncProviderMode(): SyncProviderMode {
        return SyncProviderMode.SAF_FILE
    }

    actual fun saveSyncRole(role: SyncRole) {
        sharedPreferences.edit().putString("sync_role", role.name).commit()
    }

    actual fun getSyncRole(): SyncRole {
        val raw = sharedPreferences.getString("sync_role", null) ?: return SyncRole.NONE
        return runCatching { SyncRole.valueOf(raw) }.getOrDefault(SyncRole.NONE)
    }

    actual fun saveSafFileUri(uri: String?) {
        putOrRemoveString("saf_file_uri", uri)
    }

    actual fun getSafFileUri(): String? {
        return sharedPreferences.getString("saf_file_uri", null)
    }

    actual fun saveGrantedPartnerEmail(email: String?) {
        putOrRemoveString("granted_partner_email", email)
    }

    actual fun getGrantedPartnerEmail(): String? {
        return sharedPreferences.getString("granted_partner_email", null)
    }

    actual fun savePartnerPermissionId(permissionId: String?) {
        putOrRemoveString("partner_permission_id", permissionId)
    }

    actual fun getPartnerPermissionId(): String? {
        return sharedPreferences.getString("partner_permission_id", null)
    }

    actual fun saveLastUploadedContentHash(hash: String?) {
        putOrRemoveString("last_uploaded_content_hash", hash)
    }

    actual fun getLastUploadedContentHash(): String? {
        return sharedPreferences.getString("last_uploaded_content_hash", null)
    }

    actual fun saveLastImportedVersion(version: Long) {
        sharedPreferences.edit().putLong("last_imported_version", version).commit()
    }

    actual fun getLastImportedVersion(): Long {
        return sharedPreferences.getLong("last_imported_version", 0L)
    }
}
