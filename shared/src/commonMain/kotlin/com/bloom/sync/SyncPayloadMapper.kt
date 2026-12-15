@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.sync

import com.bloom.db.BirthControl
import com.bloom.db.BloomDatabase
import com.bloom.db.CycleEntry
import com.bloom.db.PregnancyTest
import com.bloom.db.Reminder
import com.bloom.utils.AppJson
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.LocalDate
import kotlin.time.Clock

internal data class LocalSyncSnapshot(
    val permissions: PartnerPermissions,
    val birthControl: BirthControl?,
    val entries: List<CycleEntry>,
    val pregnancyTests: List<PregnancyTest>,
    val reminders: List<Reminder>
)

internal data class ValidatedSyncData(
    val entries: List<ValidatedEntry>,
    val tests: List<ValidatedPregnancyTest>,
    val reminders: List<ValidatedReminder>
)

internal data class ValidatedEntry(
    val date: String,
    val intensity: Int,
    val notes: String?,
    val sexualRelations: String?,
    val painLevel: Int?,
    val symptoms: String?
)

internal data class ValidatedPregnancyTest(
    val date: String,
    val result: String
)

internal data class ValidatedReminder(
    val type: String,
    val frequency: String,
    val timeOfDay: String?,
    val nextDate: String?,
    val isActive: Boolean
)

internal object SyncPayloadMapper {
    private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val HTML_TAG_REGEX = Regex("<[^>]*>")

    fun readSnapshot(database: BloomDatabase, permissions: PartnerPermissions): LocalSyncSnapshot {
        val queries = database.cycleQueries
        return LocalSyncSnapshot(
            permissions = permissions,
            birthControl = queries.getBirthControl().executeAsOneOrNull(),
            entries = queries.selectAllEntries().executeAsList(),
            pregnancyTests = queries.selectAllPregnancyTests().executeAsList(),
            reminders = queries.selectAllReminders().executeAsList()
        )
    }

    fun buildPartnerPayload(
        snapshot: LocalSyncSnapshot,
        nowMs: Long,
        payloadVersion: Long
    ): SyncPayload {
        val perms = snapshot.permissions
        return SyncPayload(
            lastUpdated = nowMs,
            birthControl = mapFilteredBirthControl(snapshot.birthControl, perms),
            entries = snapshot.entries.mapNotNull { mapAndFilterEntry(it, perms) },
            pregnancyTests = mapFilteredPregnancyTests(snapshot.pregnancyTests, perms),
            reminders = mapFilteredReminders(snapshot.reminders, perms),
            permissions = perms,
            payloadVersion = payloadVersion
        )
    }

    fun buildFullOwnerBackupPayload(
        snapshot: LocalSyncSnapshot,
        nowMs: Long,
        payloadVersion: Long,
        ownerUserId: String?
    ): SyncPayload {
        return SyncPayload(
            lastUpdated = nowMs,
            birthControl = snapshot.birthControl?.let {
                SyncBirthControl(it.type, it.isActive ?: true, it.reminderTime)
            },
            entries = snapshot.entries.map {
                SyncEntry(
                    date = it.date,
                    intensity = it.intensity ?: 0,
                    notes = it.notes,
                    sexualRelations = it.sexualRelations,
                    painLevel = it.painLevel,
                    symptoms = it.symptoms
                )
            },
            pregnancyTests = snapshot.pregnancyTests.map { SyncPregnancyTest(it.date, it.result) },
            reminders = snapshot.reminders.map {
                SyncReminder(it.type, it.frequency, it.timeOfDay, it.nextDate, it.isActive ?: true)
            },
            permissions = snapshot.permissions,
            payloadVersion = payloadVersion,
            ownerUserId = ownerUserId,
            isFullOwnerBackup = true
        )
    }

    fun mapAndFilterEntry(entry: CycleEntry, permissions: PartnerPermissions): SyncEntry? {
        val redactedIntensity = calculateRedactedIntensity(entry, permissions)
        val sharedNotes = if (permissions.shareNotes) entry.notes else null
        val sharedSymptoms = if (permissions.shareSymptomsMoods) entry.symptoms else null
        val sharedPainLevel = if (permissions.shareSymptomsMoods) entry.painLevel else null
        val sharedSexualRelations = if (permissions.shareSexualActivity) entry.sexualRelations else null

        if (!hasSharedContent(redactedIntensity, sharedNotes, sharedSymptoms, sharedPainLevel, sharedSexualRelations)) {
            return null
        }
        return SyncEntry(
            date = entry.date,
            intensity = redactedIntensity,
            notes = sharedNotes,
            sexualRelations = sharedSexualRelations,
            painLevel = sharedPainLevel,
            symptoms = sharedSymptoms
        )
    }

    fun mapFilteredReminders(
        reminders: List<Reminder>,
        permissions: PartnerPermissions
    ): List<SyncReminder> {
        if (!permissions.shareReminders) return emptyList()
        return reminders.map {
            SyncReminder(it.type, it.frequency, it.timeOfDay, it.nextDate, it.isActive ?: true)
        }
    }

    private fun mapFilteredBirthControl(
        birthControl: BirthControl?,
        permissions: PartnerPermissions
    ): SyncBirthControl? {
        if (!permissions.shareBirthControl || birthControl == null) return null
        return SyncBirthControl(birthControl.type, birthControl.isActive ?: true, birthControl.reminderTime)
    }

    private fun mapFilteredPregnancyTests(
        tests: List<PregnancyTest>,
        permissions: PartnerPermissions
    ): List<SyncPregnancyTest> {
        if (!permissions.sharePregnancyTests) return emptyList()
        return tests.map { SyncPregnancyTest(it.date, it.result) }
    }

    private fun calculateRedactedIntensity(entry: CycleEntry, permissions: PartnerPermissions): Int {
        val originalIntensity = entry.intensity ?: 0
        if (!permissions.shareCyclePhase) return 0
        if (permissions.shareFlowIntensity) return originalIntensity
        return if (originalIntensity > 0) 1 else 0
    }

    private fun hasSharedContent(
        intensity: Int,
        notes: String?,
        symptoms: String?,
        painLevel: Int?,
        sexual: String?
    ): Boolean {
        val hasEntryFields = intensity > 0 || !notes.isNullOrBlank() || !symptoms.isNullOrEmpty()
        val hasSecondaryFields = (painLevel ?: 0) > 0 || !sexual.isNullOrEmpty()
        return hasEntryFields || hasSecondaryFields
    }

    fun decodePayloadOrNull(rawJson: String, onWarning: (String) -> Unit): SyncPayload? {
        return try {
            AppJson.decodeFromString<SyncPayload>(rawJson)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            onWarning("Received malformed sync payload.")
            null
        }
    }

    fun decodeAndValidatePayloadHeader(
        rawJson: String,
        forceResync: Boolean,
        lastImportedVersion: Long,
        lastSyncTimestamp: Long,
        onWarning: (String) -> Unit
    ): SyncPayload? {
        val payload = decodePayloadOrNull(rawJson, onWarning) ?: return null
        if (!forceResync && payload.payloadVersion > 0L && payload.payloadVersion < lastImportedVersion) {
            throw StaleSyncPayloadException("Sync skipped: remote payload version is older than last imported version.")
        }
        if (!validatePayloadTimestamp(payload, forceResync, lastSyncTimestamp, onWarning)) return null
        if (!validatePayloadItemCounts(payload, onWarning)) return null
        return payload
    }

    private fun validatePayloadTimestamp(
        payload: SyncPayload,
        forceResync: Boolean,
        lastTs: Long,
        onWarning: (String) -> Unit
    ): Boolean {
        if (payload.lastUpdated <= 0L) {
            onWarning("Sync payload has an invalid timestamp.")
            return false
        }
        if (forceResync) return true
        if (lastTs > 0L && payload.lastUpdated < lastTs - 300_000L) {
            onWarning("Sync skipped: remote timestamp is older than last sync (possible clock skew). Use force resync if clocks changed.")
            return false
        }
        val now = Clock.System.now().toEpochMilliseconds()
        if (payload.lastUpdated > now + 86_400_000L) {
            onWarning("Sync skipped: remote timestamp is more than 24 hours in the future (check device clock).")
            return false
        }
        return true
    }

    fun validatePayloadItemCounts(payload: SyncPayload, onWarning: (String) -> Unit): Boolean {
        val exceedsLimit = payload.entries.size > 5000 ||
            payload.pregnancyTests.size > 1000 ||
            payload.reminders.size > 100
        if (exceedsLimit) {
            onWarning("Sync payload exceeds item count limits.")
            return false
        }
        return true
    }

    fun validatePayloadItems(payload: SyncPayload): ValidatedSyncData {
        return ValidatedSyncData(
            entries = payload.entries.mapNotNull { validateSingleEntry(it) },
            tests = payload.pregnancyTests.mapNotNull { validateSingleTest(it) },
            reminders = payload.reminders.mapNotNull { validateSingleReminder(it) }
        )
    }

    fun commitPayloadToDatabase(
        database: BloomDatabase,
        payload: SyncPayload,
        validatedData: ValidatedSyncData
    ) {
        val queries = database.cycleQueries
        database.transaction {
            queries.deleteAllEntries()
            queries.deleteAllPregnancyTests()
            queries.deleteAllReminders()

            val bcType = sanitizeText(payload.birthControl?.type, 50)
            if (payload.birthControl != null && !bcType.isNullOrEmpty()) {
                val bcReminder = sanitizeText(payload.birthControl.reminderTime, 50)
                queries.setBirthControlWithReminder(bcType, bcReminder, payload.birthControl.isActive)
            } else {
                queries.deleteBirthControl()
            }

            validatedData.entries.forEach { entry ->
                queries.insertEntry(entry.date, entry.intensity, entry.notes, entry.sexualRelations, entry.painLevel, entry.symptoms)
            }
            validatedData.tests.forEach { pt ->
                queries.insertPregnancyTest(pt.date, pt.result)
            }
            validatedData.reminders.forEach { rm ->
                queries.insertReminder(rm.type, rm.frequency, rm.timeOfDay, rm.nextDate, rm.isActive)
            }
        }
    }

    private fun validateSingleEntry(entry: SyncEntry): ValidatedEntry? {
        if (!isValidCalendarDate(entry.date)) return null
        return ValidatedEntry(
            date = entry.date,
            intensity = entry.intensity.coerceIn(0, 5),
            notes = sanitizeText(entry.notes, 500),
            sexualRelations = sanitizeText(entry.sexualRelations, 50),
            painLevel = entry.painLevel?.coerceIn(0, 10),
            symptoms = sanitizeText(entry.symptoms, 200)
        )
    }

    private fun validateSingleTest(pt: SyncPregnancyTest): ValidatedPregnancyTest? {
        val cleanResult = sanitizeText(pt.result, 100)
        if (!isValidCalendarDate(pt.date) || cleanResult.isNullOrEmpty()) return null
        return ValidatedPregnancyTest(pt.date, cleanResult)
    }

    private fun validateSingleReminder(rm: SyncReminder): ValidatedReminder? {
        val cleanType = sanitizeText(rm.type, 50)
        if (cleanType.isNullOrEmpty()) return null
        val cleanFreq = sanitizeText(rm.frequency, 50) ?: ""
        val cleanTime = sanitizeText(rm.timeOfDay, 50)
        val validNext = if (rm.nextDate != null && isValidCalendarDate(rm.nextDate)) rm.nextDate else null
        return ValidatedReminder(cleanType, cleanFreq, cleanTime, validNext, rm.isActive)
    }

    private fun isValidCalendarDate(dateStr: String): Boolean {
        if (!DATE_REGEX.matches(dateStr)) return false
        return try {
            LocalDate.parse(dateStr)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitizeText(value: String?, maxLen: Int): String? {
        return value?.take(maxLen)?.replace(HTML_TAG_REGEX, "")?.trim()
    }
}
