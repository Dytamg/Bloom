package com.bloom.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.bloom.db.DriverFactory
import com.bloom.db.createDatabase
import com.bloom.ffi.RustBridge
import com.bloom.notifications.NotificationScheduler
import com.bloom.storage.SecureStorageManager
import com.bloom.sync.BackgroundSyncScheduler
import com.bloom.ui.App
import com.bloom.ui.BloomStartupLoadingSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : FragmentActivity() {
    @Volatile
    private var activeStorage: SecureStorageManager? = null

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        activeStorage?.setAuthFlowActive(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // SECURITY: Prevent background apps/viruses from screen recording or taking screenshots
        // of sensitive health data, PINs, or Sync Codes.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)

        setContent {
            var renderApp by remember { mutableStateOf<(@Composable () -> Unit)?>(null) }

            LaunchedEffect(Unit) {
                val (loadedStorage, loadedApp) = withContext(Dispatchers.IO) {
                    val storage = SecureStorageManager(applicationContext)
                    val (driver, database) = createDatabase(DriverFactory(applicationContext), storage)
                    val rustBridge = RustBridge()
                    val notificationScheduler = NotificationScheduler(applicationContext)
                    val backgroundSyncScheduler = BackgroundSyncScheduler(applicationContext)
                    val composable: @Composable () -> Unit = {
                        App(
                            database,
                            driver,
                            rustBridge,
                            storage,
                            notificationScheduler,
                            backgroundSyncScheduler
                        )
                    }
                    storage to composable
                }
                activeStorage = loadedStorage
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    loadedStorage.setAuthFlowActive(true)
                    requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                renderApp = loadedApp
            }

            val currentApp = renderApp
            if (currentApp == null) {
                BloomStartupLoadingSurface()
            } else {
                currentApp()
            }
        }
    }
}
