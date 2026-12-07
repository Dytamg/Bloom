package com.bloom.sync

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

const val SAF_SYNC_TARGET_ID = "saf_local_sync"

enum class SyncProviderMode {
    DRIVE_API,
    SAF_FILE
}

enum class SyncRole {
    NONE,
    OWNER,
    PARTNER
}

class SafAccessLostException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

@Serializable
data class SyncEntry(
    val date: String,
    val intensity: Int,
    val notes: String?,
    val sexualRelations: String? = null,
    val painLevel: Int? = null,
    val symptoms: String? = null
)

@Serializable
data class SyncBirthControl(
    val type: String,
    val isActive: Boolean = true,
    val reminderTime: String? = null
)

@Serializable
data class SyncPregnancyTest(
    val date: String,
    val result: String
)

@Serializable
data class SyncReminder(
    val type: String,
    val frequency: String = "",
    val timeOfDay: String? = null,
    val nextDate: String? = null,
    val isActive: Boolean = true
)

/**
 * Serializes [PartnerPermissions] canonically as a JSON object while accepting
 * either a canonical JSON object (snake_case or camelCase) or a legacy integer bitmask.
 */
object PartnerPermissionsFlexibleSerializer : KSerializer<PartnerPermissions?> {
    private val delegate = PartnerPermissions.serializer().nullable
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: PartnerPermissions?) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): PartnerPermissions? {
        if (decoder !is JsonDecoder) {
            return delegate.deserialize(decoder)
        }
        return when (val element = decoder.decodeJsonElement()) {
            is JsonNull -> null
            is JsonPrimitive -> element.intOrNull?.let { PartnerPermissions.fromBitmask(it) }
            is JsonObject -> decodePermissionsObject(element)
            else -> null
        }
    }

    private fun decodePermissionsObject(obj: JsonObject): PartnerPermissions {
        fun flag(snake: String, camel: String): Boolean =
            (obj[snake] as? JsonPrimitive)?.booleanOrNull
                ?: (obj[camel] as? JsonPrimitive)?.booleanOrNull
                ?: false

        return PartnerPermissions(
            shareCyclePhase = flag("share_cycle_phase", "shareCyclePhase"),
            shareFlowIntensity = flag("share_flow_intensity", "shareFlowIntensity"),
            shareSymptomsMoods = flag("share_symptoms_moods", "shareSymptomsMoods"),
            shareBirthControl = flag("share_birth_control", "shareBirthControl"),
            sharePregnancyTests = flag("share_pregnancy_tests", "sharePregnancyTests"),
            shareSexualActivity = flag("share_sexual_activity", "shareSexualActivity")
        )
    }
}

@Serializable
data class SyncPayload(
    val lastUpdated: Long,
    val birthControl: SyncBirthControl? = null,
    val entries: List<SyncEntry> = emptyList(),
    val pregnancyTests: List<SyncPregnancyTest> = emptyList(),
    val reminders: List<SyncReminder> = emptyList(),
    @Serializable(with = PartnerPermissionsFlexibleSerializer::class)
    val permissions: PartnerPermissions? = null,
    val payloadVersion: Long = 0L,
    val ownerUserId: String? = null,
    val isFullOwnerBackup: Boolean = false
)

internal const val SYNC_ENVELOPE_PREFIX = "BLOOM_V2:"

internal fun computeSyncKeyId(key: ByteArray): String {
    val prefix = "bloom_sync_key_id_v1:".encodeToByteArray()
    val input = ByteArray(prefix.size + key.size)
    prefix.copyInto(input, 0)
    key.copyInto(input, prefix.size)
    return sha256Hex(input).take(16)
}

internal fun wrapSyncEnvelope(key: ByteArray, ciphertextBase64: String): String =
    "$SYNC_ENVELOPE_PREFIX${computeSyncKeyId(key)}:$ciphertextBase64"

internal fun unwrapSyncEnvelope(rawBlob: String): Pair<String?, String> {
    if (!rawBlob.startsWith(SYNC_ENVELOPE_PREFIX)) return null to rawBlob
    val afterPrefix = rawBlob.removePrefix(SYNC_ENVELOPE_PREFIX)
    val colonIdx = afterPrefix.indexOf(':')
    if (colonIdx <= 0) return null to rawBlob
    return afterPrefix.substring(0, colonIdx) to afterPrefix.substring(colonIdx + 1)
}

private val SHA256_K = intArrayOf(
    0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
    0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
    0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
    0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
    0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
    0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
    0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
    0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
    0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
    0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt()
)

internal fun sha256Hex(input: ByteArray): String {
    val bitLen = input.size.toLong() * 8L
    val paddedLen = ((input.size + 9 + 63) / 64) * 64
    val padded = ByteArray(paddedLen)
    input.copyInto(padded)
    padded[input.size] = 0x80.toByte()
    for (i in 0 until 8) {
        padded[paddedLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
    }

    val h = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
        0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19
    )
    val w = IntArray(64)
    for (offset in 0 until paddedLen step 64) {
        sha256CompressBlock(padded, offset, h, w)
    }
    return buildString(64) {
        for (value in h) {
            for (shift in 28 downTo 0 step 4) {
                append(((value ushr shift) and 0xF).toString(16))
            }
        }
    }
}

private fun sha256CompressBlock(padded: ByteArray, offset: Int, h: IntArray, w: IntArray) {
    for (i in 0 until 16) {
        val j = offset + i * 4
        w[i] = ((padded[j].toInt() and 0xFF) shl 24) or
            ((padded[j + 1].toInt() and 0xFF) shl 16) or
            ((padded[j + 2].toInt() and 0xFF) shl 8) or
            (padded[j + 3].toInt() and 0xFF)
    }
    for (i in 16 until 64) {
        val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
        val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
        w[i] = w[i - 16] + s0 + w[i - 7] + s1
    }
    var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
    var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
    for (i in 0 until 64) {
        val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
        val ch = (e and f) xor (e.inv() and g)
        val temp1 = hh + s1 + ch + SHA256_K[i] + w[i]
        val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
        val maj = (a and b) xor (a and c) xor (b and c)
        val temp2 = s0 + maj
        hh = g; g = f; f = e; e = d + temp1
        d = c; c = b; b = a; a = temp1 + temp2
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += d
    h[4] += e; h[5] += f; h[6] += g; h[7] += hh
}
