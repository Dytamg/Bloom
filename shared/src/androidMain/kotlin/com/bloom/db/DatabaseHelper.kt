package com.bloom.db

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.bloom.storage.SecureStorageManager
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom

actual class DriverFactory(private val context: Context) {
    private fun loadSqlCipher() {
        System.loadLibrary("sqlcipher")
    }

    private fun buildPassphrase(key: ByteArray): ByteArray {
        val hexChars = "0123456789abcdef".toByteArray()
        val passphrase = ByteArray(key.size * 2 + 3)
        passphrase[0] = 'x'.code.toByte()
        passphrase[1] = '\''.code.toByte()
        passphrase[passphrase.size - 1] = '\''.code.toByte()
        for (i in key.indices) {
            val v = key[i].toInt() and 0xFF
            passphrase[2 + i * 2] = hexChars[v ushr 4]
            passphrase[2 + i * 2 + 1] = hexChars[v and 0x0F]
        }
        return passphrase
    }

    private fun readMasterKeyWithRetry(storage: SecureStorageManager): ByteArray? {
        var lastError: Exception? = null
        for (attempt in 0 until 4) {
            try {
                return storage.getMasterKeyOrThrow()
            } catch (e: KeyStoreException) {
                lastError = e
            } catch (e: ProviderException) {
                lastError = e
            }
            if (attempt < 3) Thread.sleep(100)
        }
        throw lastError ?: IllegalStateException("AndroidKeyStore temporarily unavailable")
    }

    private fun generateAndPersistMasterKey(storage: SecureStorageManager): ByteArray {
        val newKey = ByteArray(32)
        SecureRandom().nextBytes(newKey)
        return try {
            storage.saveMasterKey(newKey)
            newKey
        } catch (e: Exception) {
            newKey.fill(0)
            throw e
        }
    }

    private fun resolveOrCreateKey(storage: SecureStorageManager, dbFile: File): ByteArray {
        readMasterKeyWithRetry(storage)?.let { return it }
        if (dbFile.exists()) {
            archiveCorruptedDatabase(dbFile)
        }
        return generateAndPersistMasterKey(storage)
    }

    private fun archiveCorruptedDatabase(dbFile: File) {
        try {
            val bakFile = File(dbFile.absolutePath + ".bak_" + System.currentTimeMillis())
            dbFile.renameTo(bakFile)
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            File(dbFile.path + "-journal").delete()
        } catch (_: Exception) {}
    }

    private fun openDriverInstance(context: Context, passphrase: ByteArray): SqlDriver {
        val factory = SupportOpenHelperFactory(passphrase)
        val migrationCallback = AndroidSqliteDriver.Callback(SafeMigrationSchema)
        return AndroidSqliteDriver(
            schema = SafeMigrationSchema,
            context = context,
            name = "bloom.db",
            factory = factory,
            callback = migrationCallback
        )
    }

    private fun openVerifiedDriver(context: Context, passphrase: ByteArray): SqlDriver {
        val driver = openDriverInstance(context, passphrase)
        return try {
            driver.executeQuery(null, "SELECT count(*) FROM sqlite_master;", { it.next(); QueryResult.Unit }, 0)
            driver
        } catch (e: Exception) {
            runCatching { driver.close() }
            throw e
        }
    }

    private fun openOrRecoverDatabase(context: Context, passphrase: ByteArray, dbFile: File): SqlDriver {
        if (!dbFile.exists()) {
            return openVerifiedDriver(context, passphrase)
        }
        return try {
            openVerifiedDriver(context, passphrase)
        } catch (_: SQLiteDatabaseCorruptException) {
            archiveCorruptedDatabase(dbFile)
            openVerifiedDriver(context, passphrase)
        } catch (_: SQLiteException) {
            archiveCorruptedDatabase(dbFile)
            openVerifiedDriver(context, passphrase)
        }
    }

    actual fun createDriver(storage: SecureStorageManager): SqlDriver {
        loadSqlCipher()
        val dbFile = context.getDatabasePath("bloom.db")
        val effectiveKey = resolveOrCreateKey(storage, dbFile)
        val passphrase = buildPassphrase(effectiveKey)

        return try {
            openOrRecoverDatabase(context, passphrase, dbFile)
        } finally {
            effectiveKey.fill(0)
            passphrase.fill(0)
        }
    }
}
