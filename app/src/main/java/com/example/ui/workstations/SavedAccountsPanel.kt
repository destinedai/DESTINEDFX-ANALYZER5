package com.example.ui.workstations

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.trade.MT5RemoteBridgeClient
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun accountFailureMessage(error: Throwable): String =
    MT5RemoteBridgeClient.connectionFailureMessage(error as? Exception ?: Exception(error))

/**
 * Many saved MT5 accounts for this phone. Save a login once with its password;
 * after that, 1-tap switch restarts MT5 with the saved account. No password is
 * ever shown back. DEMO and LIVE accounts sit side by side; LIVE is marked red.
 */
@Composable
fun SavedAccountsPanel(
    client: MT5RemoteBridgeClient,
    profileKey: String,
    onSwitched: () -> Unit = {},
) {
    var accounts by remember(profileKey) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var error by remember(profileKey) { mutableStateOf("") }
    var note by remember(profileKey) { mutableStateOf("") }
    var busy by remember(profileKey) { mutableStateOf(false) }
    var login by remember(profileKey) { mutableStateOf("") }
    var server by remember(profileKey) { mutableStateOf("") }
    var password by remember(profileKey) { mutableStateOf("") }
    var broker by remember(profileKey) { mutableStateOf("") }
    var mode by remember(profileKey) { mutableStateOf("DEMO") }
    var nickname by remember(profileKey) { mutableStateOf("") }
    var serverResults by remember(profileKey) { mutableStateOf<List<String>>(emptyList()) }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        if (!client.hasPairing()) {
            error = "No Bridge pairing on this profile."
            return
        }
        runCatching { client.savedAccounts() }
            .onSuccess { body ->
                val array = body.optJSONArray("accounts")
                val list = mutableListOf<JSONObject>()
                if (array != null) for (i in 0 until array.length()) array.optJSONObject(i)?.let(list::add)
                accounts = list
                error = ""
            }
            .onFailure { error = accountFailureMessage(it) }
    }

    LaunchedEffect(profileKey) { refresh() }

    // Instant server hints while typing, filtered to the selected
    // DEMO/LIVE mode and MT5 platform only (an MT4-only server such as
    // FBS-Real-5 is never a LIVE hint). Unknown brokers get no hints:
    // the typed exact-server field stays the route. The Bridge search
    // button stays for the full list.
    LaunchedEffect(broker, mode) {
        val b = broker.trim()
        val loginMode = if (mode == "LIVE") com.example.data.broker.LoginMode.LIVE
            else com.example.data.broker.LoginMode.DEMO
        serverResults = com.example.ui.bot.OfflineMt5ServerCatalog.forBroker(b, loginMode)
            .take(20)
    }

    // One path for every broker: restart MT5 with this saved account, then wait
    // for the real authorization line in the MT5 log. No fake success.
    suspend fun switchAndProve(accountId: String): String {
        val result = client.switchSavedAccount(accountId)
        val status = result.optString("switch_status")
        if (!result.optBoolean("mt5_restart_requested", false)) {
            return "Account selected ($status). The host did not start MT5."
        }
        var last: JSONObject? = null
        for (attempt in 0 until 30) {
            delay(2000)
            val proof = runCatching { client.mt5LoginProof(accountId) }.getOrNull() ?: continue
            last = proof
            if (proof.optBoolean("proven", false)) {
                return "LOGGED IN: ${proof.optString("login")} @ ${proof.optString("server")} \u2014 proof from the MT5 log."
            }
        }
        return "MT5 LOGIN NOT PROVEN: " + (last?.optString("answer")?.takeIf { it.isNotBlank() }
            ?: "no authorization line in the MT5 log. Check the host log .data/logs/mt5-switch.log.")
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().testTag("saved_accounts_panel"),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("SAVED MT5 ACCOUNTS", color = ElectricCyan, fontWeight = FontWeight.Bold,
                fontSize = 11.sp)
            if (error.isNotBlank()) Text(error, color = LossRed, fontSize = 10.sp)
            if (note.isNotBlank()) Text(note, color = ProfitGreen, fontSize = 10.sp)
            if (accounts.isEmpty()) {
                Text("No saved accounts yet. Add one below.", color = TextSecondary, fontSize = 10.sp)
            }
            for (account in accounts) {
                val id = account.optString("id")
                val isLive = account.optString("account_mode") == "LIVE"
                val active = account.optBoolean("active", false)
                val revoked = account.optBoolean("revoked", false)
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            listOfNotNull(
                                account.optString("nickname").takeIf { it.isNotBlank() },
                                account.optString("login").takeIf { it.isNotBlank() },
                                account.optString("server").takeIf { it.isNotBlank() },
                            ).joinToString(" \u00b7 "),
                            color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "${account.optString("broker_brand")} \u00b7 ${account.optString("account_mode")}" +
                                (if (active) " \u00b7 ACTIVE" else "") + (if (revoked) " \u00b7 DELETED" else ""),
                            color = if (isLive) LossRed else TextSecondary, fontSize = 9.sp,
                        )
                    }
                    if (!active && !revoked) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                busy = true
                                note = runCatching { switchAndProve(id) }
                                    .getOrElse { accountFailureMessage(it) }
                                busy = false
                                refresh()
                                onSwitched()
                            }
                        }, enabled = !busy) { Text("Switch", fontSize = 9.sp) }
                    }
                    if (!revoked) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                busy = true
                                note = runCatching {
                                    client.deleteSavedAccount(id)
                                    "Account deleted."
                                }.getOrElse { accountFailureMessage(it) }
                                busy = false
                                refresh()
                            }
                        }, enabled = !busy) { Text("Delete", fontSize = 9.sp) }
                    }
                }
            }

            Text("Add account (password is asked once, then saved encrypted)",
                color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(login, { login = it }, label = { Text("MT5 login") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(broker, { broker = it }, label = { Text("Broker name (any broker)") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        busy = true
                        runCatching { client.searchMt5Servers(broker, mode) }
                            .onSuccess { body ->
                                val array = body.optJSONArray("servers")
                                val list = mutableListOf<String>()
                                if (array != null) for (i in 0 until array.length()) {
                                    array.optString(i).takeIf { it.isNotBlank() }?.let(list::add)
                                }
                                serverResults = list
                                if (list.isEmpty()) note = "No servers found for $broker. Type the exact server name from MT5."
                            }
                            .onFailure { note = accountFailureMessage(it) }
                        busy = false
                    }
                }, enabled = !busy && broker.trim().length >= 2) { Text("Search servers", fontSize = 9.sp) }
                OutlinedButton(onClick = { mode = if (mode == "DEMO") "LIVE" else "DEMO" }) {
                    Text("Mode: $mode", fontSize = 9.sp)
                }
            }
            for (candidate in serverResults.take(20)) {
                OutlinedButton(onClick = { server = candidate }, modifier = Modifier.fillMaxWidth()) {
                    Text(candidate, fontSize = 9.sp)
                }
            }
            OutlinedTextField(server, { server = it }, label = { Text("Exact server name") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(password, { password = it }, label = { Text("Password (once)") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(nickname, { nickname = it }, label = { Text("Nickname (optional)") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        busy = true
                        note = runCatching {
                            val created = client.addSavedAccount(
                                login = login.trim(), server = server.trim(), password = password,
                                brokerBrand = broker.trim().uppercase(), accountMode = mode,
                                nickname = nickname.trim(),
                            )
                            password = ""
                            val newId = created.optString("id")
                            if (newId.isBlank()) {
                                "Account saved."
                            } else {
                                // Straight login: save, then log in through the same
                                // MT5 config path and report the real result.
                                switchAndProve(newId)
                            }
                        }.getOrElse { accountFailureMessage(it) }
                        busy = false
                        refresh()
                    }
                }, enabled = !busy) { Text("Save account", fontSize = 9.sp) }
                OutlinedButton(onClick = { scope.launch { busy = true; refresh(); busy = false } },
                    enabled = !busy) { Text("Refresh", fontSize = 9.sp) }
                if (busy) CircularProgressIndicator(Modifier.width(16.dp), strokeWidth = 2.dp)
            }
        }
    }
}
