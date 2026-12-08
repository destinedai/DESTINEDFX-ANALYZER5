package com.example

import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.di.AppContainer
import com.example.ui.DestinedFXApp
import com.example.ui.DestinedFXViewModel
import com.example.ui.BrandWelcome
import com.example.ui.theme.*
import com.example.security.AppSecurityGuard

class MainActivity : FragmentActivity() {
    companion object {
        @Volatile private var coldStartReported = false
    }
    private var warmStartedAt = 0L

    override fun onRestart() {
        super.onRestart()
        warmStartedAt = android.os.SystemClock.uptimeMillis()
    }

    override fun onResume() {
        super.onResume()
        val startedAt = warmStartedAt
        if (startedAt > 0L) {
            warmStartedAt = 0L
            window.decorView.post {
                com.example.autobot.AutoBotRuntime.timing(
                    "Warm start (return from background to frame)",
                    android.os.SystemClock.uptimeMillis() - startedAt,
                    com.example.autobot.AutoBotRuntime.WARM_BUDGET_MS,
                )
            }
        }
    }

    private var mainViewModel: DestinedFXViewModel? = null
    private val keepAliveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var keepAliveJob: Job? = null
    private val processLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            if (keepAliveJob?.isActive == true) return
            keepAliveJob = keepAliveScope.launch {
                val app = application as? MyApplication ?: return@launch
                while (isActive) {
                    runCatching { app.pingManagedMt5HostActivity() }
                    delay(5 * 60 * 1_000L)
                }
            }
        }
        override fun onStop(owner: LifecycleOwner) {
            keepAliveJob?.cancel()
            keepAliveJob = null
            AppSecurityGuard.lock()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) com.example.data.host.PendingOwnerHostLink.offer(intent?.data)
        (application as MyApplication).let { app -> intent?.data?.takeIf { it.host == "ctrader-callback" }?.let(app::acceptCTraderCallback) }
        com.example.autobot.AutoBotRuntime.init(this)
        com.example.autobot.AutoBotRuntime.routeTo(intent?.getStringExtra(com.example.autobot.AutoBotRuntime.EXTRA_TARGET))
        enableEdgeToEdge()
        ProcessLifecycleOwner.get().lifecycle.addObserver(processLifecycleObserver)

        val createdAt = android.os.SystemClock.uptimeMillis()
        val coldStart = !coldStartReported
        setContent {
            LaunchedEffect(Unit) {
                androidx.compose.runtime.withFrameNanos { }
                val now = android.os.SystemClock.uptimeMillis()
                if (coldStart && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    coldStartReported = true
                    com.example.autobot.AutoBotRuntime.timing(
                        "Cold start (process start to first frame)",
                        now - android.os.Process.getStartUptimeMillis(),
                        com.example.autobot.AutoBotRuntime.COLD_BUDGET_MS,
                    )
                } else {
                    com.example.autobot.AutoBotRuntime.timing(
                        "Activity recreate to first frame", now - createdAt,
                        com.example.autobot.AutoBotRuntime.WARM_BUDGET_MS,
                    )
                }
            }
            val app = (LocalContext.current.applicationContext as MyApplication)
            val initStatus by app.initStatus.collectAsStateWithLifecycle()
            val hostWarmupStatus by app.mt5HostWarmupStatus.collectAsStateWithLifecycle()
            var showBrandWelcome by rememberSaveable { mutableStateOf(true) }
            // Never create dependency-backed ViewModels until initialization explicitly succeeds.
            val isReady = initStatus is MyApplication.InitState.Ready

            if (showBrandWelcome && initStatus !is MyApplication.InitState.Failed) {
                DestinedFXTheme {
                    Surface(modifier = Modifier.fillMaxSize(), color = DarkBackground) {
                        BrandWelcome(onFinished = { showBrandWelcome = false })
                    }
                }
            } else if (isReady) {
                val mainVm: DestinedFXViewModel = viewModel(factory = AppContainer.Factory)
                mainViewModel = mainVm
                val themeMode by mainVm.themeMode.collectAsStateWithLifecycle()

                DestinedFXTheme(themeMode = themeMode) {
                    Surface(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.fillMaxSize()) {
                            DestinedFXApp(viewModel = mainVm)
                            com.example.ui.OwnerHostPairingLinkDialog(app.secretsManager)
                            if (hostWarmupStatus == "CONNECTING") {
                                Text(
                                    "RECONNECTING...",
                                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp),
                                    color = ElectricCyan,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            } else when (val state = initStatus) {
                is MyApplication.InitState.Failed -> {
                    DestinedFXTheme {
                        Surface(
                            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                            color = DarkBackground
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(16.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = "Initialization Error",
                                        tint = LossRed,
                                        modifier = Modifier.size(56.dp)
                                    )
                                    Text(
                                        text = "Startup Diagnostic Notice",
                                        style = MaterialTheme.typography.titleLarge,
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = state.error.localizedMessage ?: state.error.javaClass.simpleName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color(0xFF90A4AE),
                                        textAlign = TextAlign.Center
                                    )
                                    Button(
                                        onClick = { app.retryInitialization() },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = ElectricCyan
                                        )
                                    ) {
                                        Text(
                                            text = "Retry Initialization",
                                            color = DarkBackground,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    DestinedFXTheme {
                        Surface(
                            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                            color = DarkBackground
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(16.dp)
                                ) {
                                    CircularProgressIndicator(
                                        color = ElectricCyan
                                    )
                                    Text(
                                        text = "Initializing DestinedFX Engine...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color(0xFF90A4AE)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as? MyApplication)?.prewarmManagedMt5Host()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        com.example.data.host.PendingOwnerHostLink.offer(intent.data)
        intent.data?.takeIf { it.host == "ctrader-callback" }?.let { (application as MyApplication).acceptCTraderCallback(it) }
        com.example.autobot.AutoBotRuntime.routeTo(intent.getStringExtra(com.example.autobot.AutoBotRuntime.EXTRA_TARGET))
    }

    override fun onDestroy() {
        keepAliveJob?.cancel()
        keepAliveScope.coroutineContext[Job]?.cancel()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processLifecycleObserver)
        super.onDestroy()
    }

    fun showBiometricPrompt() {
        requestSensitiveAuthentication(
            onSuccess = { mainViewModel?.unlockApp() },
            onFailure = { message -> mainViewModel?.biometricStatus?.value = message }
        )
    }

    /**
     * Authenticate one sensitive operation without forcing guest/read-only analysis through a
     * whole-screen gate. The lease is granted only after the platform callback succeeds.
     */
    fun requestSensitiveAuthentication(onSuccess: () -> Unit, onFailure: (String) -> Unit = {}) {
        val executor = ContextCompat.getMainExecutor(this)
        val biometricPrompt = BiometricPrompt(this, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    onFailure(if (errorCode == BiometricPrompt.ERROR_USER_CANCELED || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON)
                        "Authentication cancelled; sensitive action denied."
                    else "Authentication error: $errString")
                }

                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    AppSecurityGuard.unlock()
                    onSuccess()
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    // This callback is non-terminal: the Android prompt remains open for another sample.
                    // Keep the caller's submission latch set until onAuthenticationError or success.
                    android.util.Log.w("MainActivity", "Biometric sample not recognized; secure prompt remains active.")
                }
            })

        try {
            val promptInfoBuilder = BiometricPrompt.PromptInfo.Builder()
                .setTitle("DestinedFX Secure Access")
                .setSubtitle("Confirm identity to unlock encrypted node")

            if (android.os.Build.VERSION.SDK_INT >= 30) {
                promptInfoBuilder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            } else {
                @Suppress("DEPRECATION")
                promptInfoBuilder.setDeviceCredentialAllowed(true)
            }

            biometricPrompt.authenticate(promptInfoBuilder.build())
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "Biometric authenticate failed: ${e.message}")
            onFailure("Biometric prompt unavailable; sensitive action denied.")
        }
    }
}
