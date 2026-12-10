package com.example.ui.workstations

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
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

    Card(
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().testTag("worker_status_panel"),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("WORKER · ATTESTATION · NOTIFICATIONS", color = ElectricCyan,
                    fontWeight = FontWeight.Bold, fontSize = 11.sp, modifier = Modifier.weight(1f))
                if (busy) CircularProgressIndicator(modifier = Modifier.padding(2.dp), strokeWidth = 2.dp)
            }
            if (error.isNotBlank()) {
                Text(error, color = LossRed, fontSize = 10.sp)
            }
            val job = status?.optJSONObject("job")
            val attestation = status?.optJSONObject("attestation")
            val managed = status?.optJSONObject("managed_account")
            val ready = status?.optBoolean("ready", false) == true
            StatusLine("Ready", if (ready) "YES" else "NO", if (ready) ProfitGreen else WarningAmber)
            StatusLine("Job", job?.optString("status").orEmpty().ifBlank { "NOT CONFIGURED" },
                if (job?.optString("status") == "READY") ProfitGreen else TextPrimary)
            StatusLine("Worker", job?.optString("worker_id").orEmpty().ifBlank { "—" }, TextPrimary)
            StatusLine("Attestation",
                if (attestation == null) "NONE"
                else if (attestation.optBoolean("finalized", false)) "FINALIZED" else "NOT FINALIZED",
                if (attestation?.optBoolean("finalized", false) == true) ProfitGreen else WarningAmber)
            val lease = job?.optDouble("lease_until", 0.0) ?: 0.0
            StatusLine("Lease", if (lease > 0.0) "ACTIVE" else "NONE", TextSecondary)
            val age = status?.optLong("heartbeat_age_seconds", -1L) ?: -1L
            StatusLine("Heartbeat", if (age < 0) "NO HEARTBEAT" else "${age}s ago",
                if (age in 0..15) ProfitGreen else LossRed)
            StatusLine("Terminal", if (status?.optBoolean("terminal_connected", false) == true) "CONNECTED" else "DISCONNECTED",
                if (status?.optBoolean("terminal_connected", false) == true) ProfitGreen else LossRed)
            StatusLine("Account", listOfNotNull(
                managed?.optString("broker_brand")?.takeIf { it.isNotBlank() },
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
            if (events == null || events.length() == 0) {
                Text("No notification events recorded yet.", color = TextSecondary, fontSize = 10.sp)
            } else {
                Text("Recent deliveries", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                for (index in 0 until minOf(events.length(), 6)) {
                    val event = events.optJSONObject(index) ?: continue
                    val delivery = event.optJSONArray("deliveries")?.optJSONObject(0)
                    val state = delivery?.optString("status").orEmpty().ifBlank { "QUEUED" }
                    Text(
                        "${event.optString("event")} · $state" +
                            (delivery?.optString("provider_status")?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
                        color = if (state == "DELIVERED") ProfitGreen else WarningAmber,
                        fontSize = 9.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String, color: Color) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, color = TextSecondary, fontSize = 10.sp, modifier = Modifier.weight(1f))
        Text(value, color = color, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
    }
}
