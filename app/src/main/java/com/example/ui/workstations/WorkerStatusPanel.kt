package com.example.ui.workstations

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.LossRed
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * runCatching/getOrElse hand back a Throwable, but the shared Bridge message
 * mapper takes an Exception. Wrap once here so every call site stays identical.
 */
private fun bridgeFailureMessage(error: Throwable): String =
    MT5RemoteBridgeClient.connectionFailureMessage(error as? Exception ?: Exception(error))

/**
 * Live worker, attestation, heartbeat and notification-delivery state.
 * Every value comes from the Bridge. Nothing is estimated.
 */
@Composable
fun WorkerStatusPanel(
    client: MT5RemoteBridgeClient,
    profileKey: String,
    refreshMillis: Long = 15_000L,
) {
    var status by remember(profileKey) { mutableStateOf<JSONObject?>(null) }
    var history by remember(profileKey) { mutableStateOf<JSONArray?>(null) }
    var channels by remember(profileKey) { mutableStateOf("") }
    var error by remember(profileKey) { mutableStateOf("") }
    var busy by remember(profileKey) { mutableStateOf(false) }
    var testResult by remember(profileKey) { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        if (!client.hasPairing()) {
            error = "No Bridge pairing on this profile."
            return
        }
        runCatching { client.workerStatus() }
            .onSuccess { status = it; error = "" }
            .onFailure { error = bridgeFailureMessage(it) }
        runCatching { client.notificationHistory(20) }
            .onSuccess {
                history = it.optJSONArray("events")
                val config = it.optJSONObject("configuration")
                channels = config?.optJSONArray("channels")?.let { list ->
                    (0 until list.length()).map { index -> list.optString(index) }.joinToString(", ")
                }.orEmpty()
            }
    }

    LaunchedEffect(profileKey) {
        while (true) {
            refresh()
            delay(refreshMillis)
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("WORKER AND DELIVERY", color = TextPrimary, fontSize = 11.sp)
        if (error.isNotBlank()) {
            Text(error, color = LossRed, fontSize = 10.sp)
        }
        val worker = status?.optJSONObject("worker")
        val managed = worker?.optJSONObject("managed_account")
        val job = status?.optJSONObject("job")
        Text("Worker: " + (worker?.optString("status").orEmpty().ifBlank { "—" }), color = TextSecondary, fontSize = 10.sp)
        Text("Job: " + listOfNotNull(
            job?.optString("kind")?.takeIf { it.isNotBlank() },
            job?.optString("status")?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").ifBlank { "—" }, color = TextSecondary, fontSize = 10.sp)
        Text("Account: " + listOfNotNull(
            managed?.optString("login")?.takeIf { it.isNotBlank() },
            managed?.optString("server")?.takeIf { it.isNotBlank() },
            managed?.optString("account_mode")?.takeIf { it.isNotBlank() },
            managed?.optString("access_type")?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").ifBlank { "—" }, TextPrimary)
        val jobError = job?.optString("error_code").orEmpty()
        if (jobError.isNotBlank()) {
            Text("$jobError: ${job?.optString("error_message").orEmpty()}", color = LossRed, fontSize = 10.sp)
        }
        Text("Notification channels: ${channels.ifBlank { "NONE CONFIGURED" }}",
            color = if (channels.isBlank()) WarningAmber else TextSecondary, fontSize = 10.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        busy = true
                        testResult = runCatching {
                            val result = client.sendTestNotification()
                            "Test queued: " + (result.optJSONArray("channels")?.let { list ->
                                (0 until list.length()).map { list.optString(it) }.joinToString(", ")
                            } ?: "no channel")
                        }.getOrElse { bridgeFailureMessage(it) }
                        busy = false
                        refresh()
                    }
                },
                enabled = !busy,
            ) { Text("Send test notification", fontSize = 9.sp) }
            OutlinedButton(onClick = { scope.launch { busy = true; refresh(); busy = false } }, enabled = !busy) {
                Text("Refresh", fontSize = 9.sp)
            }
        }
        if (testResult.isNotBlank()) Text(testResult, color = TextSecondary, fontSize = 9.sp)
        val events = history
        if (events != null) {
            Text("Delivery history (${events.length()})", color = TextPrimary, fontSize = 10.sp)
            for (index in 0 until minOf(events.length(), 5)) {
                val event = events.optJSONObject(index) ?: continue
                val state = event.optString("status").ifBlank { event.optString("event") }
                Text(
                    "• " + listOfNotNull(
                        event.optString("created_at").takeIf { it.isNotBlank() },
                        state.takeIf { it.isNotBlank() },
                        event.optString("detail").takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    color = TextSecondary,
                    fontSize = 9.sp,
                )
            }
        }
    }
}

private val Unused: Color = Color.Transparent
