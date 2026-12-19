package com.example.inappbrowser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.example.inappbrowser.browser.BrowserViewModel
import com.example.inappbrowser.browser.MediaPlaybackService
import com.example.inappbrowser.ui.browser.BrowserScreen
import com.example.inappbrowser.ui.theme.InAppBrowserTheme

class MainActivity : ComponentActivity() {

    private val browserViewModel: BrowserViewModel by viewModels()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Best-effort for background media notification */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()
        handleIncomingIntent(intent)
        enableEdgeToEdge()
        setContent {
            InAppBrowserTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    BrowserScreen(browserViewModel = browserViewModel)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        MediaPlaybackService.stop(this)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations &&
            browserViewModel.backgroundPlayEnabled.value &&
            browserViewModel.hasActiveWebPage()
        ) {
            MediaPlaybackService.start(this, browserViewModel.activeTabTitle())
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            MediaPlaybackService.stop(this)
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val url = intent.dataString
            if (!url.isNullOrBlank()) {
                browserViewModel.openNewTab(url)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
