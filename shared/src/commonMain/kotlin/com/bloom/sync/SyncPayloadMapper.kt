@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.bloom.sync

import com.bloom.db.BirthControl
import com.bloom.db.BloomDatabase
import com.bloom.db.CycleEntry
import com.bloom.db.PregnancyTest
import com.bloom.db.Reminder
import com.bloom.ffi.RustBridge
import com.bloom.utils.AppJson
import kotlinx.serialization.Serializable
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

@Serializable
private data class ValidateSyncRequestWire(
    val rawJson: String,
    val forceResync: Boolean = false,
    val lastImportedVersion: Long = 0L,
    val lastSyncTimestamp: Long = 0L,
    val nowMs: Long = 0L,
    val validateHeader: Boolean = true
)

@Serializable
private data class ValidateSyncResponseWire(
    val status: String = "warning",
    val message: String? = null,
    val payload: SyncPayload? = null
)

@Serializable
private data class BuildPartnerPayloadRequestWire(
    val lastUpdated: Long,
    val payloadVersion: Long,
    val permissions: PartnerPermissions,
    val birthControl: SyncBirthControl? = null,
    val entries: List<SyncEntry> = emptyList(),
    val pregnancyTests: List<SyncPregnancyTest> = emptyList(),
    val reminders: List<SyncReminder> = emptyList()
)

internal object SyncPayloadMapper {
    private val rustBridge by lazy { RustBridge() }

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
        val req = BuildPartnerPayloadRequestWire(
            lastUpdated = nowMs,
            payloadVersion = payloadVersion,
            permissions = snapshot.permissions,
            birthControl = snapshot.birthControl?.toSyncBirthControl(),
            entries = snapshot.entries.map { it.toSyncEntry() },
            pregnancyTests = snapshot.pregnancyTests.map { SyncPregnancyTest(it.date, it.result) },
            reminders = snapshot.reminders.map { it.toSyncReminder() }
        )
        val json = rustBridge.buildPartnerPayloadJson(
            AppJson.encodeToString(BuildPartnerPayloadRequestWire.serializer(), req)
        )
        return AppJson.decodeFromString(SyncPayload.serializer(), json)
    }

    fun buildFullOwnerBackupPayload(
        snapshot: LocalSyncSnapshot,
        nowMs: Long,
        payloadVersion: Long,
        ownerUserId: String?
    ): SyncPayload {
        return SyncPayload(
            lastUpdated = nowMs,
            birthControl = snapshot.birthControl?.toSyncBirthControl(),
            entries = snapshot.entries.map { it.toSyncEntry() },
            pregnancyTests = snapshot.pregnancyTests.map { SyncPregnancyTest(it.date, it.result) },
            reminders = snapshot.reminders.map { it.toSyncReminder() },
            permissions = snapshot.permissions,
            payloadVersion = payloadVersion,
            ownerUserId = ownerUserId,
            isFullOwnerBackup = true
        )
    }

    fun mapAndFilterEntry(entry: CycleEntry, permissions: PartnerPermissions): SyncEntry? {
        val req = BuildPartnerPayloadRequestWire(
            lastUpdated = 1L,
            payloadVersion = 0L,
            permissions = permissions,
            entries = listOf(entry.toSyncEntry())
        )
        val json = rustBridge.buildPartnerPayloadJson(
            AppJson.encodeToString(BuildPartnerPayloadRequestWire.serializer(), req)
        )
        return AppJson.decodeFromString(SyncPayload.serializer(), json).entries.firstOrNull()
    }

    fun mapFilteredReminders(
        reminders: List<Reminder>,
        permissions: PartnerPermissions
    ): List<SyncReminder> {
        if (!permissions.shareReminders) return emptyList()
        return reminders.map { it.toSyncReminder() }
    }

    private fun runRustValidation(request: ValidateSyncRequestWire, onWarning: (String) -> Unit): SyncPayload? {
        val responseJson = rustBridge.validateSyncPayloadJson(
            AppJson.encodeToString(ValidateSyncRequestWire.serializer(), request)
        )
        val response = AppJson.decodeFromString(ValidateSyncResponseWire.serializer(), responseJson)
        return when (response.status) {
            "ok" -> response.payload
            "stale" -> throw StaleSyncPayloadException(
                response.message ?: "Sync skipped: remote payload version is older than last imported version."
            )
            else -> {
                onWarning(response.message ?: "Received malformed sync payload.")
                null
            }
        }
    }

    fun decodePayloadOrNull(rawJson: String, onWarning: (String) -> Unit): SyncPayload? =
        runRustValidation(
            ValidateSyncRequestWire(rawJson = rawJson, validateHeader = false),
            onWarning
        )

    fun decodeAndValidatePayloadHeader(
        rawJson: String,
        forceResync: Boolean,
        lastImportedVersion: Long,
        lastSyncTimestamp: Long,
        onWarning: (String) -> Unit
    ): SyncPayload? = runRustValidation(
        ValidateSyncRequestWire(
            rawJson = rawJson,
            forceResync = forceResync,
            lastImportedVersion = lastImportedVersion,
            lastSyncTimestamp = lastSyncTimestamp,
            nowMs = Clock.System.now().toEpochMilliseconds(),
            validateHeader = true
        ),
        onWarning
    )

    fun validatePayloadItemCounts(payload: SyncPayload, onWarning: (String) -> Unit): Boolean =
        runRustValidation(
            ValidateSyncRequestWire(
                rawJson = AppJson.encodeToString(SyncPayload.serializer(), payload),
                validateHeader = false
            ),
            onWarning
        ) != null

    fun validatePayloadItems(payload: SyncPayload): ValidatedSyncData {
        val cleaned = runRustValidation(
            ValidateSyncRequestWire(
                rawJson = AppJson.encodeToString(SyncPayload.serializer(), payload),
                validateHeader = false
            )
        ) {} ?: return ValidatedSyncData(emptyList(), emptyList(), emptyList())
        return ValidatedSyncData(
            entries = cleaned.entries.map {
                ValidatedEntry(it.date, it.intensity, it.notes, it.sexualRelations, it.painLevel, it.symptoms)
            },
            tests = cleaned.pregnancyTests.map { ValidatedPregnancyTest(it.date, it.result) },
            reminders = cleaned.reminders.map {
                ValidatedReminder(it.type, it.frequency, it.timeOfDay, it.nextDate, it.isActive)
            }
        )
    }

    fun commitSanitizedPayloadToDatabase(
        database: BloomDatabase,
        sanitizedPayload: SyncPayload
    ) {
        val queries = database.cycleQueries
        val cleanedBc = sanitizedPayload.birthControl
        database.transaction {
            queries.deleteAllEntries()
            queries.deleteAllPregnancyTests()
            queries.deleteAllReminders()

            if (cleanedBc != null) {
                queries.setBirthControlWithReminder(cleanedBc.type, cleanedBc.reminderTime, cleanedBc.isActive)
            } else {
                queries.deleteBirthControl()
            }

            sanitizedPayload.entries.forEach { entry ->
                queries.insertEntry(entry.date, entry.intensity, entry.notes, entry.sexualRelations, entry.painLevel, entry.symptoms)
            }
            sanitizedPayload.pregnancyTests.forEach { pt ->
                queries.insertPregnancyTest(pt.date, pt.result)
            }
            sanitizedPayload.reminders.forEach { rm ->
                queries.insertReminder(rm.type, rm.frequency, rm.timeOfDay, rm.nextDate, rm.isActive)
            }
        }
    }

    fun commitPayloadToDatabase(
        database: BloomDatabase,
        payload: SyncPayload,
        validatedData: ValidatedSyncData
    ) {
        val queries = database.cycleQueries
        val cleanedBc = runRustValidation(
            ValidateSyncRequestWire(
                rawJson = AppJson.encodeToString(
                    SyncPayload.serializer(),
                    SyncPayload(lastUpdated = payload.lastUpdated, birthControl = payload.birthControl)
                ),
                validateHeader = false
            )
        ) {}?.birthControl
        database.transaction {
            queries.deleteAllEntries()
            queries.deleteAllPregnancyTests()
            queries.deleteAllReminders()

            if (cleanedBc != null) {
                queries.setBirthControlWithReminder(cleanedBc.type, cleanedBc.reminderTime, cleanedBc.isActive)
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

    private fun BirthControl.toSyncBirthControl() =
        SyncBirthControl(type, isActive ?: true, reminderTime)

    private fun CycleEntry.toSyncEntry() =
        SyncEntry(date, intensity ?: 0, notes, sexualRelations, painLevel, symptoms)

    private fun Reminder.toSyncReminder() =
        SyncReminder(type, frequency, timeOfDay, nextDate, isActive ?: true)
}
