package com.lossless.videocutter

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lossless.videocutter.ui.MainScreen
import com.lossless.videocutter.ui.theme.LosslessCutterTheme
import com.lossless.videocutter.util.CrashLogger

class MainActivity : ComponentActivity() {

    private var pendingIncomingUri by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogger.install(applicationContext)
        CrashLogger.recordBreadcrumb("MainActivity.onCreate")
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            pendingIncomingUri = extractVideoUriFromIntent(intent)
        }

        setContent {
            LosslessCutterTheme {
                MainScreen(
                    incomingVideoUri = pendingIncomingUri,
                    onConsumeIncomingUri = { pendingIncomingUri = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractVideoUriFromIntent(intent)?.let { uri ->
            pendingIncomingUri = uri
        }
    }

    @Suppress("DEPRECATION")
    private fun extractVideoUriFromIntent(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
    }
}
