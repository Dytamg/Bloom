package com.bloom.ffi

import com.bloom.sync.PartnerPermissions

expect class RustBridge() {
    fun calculatePhase(lastPeriodDate: String, avgLength: Int): String
    fun analyzeCycleHistory(datesCsv: String): String

    fun deriveKey(pin: ByteArray, salt: ByteArray): ByteArray
    fun generatePinHash(pin: ByteArray): ByteArray
    fun verifyAndUnlock(pinHash: ByteArray, inputPin: ByteArray, salt: ByteArray): Boolean
    fun unlockWithBiometric(keyBytes: ByteArray): Boolean
    fun lockDatabase()

    fun savePartnerPermissions(permissions: PartnerPermissions)
    fun getPartnerPermissions(): PartnerPermissions
    fun generateRandomKey(): ByteArray
    fun getCyclePredictions(history: List<com.bloom.db.CycleEntry>): com.bloom.tracker.CyclePredictionResult
    fun calculateNextCycleContextualJson(requestJson: String): String
    fun analyzeSymptomCycle(
        history: List<com.bloom.db.CycleEntry>,
        latestBleedingDate: String?,
        priorCycleLength: Int
    ): com.bloom.tracker.SymptomCycleAnalysisResult

    fun encryptForSync(payloadJson: String, sharedKeyBase64: String): String
    fun decryptFromSync(encryptedBase64: String, sharedKeyBase64: String): String
    fun sha256Hex(input: ByteArray): String
    fun computeSyncKeyId(key: ByteArray): String
    fun constantTimeEquals(a: String, b: String): Boolean
    fun wrapSyncEnvelope(key: ByteArray, ciphertextBase64: String): String
    fun unwrapSyncEnvelope(rawBlob: String): Pair<String?, String>
    fun sanitizeEntryInput(
        intensity: Int,
        notes: String?,
        sexualRelations: String?,
        painLevel: Int?,
        symptoms: String?
    ): com.bloom.tracker.SanitizedEntryInput
    fun validateSyncPayloadJson(requestJson: String): String
    fun buildPartnerPayloadJson(requestJson: String): String
    fun classifyBirthControlJson(inputJson: String): String
    fun computeCycleStatsJson(requestJson: String): String
    fun computeDashboardSnapshotJson(requestJson: String): String
}
