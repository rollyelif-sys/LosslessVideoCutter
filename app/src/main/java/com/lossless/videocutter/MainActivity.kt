package com.lossless.videocutter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.lossless.videocutter.ui.MainScreen
import com.lossless.videocutter.ui.theme.LosslessCutterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LosslessCutterTheme {
                MainScreen()
            }
        }
    }
}
