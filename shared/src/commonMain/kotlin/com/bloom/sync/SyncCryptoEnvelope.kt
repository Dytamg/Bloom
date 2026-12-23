package com.bloom.sync

import com.bloom.ffi.RustBridge

internal const val SYNC_ENVELOPE_PREFIX = "BLOOM_V2:"

private val envelopeBridge by lazy { RustBridge() }

internal fun computeSyncKeyId(key: ByteArray): String =
    envelopeBridge.computeSyncKeyId(key)

internal fun constantTimeEquals(a: String, b: String): Boolean =
    envelopeBridge.constantTimeEquals(a, b)

internal fun wrapSyncEnvelope(key: ByteArray, ciphertextBase64: String): String =
    envelopeBridge.wrapSyncEnvelope(key, ciphertextBase64)

internal fun unwrapSyncEnvelope(rawBlob: String): Pair<String?, String> =
    envelopeBridge.unwrapSyncEnvelope(rawBlob)

internal fun sha256Hex(input: ByteArray): String =
    envelopeBridge.sha256Hex(input)
