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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.LaunchedEffect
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
import com.example.data.broker.TradingPlatform
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.MT5Blue
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.delay

/**
 * The four brokers in the Bot, in spec order for both the Demo list and
 * the Live list. Simple login only: pick a broker under Demo or Live,
 * then sign in. No broker search, saved-account slots, add-account
 * surface, support notes or platform toggle.
 */
val Mt5BotBrokerIds = listOf("DERIV", "FBS", "EXNESS", "HFM")

fun mt5BotBrokerName(brand: String): String = when (brand.uppercase()) {
    "DERIV" -> "Deriv"
    "FBS" -> "FBS"
    "EXNESS" -> "Exness"
    "HFM" -> "HFM"
    else -> brand
}

/**
 * Exact platform error: the DestinedFX terminal is MT5, so an MT4 account
 * cannot sign in to it. Shown before any password is collected or sent.
 */
fun mt5PlatformBlockMessage(brand: String, server: String, mode: String = ""): String {
    val name = mt5BotBrokerName(brand)
    val exact = server.trim().takeIf { mt5ExactServerValid(it) }
    val effectiveMode = mode.trim().uppercase().takeIf { it == "DEMO" || it == "LIVE" }
        ?: Mt5ServerCatalog.sourceFor(brand, server)?.mode?.name
        ?: if (server.contains("demo", ignoreCase = true) ||
            server.contains("trial", ignoreCase = true)) "DEMO" else "LIVE"
    val mt5Direction = when {
        brand.uppercase() == "FBS" && effectiveMode == "DEMO" ->
            "Open or select an FBS Demo MT5 account (server FBS-Demo) in your " +
                "FBS Trader Area, then sign in here with that MT5 demo account."
        brand.uppercase() == "FBS" ->
            "Open or select an FBS Live MT5 account (server FBS-Real) in your " +
                "FBS Trader Area, then sign in here with that MT5 account."
        effectiveMode == "DEMO" ->
            "Use an MT5 demo account and its exact server from your $name account."
        else ->
            "Use an MT5 live account and its exact server from your $name account."
    }
    return "MT4 account${exact?.let { " ($it)" }.orEmpty()}: DestinedFX terminal is MT5, " +
        "so an MT4 account cannot sign in here. $mt5Direction " +
        "Or sign in to this MT4 account in MetaTrader 4. Your password was not sent."
}

/**
 * Exact Demo/Live mismatch error for a catalogued server picked under the
 * wrong mode. Shown before any password is collected or sent.
 */
fun mt5ModeMismatchMessage(brand: String, server: String, mode: String): String {
    val name = mt5BotBrokerName(brand)
    val serverMode = Mt5ServerCatalog.modeForServer(brand, server)
    val serverKind = if (serverMode == LoginMode.LIVE) "Live" else "Demo"
    val selectedKind = if (mode.uppercase() == "LIVE") "Live" else "Demo"
    return "${server.trim()} is $name $serverKind server, but $selectedKind is selected. " +
        "Select $serverKind above, or choose the exact $selectedKind server from your " +
        "$name account. Your password was not sent."
}

// No broker is submit-blocked: every broker (FBS included, demo and
// live) gets the same secure sign-in form — exact server dropdown or typed
// exact server, masked password entered only in this app — and the connect
// attempt either verifies on the terminal or surfaces its exact masked
// error. Live trading itself stays gated by the typed confirmation +
// terminal lease at START time.

/**
 * Exact-server validation, mirroring the sign-in client: letters, digits,
 * dot, underscore and hyphen only, no spaces and no :port suffix. The typed
 * value is trimmed before submit.
 */
fun mt5ExactServerValid(server: String): Boolean =
    Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(server.trim())

/** True when [server] is not in the catalog list, i.e. a typed/saved exact server. */
fun mt5ServerIsCustom(brand: String, mode: String, server: String): Boolean {
    val loginMode = if (mode.uppercase() == "LIVE") LoginMode.LIVE else LoginMode.DEMO
    return server.isNotBlank() &&
        TradingPlatform.values().all { platform ->
            Mt5ServerCatalog.labelsForMode(brand, loginMode, platform)
                .none { it.equals(server.trim(), true) }
        }
}

/**
 * True when a sign-in message is a failure (rendered red). Stage and
 * retry progress stay amber; transport failures ("connection closed
 * before sign-in completed") are failures, not warnings.
 */
fun mt5LoginMessageIsError(message: String): Boolean {
    val text = message.trim()
    if (text.startsWith("Signing in to", ignoreCase = true) ||
        text.startsWith("Sign-in service did not answer", ignoreCase = true) ||
        text.startsWith("Signed in", ignoreCase = true)
    ) return false
    return listOf(
        "wrong", "failed", "not matched", "does not match",
        "not found on the terminal", "server not found", "could not connect",
        "different account", "connection closed", "not signed in",
        "unreachable", "did not complete", "has not completed",
        "password was not sent",
        "cannot sign in", "is not the exact server",
    ).any { text.contains(it, ignoreCase = true) }
}

fun mt5BotBrokerColor(brand: String): Color = when (brand.uppercase()) {
    "DERIV" -> Color(0xFF27AE60)
    "FBS" -> Color(0xFF2F80ED)
    "EXNESS" -> Color(0xFFF2C94C)
    "HFM" -> Color(0xFFEB5757)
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

/**
 * The MT5 account currently active on the shared terminal when it is not
 * the account being signed in to. Shown on the picker and login screens
 * with a real SIGN OUT ACTIVE ACCOUNT action, so a stale session (any
 * broker, Demo or Live) can never trap sign-in behind a dashboard the
 * user cannot reach while disconnected.
 */
data class ActiveMt5AccountUi(
    val brokerLabel: String,
    val modeLabel: String,
    val server: String,
    val maskedLogin: String,
    val botState: String = "",
    val positionCount: Int? = null,
    val orderCount: Int? = null,
) {
    val identityLine: String
        get() = listOf(brokerLabel, modeLabel, server, "login $maskedLogin")
            .filter { it.isNotBlank() }.joinToString(" · ")
}

@Composable
fun ActiveMt5AccountPanel(
    active: ActiveMt5AccountUi,
    busy: Boolean,
    onSignOutActive: () -> Unit,
) {
    var confirmSignOut by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(9.dp))
            .border(1.dp, WarningAmber, RoundedCornerShape(9.dp))
            .padding(12.dp).testTag("mt5_active_account_panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "ACTIVE MT5 ACCOUNT",
            color = WarningAmber, fontSize = 11.sp, fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace, letterSpacing = 1.sp,
        )
        Text(
            active.identityLine,
            color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.testTag("mt5_active_account_identity"),
        )
        val detail = buildList {
            if (active.botState.isNotBlank()) add("Bot ${active.botState.uppercase()}")
            active.positionCount?.let { add("$it open position(s)") }
            active.orderCount?.let { add("$it pending order(s)") }
        }.joinToString(" · ")
        if (detail.isNotBlank()) {
            Text(detail, color = TextSecondary, fontSize = 11.sp)
        }
        Text(
            "Signing in to a different account signs this account out first. " +
                "Open positions stay at the broker with their SL/TP.",
            color = TextSecondary, fontSize = 11.sp, lineHeight = 15.sp,
        )
        Button(
            onClick = { confirmSignOut = true },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().height(46.dp)
                .testTag("mt5_sign_out_active_account"),
            colors = ButtonDefaults.buttonColors(
                containerColor = WarningAmber, contentColor = DarkBackground,
            ),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(
                if (busy) "SIGNING OUT..." else "SIGN OUT ACTIVE ACCOUNT",
                fontWeight = FontWeight.Black, fontSize = 13.sp,
            )
        }
    }
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out active account?", fontWeight = FontWeight.Black) },
            text = {
                Text(
                    "Sign out ${active.identityLine}? The bot stops and the terminal " +
                        "shuts down. Open positions stay at the broker with their SL/TP. " +
                        "You can then sign in to any Demo or Live account."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmSignOut = false
                        onSignOutActive()
                    },
                    modifier = Modifier.testTag("mt5_sign_out_active_confirm"),
                ) { Text("SIGN OUT", fontWeight = FontWeight.Black) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text("CANCEL") }
            },
        )
    }
}

/**
 * Simple account picker: a Demo list and a Live list, each Deriv / FBS /
 * Exness / HFM. Tapping a row opens that broker's sign-in in that mode.
 */
@Composable
fun Mt5AccountPickerScreen(
    onSelectBroker: (brand: String, mode: String) -> Unit,
    activeAccount: ActiveMt5AccountUi? = null,
    activeAccountBusy: Boolean = false,
    onSignOutActive: () -> Unit = {},
) {
    Column(
        Modifier.fillMaxSize().background(DarkBackground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp).testTag("mt5_account_picker"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("ACCOUNTS", color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Black)
        activeAccount?.let {
            ActiveMt5AccountPanel(it, activeAccountBusy, onSignOutActive)
        }
        listOf("DEMO" to "Demo", "LIVE" to "Live").forEach { (mode, label) ->
            Text(
                label.uppercase(),
                color = if (mode == "LIVE") LossRed else ElectricCyan,
                fontSize = 11.sp, fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace, letterSpacing = 1.sp,
                modifier = Modifier.testTag("mt5_${mode.lowercase()}_list"),
            )
            Mt5BotBrokerIds.forEach { id ->
                Row(
                    Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(9.dp))
                        .border(1.dp, CardBorder, RoundedCornerShape(9.dp))
                        .clickable { onSelectBroker(id, mode) }
                        .padding(12.dp).testTag("mt5_broker_${mode}_$id"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BrokerBadge(id)
                    Text(
                        mt5BotBrokerName(id),
                        color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        label,
                        color = if (mode == "LIVE") LossRed else TextSecondary,
                        fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    )
                    Text("›", color = ElectricCyan, fontSize = 26.sp, fontWeight = FontWeight.Black)
                }
            }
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
    activeAccount: ActiveMt5AccountUi? = null,
    onSignOutActive: () -> Unit = {},
) {
    val name = mt5BotBrokerName(brand)
    val loginMode = if (mode == "LIVE") LoginMode.LIVE else LoginMode.DEMO
    // Catalogue rows for this broker/mode only, MT4-only rows included so
    // an MT4 owner finds their exact server (e.g. FBS-Real-5) and gets
    // the exact platform error instead of a doomed sign-in; selecting one
    // clears and disables the password. No platform toggle is shown.
    val servers = remember(brand, mode) {
        (Mt5ServerCatalog.labelsForMode(brand, loginMode, TradingPlatform.MT5) +
            Mt5ServerCatalog.labelsForMode(brand, loginMode, TradingPlatform.MT4))
            .distinct()
    }
    // The caller seeds initialLogin for the mode the screen opened in.
    // Toggling DEMO<->LIVE must never carry that login (or a typed
    // password) into the other mode: the other mode starts blank and
    // toggling back restores the seeded login for the opening mode.
    // (The workstation also keys this screen by broker+mode and seeds
    // the target slot's own saved login/server; password always blank.)
    val openingBrand = remember { brand }
    val openingMode = remember { mode }
    var login by remember(brand, mode) {
        mutableStateOf(if (brand == openingBrand && mode == openingMode) initialLogin else "")
    }
    var password by remember(brand, mode) { mutableStateOf("") }
    var passwordVisible by remember(brand, mode) { mutableStateOf(false) }
    var server by remember(brand, mode, initialServer) {
        mutableStateOf(
            initialServer.ifBlank {
                Mt5ServerCatalog.defaultLabel(brand, loginMode)
            }
        )
    }
    var serverMenu by remember { mutableStateOf(false) }
    // Search inside long server lists (Exness Live): filters the
    // catalogue rows only; typed exact server stays available below.
    var serverQuery by remember(brand, mode) { mutableStateOf("") }
    val visibleServers = remember(brand, mode, serverQuery) {
        val needle = serverQuery.trim().lowercase().filter { it.isLetterOrDigit() }
        if (needle.isEmpty()) servers
        else servers.filter { it.lowercase().filter { c -> c.isLetterOrDigit() }.contains(needle) }
    }
    // A saved exact server that is not in the catalog opens in typed mode so
    // the saved slot is preserved and editable, never silently replaced.
    var customServer by remember(brand, mode, initialServer) {
        mutableStateOf(mt5ServerIsCustom(brand, mode, initialServer) || servers.isEmpty())
    }
    val platformBlocked = Mt5ServerCatalog.isMt4OnlyServer(brand, server)
    val catalogMode = Mt5ServerCatalog.modeForServer(brand, server)
    val modeMismatch = catalogMode != null && catalogMode != loginMode
    val blocked = platformBlocked || modeMismatch
    val canSubmit = !blocked && login.trim().matches(Regex("[0-9]{1,20}")) &&
        password.isNotBlank() && mt5ExactServerValid(server) && !busy
    // Stage text: after ~3 s of busy, say the connection is waking so a
    // slow terminal does not look frozen (no internal wording).
    var slowSignIn by remember { mutableStateOf(false) }
    LaunchedEffect(busy) {
        slowSignIn = false
        if (busy) {
            delay(3_000L)
            slowSignIn = true
        }
    }
    // A shown password never stays readable across submit/busy or an
    // error message (screenshot evidence: failure left it readable).
    // The user may explicitly tap Show again afterwards to check it.
    LaunchedEffect(busy, message) {
        if (busy || message != null) passwordVisible = false
    }

    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(rememberScrollState())
            .padding(16.dp).testTag("mt5_broker_login"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = onBack,
                enabled = !busy,
                modifier = Modifier.testTag("mt5_login_back"),
            ) {
                Text("‹ BROKERS", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Black)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BrokerBadge(brand, 48)
            Column {
                Text(name, color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Black)
                Text(
                    if (mode == "LIVE") "Live account" else "Demo account",
                    color = if (mode == "LIVE") LossRed else TextSecondary, fontSize = 12.sp,
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("DEMO" to "Demo", "LIVE" to "Live").forEach { (value, label) ->
                val active = mode == value
                Button(
                    onClick = { if (!busy && value != mode) onModeChange(value) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(48.dp).testTag("mt5_mode_${value.lowercase()}"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) (if (value == "LIVE") LossRed else MT5Blue) else DarkSurfaceVariant,
                        contentColor = if (active) Color.White else TextPrimary,
                    ),
                    shape = RoundedCornerShape(8.dp),
                ) { Text(label, fontWeight = FontWeight.Black) }
            }
        }
        activeAccount?.let {
            ActiveMt5AccountPanel(it, busy, onSignOutActive)
        }
        if (platformBlocked) {
            Text(
                mt5PlatformBlockMessage(brand, server, mode),
                color = LossRed, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.testTag("mt5_platform_block"),
            )
        } else if (modeMismatch) {
            Text(
                mt5ModeMismatchMessage(brand, server, mode),
                color = LossRed, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.testTag("mt5_mode_mismatch"),
            )
        }
        OutlinedTextField(
            value = login,
            onValueChange = { login = it.filter(Char::isDigit).take(20) },
            label = { Text("Login ID") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            enabled = !busy,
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
            enabled = !busy && !blocked,
            trailingIcon = {
                IconButton(
                    onClick = { passwordVisible = !passwordVisible },
                    enabled = !busy && !blocked,
                    modifier = Modifier.testTag("mt5_password_visibility"),
                ) {
                    Icon(
                        if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (passwordVisible) "Hide password" else "Show password",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("mt5_password_field"),
        )
        Text("Server", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        if (customServer) {
            OutlinedTextField(
                value = server,
                onValueChange = {
                        server = it.take(128)
                        if (Mt5ServerCatalog.isMt4OnlyServer(brand, server) ||
                            Mt5ServerCatalog.modeForServer(brand, server)
                                ?.let { it != loginMode } == true
                        ) password = ""
                    },
                label = { Text("Exact server") },
                placeholder = { Text("Type the exact server from your broker account") },
                singleLine = true,
                isError = server.isNotBlank() && !mt5ExactServerValid(server),
                supportingText = {
                    Text(
                        if (server.isNotBlank() && !mt5ExactServerValid(server))
                            "Letters, numbers, dot, underscore and hyphen only — no spaces."
                        else "Copy it exactly as your broker shows it, e.g. Exness-MT5Trial10.",
                    )
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrect = false,
                ),
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("mt5_server_custom_field"),
            )
            TextButton(
                enabled = !busy,
                onClick = {
                    customServer = false
                    if (server !in servers) {
                        server = Mt5ServerCatalog.defaultLabel(brand, loginMode)
                    }
                },
                modifier = Modifier.testTag("mt5_server_choose_from_list"),
            ) {
                Text("Choose from list", color = ElectricCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            if (servers.size > 8) {
                OutlinedTextField(
                    value = serverQuery,
                    onValueChange = { serverQuery = it.take(64) },
                    label = { Text("Search ${servers.size} servers") },
                    placeholder = { Text("e.g. Trial10, Real15") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                    ),
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("mt5_server_search"),
                )
            }
            Box(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().background(DarkSurface, RoundedCornerShape(8.dp))
                        .border(1.dp, CardBorder, RoundedCornerShape(8.dp))
                        .clickable(enabled = !busy) { serverMenu = true }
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
                    // Custom-server entry first: with long catalogues (FBS Live,
                    // Exness) it must not sit below the fold at the menu bottom.
                    DropdownMenuItem(
                        text = { Text("Type exact server…", fontWeight = FontWeight.Bold) },
                        onClick = {
                            customServer = true
                            serverMenu = false
                        },
                        modifier = Modifier.testTag("mt5_server_custom_option"),
                    )
                    if (visibleServers.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text("No server matches this search") },
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.testTag("mt5_server_search_empty"),
                        )
                    }
                    visibleServers.forEach { option ->
                        DropdownMenuItem(
                            text = {
                                Text(option, fontFamily = FontFamily.Monospace)
                            },
                            onClick = {
                                server = option
                                if (Mt5ServerCatalog.isMt4OnlyServer(brand, option)) password = ""
                                serverMenu = false
                            },
                            modifier = Modifier.testTag("mt5_server_$option"),
                        )
                    }
                }
            }
            Text(
                "Server not listed? Open the list and choose “Type exact server…”.",
                color = TextMuted, fontSize = 10.sp,
            )
        }
        message?.let {
            Text(
                it,
                color = if (mt5LoginMessageIsError(it)) LossRed else WarningAmber,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.testTag("mt5_login_message"),
            )
        }
        Button(
            // No save-password checkbox: the password is never saved from
            // this screen. Session restore uses the paired session, not a
            // stored password.
            onClick = {
                passwordVisible = false
                onSignIn(login.trim(), password, server.trim(), false)
            },
            enabled = canSubmit,
            modifier = Modifier.fillMaxWidth().height(54.dp).testTag("mt5_sign_in"),
            colors = ButtonDefaults.buttonColors(containerColor = ElectricCyan, contentColor = DarkBackground),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), color = DarkBackground, strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text(
                    if (slowSignIn) "WAKING CONNECTION..." else "SIGNING IN...",
                    fontWeight = FontWeight.Black,
                    modifier = Modifier.testTag("mt5_sign_in_stage"),
                )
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
