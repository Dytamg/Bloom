package com.bloom.ffi

import com.bloom.sync.PartnerPermissions
import kotlinx.serialization.Serializable

@Serializable
private data class RustSyncEntryWire(
    val date: String,
    val intensity: Int,
    val notes: String? = null
)

@Serializable
private data class RustSymptomRowWire(
    val date: String,
    val intensity: Int,
    val painLevel: Int? = null,
    val symptoms: String? = null
)

@Serializable
private data class RustUnwrappedEnvelopeWire(
    val keyId: String? = null,
    val ciphertext: String = ""
)

actual class RustBridge actual constructor() {
    companion object {
        private const val NATIVE_NOT_LOADED_MSG = "Native Rust crypto library not loaded"
        var isLoaded = false

        init {
            try {
                System.loadLibrary("rust_core")
                isLoaded = true
            } catch (e: Throwable) {
                println("FATAL: Could not load rust_core library: ${e.message}")
                isLoaded = false
            }
        }
    }

    private external fun calculate_cycle_phase(lastPeriodDate: String, avgLength: Int): String?
    private external fun analyze_cycle_history(datesCsv: String): String?
    private external fun derive_key(pin: ByteArray, salt: ByteArray): ByteArray?
    private external fun generate_pin_hash(pin: ByteArray): ByteArray?
    private external fun verify_and_unlock(pinHash: ByteArray, inputPin: ByteArray, salt: ByteArray): Boolean
    private external fun unlock_with_biometric(keyBytes: ByteArray): Boolean
    private external fun lock_database()

    private external fun save_partner_permissions(
        share_cycle_phase: Boolean,
        share_flow_intensity: Boolean,
        share_symptoms_moods: Boolean,
        share_birth_control: Boolean,
        share_pregnancy_tests: Boolean,
        share_sexual_activity: Boolean,
        share_notes: Boolean,
        share_reminders: Boolean
    )

    private external fun get_partner_permissions_json(): String?
    private external fun generate_random_key(): ByteArray?
    private external fun calculateNextCycleNative(historyJson: String): String?
    private external fun calculate_next_cycle_contextual(requestJson: String): String?
    private external fun analyze_symptom_cycle(
        historyJson: String,
        latestBleedingDate: String,
        priorCycleLength: Int
    ): String?
    private external fun encrypt_for_sync(payloadJson: String, sharedKeyBase64: String): String?
    private external fun decrypt_from_sync(encryptedBase64: String, sharedKeyBase64: String): String?
    private external fun sha256_hex(input: ByteArray): String?
    private external fun compute_sync_key_id(keyBytes: ByteArray): String?
    private external fun constant_time_equals(a: String, b: String): Boolean
    private external fun wrap_sync_envelope(keyBytes: ByteArray, ciphertextBase64: String): String?
    private external fun unwrap_sync_envelope(rawBlob: String): String?
    private external fun sanitize_entry_input(entryJson: String): String?
    private external fun validate_sync_payload(requestJson: String): String?
    private external fun build_partner_payload(requestJson: String): String?
    private external fun classify_birth_control(inputJson: String): String?
    private external fun compute_cycle_stats(requestJson: String): String?
    private external fun compute_dashboard_snapshot(requestJson: String): String?

    private fun requireNativeLoaded() {
        if (!isLoaded) {
            throw IllegalStateException(NATIVE_NOT_LOADED_MSG)
        }
    }

    private fun safeCalculateNextCycleNative(historyJson: String): String {
        val defaultJson = """{"expectedPeriodDays":[],"fertileWindow":[],"currentDayOfCycle":1}"""
        if (!isLoaded) return defaultJson
        return runCatching { calculateNextCycleNative(historyJson) }.getOrNull() ?: defaultJson
    }

    actual fun getCyclePredictions(history: List<com.bloom.db.CycleEntry>): com.bloom.tracker.CyclePredictionResult {
        if (!isLoaded) return com.bloom.tracker.CyclePredictionResult()
        val syncHistory = history.map { RustSyncEntryWire(it.date, it.intensity ?: 0, it.notes) }
        val jsonPayload = com.bloom.utils.AppJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(RustSyncEntryWire.serializer()),
            syncHistory
        )
        val resultJson = safeCalculateNextCycleNative(jsonPayload)
        return try {
            com.bloom.utils.AppJson.decodeFromString(
                com.bloom.tracker.CyclePredictionResult.serializer(),
                resultJson
            )
        } catch (_: Exception) {
            com.bloom.tracker.CyclePredictionResult()
        }
    }

    actual fun calculateNextCycleContextualJson(requestJson: String): String {
        val defaultJson = """{"expectedPeriodDays":[],"fertileWindow":[],"currentDayOfCycle":1,"estimatedLength":28,"varianceDays":0,"isIrregular":false}"""
        if (!isLoaded) {
            android.util.Log.e("RustBridge", "Native library not loaded; using fallback for calculateNextCycleContextualJson")
            return defaultJson
        }
        return runCatching { calculate_next_cycle_contextual(requestJson) }.getOrNull() ?: defaultJson
    }

    actual fun analyzeSymptomCycle(
        history: List<com.bloom.db.CycleEntry>,
        latestBleedingDate: String?,
        priorCycleLength: Int
    ): com.bloom.tracker.SymptomCycleAnalysisResult {
        if (!isLoaded) return com.bloom.tracker.SymptomCycleAnalysisResult()
        val payload = history.map {
            RustSymptomRowWire(it.date, it.intensity ?: 0, it.painLevel, it.symptoms)
        }
        val jsonPayload = com.bloom.utils.AppJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(RustSymptomRowWire.serializer()),
            payload
        )
        val resultJson = runCatching {
            analyze_symptom_cycle(jsonPayload, latestBleedingDate.orEmpty(), priorCycleLength)
        }.getOrNull() ?: return com.bloom.tracker.SymptomCycleAnalysisResult()
        return runCatching {
            com.bloom.utils.AppJson.decodeFromString(
                com.bloom.tracker.SymptomCycleAnalysisResult.serializer(),
                resultJson
            )
        }.getOrDefault(com.bloom.tracker.SymptomCycleAnalysisResult())
    }

    actual fun calculatePhase(lastPeriodDate: String, avgLength: Int): String {
        if (!isLoaded) return "Unknown"
        return runCatching { calculate_cycle_phase(lastPeriodDate, avgLength) }.getOrNull() ?: "Unknown"
    }

    actual fun analyzeCycleHistory(datesCsv: String): String {
        if (!isLoaded) return ""
        return runCatching { analyze_cycle_history(datesCsv) }.getOrNull().orEmpty()
    }

    actual fun deriveKey(pin: ByteArray, salt: ByteArray): ByteArray {
        requireNativeLoaded()
        val key = runCatching { derive_key(pin, salt) }.getOrElse {
            android.util.Log.e("RustBridge", "Cryptographic key derivation failed", it)
            throw IllegalStateException("Native key derivation failed", it)
        } ?: throw IllegalStateException("Native key derivation returned null")
        if (key.size < 32) {
            key.fill(0)
            android.util.Log.e("RustBridge", "Native key derivation returned insufficient length: ${key.size}")
            throw IllegalStateException("Native key derivation failed")
        }
        return key
    }

    fun deriveKey(pin: String, salt: ByteArray): ByteArray {
        val pinBytes = pin.encodeToByteArray()
        try {
            return deriveKey(pinBytes, salt)
        } finally {
            pinBytes.fill(0)
        }
    }

    actual fun generatePinHash(pin: ByteArray): ByteArray {
        requireNativeLoaded()
        val hash = runCatching { generate_pin_hash(pin) }.getOrElse {
            android.util.Log.e("RustBridge", "PIN hash generation failed", it)
            throw IllegalStateException("Native PIN hash generation failed", it)
        } ?: throw IllegalStateException("Native PIN hash generation returned null")
        if (hash.isEmpty()) {
            throw IllegalStateException("Native PIN hash generation returned empty hash")
        }
        return hash
    }

    fun generatePinHash(pin: String): ByteArray {
        val pinBytes = pin.encodeToByteArray()
        try {
            return generatePinHash(pinBytes)
        } finally {
            pinBytes.fill(0)
        }
    }

    actual fun verifyAndUnlock(pinHash: ByteArray, inputPin: ByteArray, salt: ByteArray): Boolean {
        if (!isLoaded) return false
        return runCatching { verify_and_unlock(pinHash, inputPin, salt) }.getOrDefault(false)
    }

    fun verifyAndUnlock(pinHash: ByteArray, inputPin: String, salt: ByteArray): Boolean {
        val pinBytes = inputPin.encodeToByteArray()
        try {
            return verifyAndUnlock(pinHash, pinBytes, salt)
        } finally {
            pinBytes.fill(0)
        }
    }

    actual fun unlockWithBiometric(keyBytes: ByteArray): Boolean {
        try {
            if (!isLoaded) return false
            return runCatching { unlock_with_biometric(keyBytes) }.getOrDefault(false)
        } finally {
            keyBytes.fill(0)
        }
    }

    actual fun lockDatabase() {
        if (!isLoaded) return
        runCatching { lock_database() }
    }

    actual fun savePartnerPermissions(permissions: PartnerPermissions) {
        if (!isLoaded) return
        runCatching {
            save_partner_permissions(
                permissions.shareCyclePhase,
                permissions.shareFlowIntensity,
                permissions.shareSymptomsMoods,
                permissions.shareBirthControl,
                permissions.sharePregnancyTests,
                permissions.shareSexualActivity,
                permissions.shareNotes,
                permissions.shareReminders
            )
        }
    }

    actual fun getPartnerPermissions(): PartnerPermissions {
        if (!isLoaded) return PartnerPermissions()
        return runCatching {
            val json = get_partner_permissions_json() ?: return PartnerPermissions()
            com.bloom.utils.AppJson.decodeFromString<PartnerPermissions>(json)
        }.getOrDefault(PartnerPermissions())
    }

    actual fun generateRandomKey(): ByteArray {
        requireNativeLoaded()
        val key = runCatching { generate_random_key() }.getOrElse {
            android.util.Log.e("RustBridge", "Cryptographic RNG failed", it)
            throw IllegalStateException("Cryptographic engine failed", it)
        } ?: throw IllegalStateException("Cryptographic engine returned null")
        if (key.size < 32) {
            key.fill(0)
            throw IllegalStateException("Cryptographic engine returned insufficient key length")
        }
        return key
    }

    actual fun encryptForSync(payloadJson: String, sharedKeyBase64: String): String {
        requireNativeLoaded()
        return runCatching { encrypt_for_sync(payloadJson, sharedKeyBase64) }.getOrElse {
            android.util.Log.e("RustBridge", "Sync encryption failed", it)
            throw IllegalStateException("Native sync encryption failed", it)
        }.orEmpty()
    }

    actual fun decryptFromSync(encryptedBase64: String, sharedKeyBase64: String): String {
        requireNativeLoaded()
        return runCatching { decrypt_from_sync(encryptedBase64, sharedKeyBase64) }.getOrElse {
            android.util.Log.e("RustBridge", "Sync decryption failed", it)
            throw IllegalStateException("Native sync decryption failed", it)
        }.orEmpty()
    }

    actual fun sha256Hex(input: ByteArray): String {
        requireNativeLoaded()
        return runCatching { sha256_hex(input) }.getOrElse {
            throw IllegalStateException("Native SHA-256 failed", it)
        } ?: throw IllegalStateException("Native SHA-256 returned null")
    }

    actual fun computeSyncKeyId(key: ByteArray): String {
        requireNativeLoaded()
        return runCatching { compute_sync_key_id(key) }.getOrElse {
            throw IllegalStateException("Native sync key ID failed", it)
        } ?: throw IllegalStateException("Native sync key ID returned null")
    }

    actual fun constantTimeEquals(a: String, b: String): Boolean {
        if (!isLoaded) return false
        return runCatching { constant_time_equals(a, b) }.getOrDefault(false)
    }

    actual fun wrapSyncEnvelope(key: ByteArray, ciphertextBase64: String): String {
        requireNativeLoaded()
        return runCatching { wrap_sync_envelope(key, ciphertextBase64) }.getOrElse {
            throw IllegalStateException("Native envelope wrap failed", it)
        } ?: throw IllegalStateException("Native envelope wrap returned null")
    }

    actual fun unwrapSyncEnvelope(rawBlob: String): Pair<String?, String> {
        requireNativeLoaded()
        val json = runCatching { unwrap_sync_envelope(rawBlob) }.getOrNull() ?: return null to rawBlob
        return runCatching {
            val parsed = com.bloom.utils.AppJson.decodeFromString(RustUnwrappedEnvelopeWire.serializer(), json)
            parsed.keyId to parsed.ciphertext
        }.getOrDefault(null to rawBlob)
    }

    actual fun sanitizeEntryInput(
        intensity: Int,
        notes: String?,
        sexualRelations: String?,
        painLevel: Int?,
        symptoms: String?
    ): com.bloom.tracker.SanitizedEntryInput {
        val raw = com.bloom.tracker.SanitizedEntryInput(
            intensity = intensity,
            notes = notes,
            sexualRelations = sexualRelations,
            painLevel = painLevel,
            symptoms = symptoms
        )
        requireNativeLoaded()
        val inputJson = com.bloom.utils.AppJson.encodeToString(
            com.bloom.tracker.SanitizedEntryInput.serializer(),
            raw
        )
        val resultJson = runCatching { sanitize_entry_input(inputJson) }.getOrNull()
            ?: throw IllegalStateException("Native entry sanitization returned null")
        return runCatching {
            com.bloom.utils.AppJson.decodeFromString(
                com.bloom.tracker.SanitizedEntryInput.serializer(),
                resultJson
            )
        }.getOrElse { throw IllegalStateException("Native entry sanitization returned invalid JSON", it) }
    }

    actual fun validateSyncPayloadJson(requestJson: String): String {
        requireNativeLoaded()
        return runCatching { validate_sync_payload(requestJson) }.getOrElse {
            throw IllegalStateException("Native sync payload validation failed", it)
        } ?: throw IllegalStateException("Native sync payload validation returned null")
    }

    actual fun buildPartnerPayloadJson(requestJson: String): String {
        requireNativeLoaded()
        return runCatching { build_partner_payload(requestJson) }.getOrElse {
            throw IllegalStateException("Native partner payload build failed", it)
        } ?: throw IllegalStateException("Native partner payload build returned null")
    }

    actual fun classifyBirthControlJson(inputJson: String): String {
        if (!isLoaded) {
            android.util.Log.e("RustBridge", "Native library not loaded; using fallback for classifyBirthControlJson")
            return """{"isCopperIud":false,"isAmenorrheic":false,"suppressesFertility":false,"isPausedMode":false}"""
        }
        return runCatching { classify_birth_control(inputJson) }.getOrNull().orEmpty()
    }

    actual fun computeCycleStatsJson(requestJson: String): String {
        if (!isLoaded) {
            android.util.Log.e("RustBridge", "Native library not loaded; using fallback for computeCycleStatsJson")
            return ""
        }
        return runCatching { compute_cycle_stats(requestJson) }.getOrNull().orEmpty()
    }

    actual fun computeDashboardSnapshotJson(requestJson: String): String {
        if (!isLoaded) {
            android.util.Log.e("RustBridge", "Native library not loaded; using fallback for computeDashboardSnapshotJson")
            return ""
        }
        return runCatching { compute_dashboard_snapshot(requestJson) }.getOrNull().orEmpty()
    }
}
