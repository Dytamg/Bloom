package com.bloom.ffi

import com.bloom.sync.PartnerPermissions

expect class RustBridge {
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
    fun analyzeSymptomCycle(
        history: List<com.bloom.db.CycleEntry>,
        latestBleedingDate: String?,
        priorCycleLength: Int
    ): com.bloom.tracker.SymptomCycleAnalysisResult

    fun encryptForSync(payloadJson: String, sharedKeyBase64: String): String
    fun decryptFromSync(encryptedBase64: String, sharedKeyBase64: String): String
}
