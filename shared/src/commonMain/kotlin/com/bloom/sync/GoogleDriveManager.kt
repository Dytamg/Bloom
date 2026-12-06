package com.bloom.sync

interface SyncBlobClient {
    suspend fun pushSyncBlob(
        encryptedData: ByteArray,
        preferredFileId: String? = null,
        partnerEmail: String? = null,
        onPreferredFileNotFound: (() -> Unit)? = null
    ): String?

    suspend fun pullSyncBlob(): String?

    suspend fun downloadPublicSyncBlob(fileId: String): String?

    suspend fun deleteSyncBlob(): Boolean
}
