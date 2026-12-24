package com.example.ui.bot

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.broker.LoginMode
import com.example.data.broker.Mt5ServerCatalog
import com.example.data.mt5.MT5AccountSlot
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.MT5Blue
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber

/** The four MT5 brokers in the Bot. Demo and Live are separate account slots. */
val Mt5BotBrokerIds = listOf("FBS", "EXNESS", "HFM", "DERIV")

fun mt5BotBrokerName(brand: String): String = when (brand.uppercase()) {
    "FBS" -> "FBS"
    "EXNESS" -> "Exness"
    "HFM" -> "HFM"
    "DERIV" -> "Deriv"
    else -> brand
}

fun mt5BotBrokerColor(brand: String): Color = when (brand.uppercase()) {
    "FBS" -> Color(0xFF2F80ED)
    "EXNESS" -> Color(0xFFF2C94C)
    "HFM" -> Color(0xFFEB5757)
    "DERIV" -> Color(0xFF27AE60)
    else -> MT5Blue
}

@Composable
private fun BrokerBadge(brand: String, size: Int = 38) {
    Box(
        Modifier.size(size.dp).background(mt5BotBrokerColor(brand), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            when (brand.uppercase()) {
                "EXNESS" -> "EX"
                "DERIV" -> "D"
                else -> brand.take(1).uppercase()
            },
            color = Color.White,
            fontSize = (size / 2.6).sp,
            fontWeight = FontWeight.Black,
        )
    }
}

@Composable
fun Mt5AccountPickerScreen(
    selectedMode: String,
    query: String,
    savedAccounts: List<MT5AccountSlot>,
    onModeChange: (String) -> Unit,
    onQueryChange: (String) -> Unit,
    onSelectBroker: (String) -> Unit,
    onSelectSaved: (MT5AccountSlot) -> Unit,
    onAddAccount: () -> Unit,
) {
    val brokers = remember(query) {
        val q = query.trim()
        Mt5BotBrokerIds.map { id -> id to mt5BotBrokerName(id) }
            .filter { (id, name) -> q.isBlank() || name.contains(q, true) || id.contains(q, true) }
    }
    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(16.dp).testTag("mt5_account_picker"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("MT5 ACCOUNTS", color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Black)
        Text("Open a demo or live account, then sign in with the broker-issued login.",
            color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("DEMO" to "Open a demo account", "LIVE" to "Open a live account").forEach { (mode, label) ->
                val active = selectedMode == mode
                Button(
                    onClick = { onModeChange(mode) },
                    modifier = Modifier.weight(1f).height(52.dp)
                        .testTag("open_${mode.lowercase()}_account"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) (if (mode == "LIVE") LossRed else MT5Blue) else DarkSurfaceVariant,
                        contentColor = if (active) Color.White else TextPrimary,
                    ),
                    shape = RoundedCornerShape(9.dp),
                ) {
                    Text(label, fontSize = 10.sp, fontWeight = FontWeight.Black)
                }
            }
        }
        Text(
            if (selectedMode == "LIVE") "Live mode selected. Use the real account issued by your broker."
            else "Demo mode selected. Use the demo account issued by your broker.",
            color = if (selectedMode == "LIVE") WarningAmber else TextSecondary,
            fontSize = 10.sp,
        )
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth().testTag("mt5_broker_search"),
            singleLine = true,
            label = { Text("Search for your broker") },
            placeholder = { Text("FBS, Exness, HFM, Deriv") },
        )
        Text("BROKERS", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
        if (brokers.isEmpty()) {
            Text("No broker matches this search.", color = TextSecondary, fontSize = 12.sp)
        }
        brokers.forEach { (id, name) ->
            Row(
                Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(9.dp))
                    .border(1.dp, CardBorder, RoundedCornerShape(9.dp))
                    .clickable { onSelectBroker(id) }
                    .padding(12.dp).testTag("mt5_broker_$id"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BrokerBadge(id)
                Column(Modifier.weight(1f)) {
                    Text(name, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text("$name MT5 · ${if (selectedMode == "LIVE") "Live" else "Demo"}",
                        color = TextSecondary, fontSize = 11.sp)
                }
                Text("›", color = ElectricCyan, fontSize = 26.sp, fontWeight = FontWeight.Black)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("SAVED ACCOUNTS", color = ElectricCyan, fontSize = 10.sp, fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace, letterSpacing = 1.sp, modifier = Modifier.weight(1f))
            Text("8 SLOTS", color = TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        }
        savedAccounts.forEach { slot ->
            val saved = slot.login.isNotBlank()
            Row(
                Modifier.fillMaxWidth().background(
                    if (saved) DarkSurface else DarkSurface.copy(alpha = 0.55f),
                    RoundedCornerShape(8.dp),
                ).border(1.dp, if (saved) CardBorder else DarkSurfaceVariant, RoundedCornerShape(8.dp))
                    .clickable { onSelectSaved(slot) }
                    .padding(10.dp).testTag("mt5_saved_${slot.accountId}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BrokerBadge(slot.broker, 32)
                Column(Modifier.weight(1f)) {
                    Text("${mt5BotBrokerName(slot.broker)} ${slot.accountMode}",
                        color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (saved) "Login ${slot.login} · ${slot.server.ifBlank { "server not saved" }}"
                        else "Not signed in",
                        color = if (saved) TextSecondary else TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Text(
                    if (saved) "SAVED" else "ADD",
                    color = if (saved) ProfitGreen else ElectricCyan,
                    fontSize = 9.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace,
                )
            }
        }
        Button(
            onClick = onAddAccount,
            modifier = Modifier.fillMaxWidth().height(46.dp).testTag("mt5_add_account"),
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground),
        ) {
            Text("ADD ANOTHER ACCOUNT", fontWeight = FontWeight.Black, fontSize = 12.sp)
        }
    }
}

@Composable
fun Mt5BrokerLoginScreen(
    brand: String,
    mode: String,
    initialLogin: String,
    initialServer: String,
    busy: Boolean,
    message: String?,
    onModeChange: (String) -> Unit,
    onBack: () -> Unit,
    onSignIn: (login: String, password: String, server: String, savePassword: Boolean) -> Unit,
) {
    val name = mt5BotBrokerName(brand)
    val loginMode = if (mode == "LIVE") LoginMode.LIVE else LoginMode.DEMO
    val servers = remember(brand, mode) {
        Mt5ServerCatalog.labelsForMode(brand, loginMode).ifEmpty {
            if (loginMode == LoginMode.LIVE) listOf("$name-Live") else listOf("$name-Demo")
        }
    }
    var login by remember(brand, mode) { mutableStateOf(initialLogin) }
    var password by remember(brand, mode) { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var server by remember(brand, mode, initialServer, servers) {
        mutableStateOf(initialServer.ifBlank { servers.firstOrNull().orEmpty() })
    }
    var serverMenu by remember { mutableStateOf(false) }
    var savePassword by remember { mutableStateOf(false) }
    val canSubmit = login.trim().matches(Regex("[0-9]{1,20}")) &&
        password.isNotBlank() && server.isNotBlank() && !busy

    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(16.dp).testTag("mt5_broker_login"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, modifier = Modifier.testTag("mt5_login_back")) {
                Text("‹ BROKERS", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black)
            }
            Spacer(Modifier.weight(1f))
            Text("MT5", color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BrokerBadge(brand, 48)
            Column {
                Text(name, color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Black)
                Text("MT5 account sign-in", color = TextSecondary, fontSize = 12.sp)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("DEMO" to "Demo", "LIVE" to "Live").forEach { (value, label) ->
                val active = mode == value
                Button(
                    onClick = { onModeChange(value) },
                    modifier = Modifier.weight(1f).height(48.dp).testTag("mt5_mode_${value.lowercase()}"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) (if (value == "LIVE") LossRed else MT5Blue) else DarkSurfaceVariant,
                        contentColor = if (active) Color.White else TextPrimary,
                    ),
                    shape = RoundedCornerShape(8.dp),
                ) { Text(label, fontWeight = FontWeight.Black) }
            }
        }
        OutlinedTextField(
            value = login,
            onValueChange = { login = it.filter(Char::isDigit).take(20) },
            label = { Text("Login ID") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("mt5_login_field"),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                capitalization = KeyboardCapitalization.None,
                autoCorrect = false,
            ),
            trailingIcon = {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Icon(
                        if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (passwordVisible) "Hide password" else "Show password",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("mt5_password_field"),
        )
        Text("Server", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Box(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(8.dp))
                    .border(1.dp, CardBorder, RoundedCornerShape(8.dp))
                    .clickable { serverMenu = true }
                    .padding(horizontal = 14.dp, vertical = 16.dp)
                    .testTag("mt5_server_dropdown"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    server.ifBlank { "Select server" },
                    color = TextPrimary, fontSize = 14.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                )
                Text("▼", color = ElectricCyan, fontSize = 11.sp)
            }
            DropdownMenu(expanded = serverMenu, onDismissRequest = { serverMenu = false }) {
                servers.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option, fontFamily = FontFamily.Monospace) },
                        onClick = {
                            server = option
                            serverMenu = false
                        },
                        modifier = Modifier.testTag("mt5_server_$option"),
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Checkbox(
                checked = savePassword,
                onCheckedChange = { savePassword = it },
                modifier = Modifier.testTag("mt5_save_password"),
            )
            Text("Save password on this phone", color = TextSecondary, fontSize = 11.sp)
        }
        message?.let {
            Text(
                it,
                color = if (it.contains("Wrong", true) || it.contains("failed", true)) LossRed else WarningAmber,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.testTag("mt5_login_message"),
            )
        }
        Button(
            onClick = { onSignIn(login.trim(), password, server, savePassword) },
            enabled = canSubmit,
            modifier = Modifier.fillMaxWidth().height(54.dp).testTag("mt5_sign_in"),
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), color = DarkBackground, strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text("SIGNING IN...", fontWeight = FontWeight.Black)
            } else {
                Text("SIGN IN", fontWeight = FontWeight.Black, fontSize = 15.sp)
            }
        }
        Text(
            "DestinedFX " + com.example.BuildConfig.VERSION_NAME,
            color = TextMuted, fontSize = 10.sp, lineHeight = 14.sp,
            modifier = Modifier.testTag("mt5_version_footer"),
        )
    }
}
