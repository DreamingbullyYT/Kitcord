package dev.kitcord.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * Temporary bootstrap screen used only to verify APK startup and the JNI connection.
 * The product UI will be designed after the Android core and media adapters are ready.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val nativeStatus = runCatching {
            "Rust core ${NativeCore.nativeVersion()} · state ${NativeCore.nativeInitialState()} · protocol modules ${NativeCore.nativeProtocolModuleCount()}"
        }.getOrElse {
            "Native core unavailable: ${it.javaClass.simpleName}"
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = nativeStatus)
                    }
                }
            }
        }
    }
}
