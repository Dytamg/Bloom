package com.bloom.sync

object SyncRoleResolver {
    fun isOwnerMode(
        role: SyncRole,
        targetSyncId: String?,
        userId: String? = null,
        safFileUri: String? = null,
        recoverySafUri: String? = null
    ): Boolean {
        return when (role) {
            SyncRole.OWNER -> true
            SyncRole.PARTNER -> false
            SyncRole.NONE -> isLegacyOwner(targetSyncId, userId, safFileUri, recoverySafUri)
        }
    }

    fun isPartnerMode(
        role: SyncRole,
        targetSyncId: String?,
        userId: String? = null
    ): Boolean {
        return when (role) {
            SyncRole.OWNER -> false
            SyncRole.PARTNER -> true
            SyncRole.NONE -> !targetSyncId.isNullOrEmpty() && userId.isNullOrEmpty()
        }
    }

    fun isOwnerMode(storage: SyncKeyValueStore): Boolean {
        return isOwnerMode(
            role = storage.getSyncRole(),
            targetSyncId = storage.getTargetSyncId(),
            userId = storage.getUserId(),
            safFileUri = storage.getSafFileUri(),
            recoverySafUri = storage.getRecoverySafUri()
        )
    }

    private fun isLegacyOwner(
        targetSyncId: String?,
        userId: String?,
        safFileUri: String?,
        recoverySafUri: String?
    ): Boolean {
        if (!targetSyncId.isNullOrEmpty()) return false
        return !userId.isNullOrEmpty() || !safFileUri.isNullOrBlank() || !recoverySafUri.isNullOrBlank()
    }
}
