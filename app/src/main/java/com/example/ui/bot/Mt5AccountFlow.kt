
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The four MT5 brokers in the Bot. Demo and Live are separate account slots. */
val Mt5BotBrokerIds = listOf("FBS", "EXNESS", "HFM", "DERIV")

fun mt5BotBrokerName(brand: String): String = when (brand.uppercase()) {
    "FBS" -> "FBS"
    "EXNESS" -> "Exness"
    "HFM" -> "HFM"
    "DERIV" -> "Deriv"
    else -> brand
}

/**
 * Per-broker/mode wording shown in the picker and on the login screen.
 * No tested/not-tested labels: the note only tells the owner to use the
 * exact server from their account (and, live, that real money + typed
 * CONFIRM REAL TRADE at START apply). Sign-in itself either verifies on
 * the terminal or surfaces its exact masked error, never a fake success.
 */
fun mt5BrokerSupportNote(brand: String, mode: String): String =
    if (mode.uppercase() == "LIVE") {
        "Live account — real money. Use the exact server from your " +
            "${mt5BotBrokerName(brand)} account; START requires typing CONFIRM REAL TRADE."
    } else {
        "Use the exact server from your ${mt5BotBrokerName(brand)} Demo account."
    }

/** True when the note is a warning (live real money). */
fun mt5BrokerSupportIsWarning(brand: String, mode: String): Boolean =
    mode.uppercase() == "LIVE"

/**
 * Exact platform error: the DestinedFX terminal is MT5, so an MT4 account
 * cannot sign in to it. Shown before any password is collected or sent.
 */
fun mt5PlatformBlockMessage(brand: String, server: String, mode: String = ""): String {
    val name = mt5BotBrokerName(brand)
    val exact = server.trim().takeIf { mt5ExactServerValid(it) }
    // Mode-aware direction: an FBS Demo MT4 account must be sent to an FBS
    // Demo MT5 account, never to FBS Live. When the caller does not pass
    // the mode, infer it from the catalogued server / FBS naming.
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

// No broker is submit-blocked: every picker broker (FBS included, demo and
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
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val brokers = remember(query) {
        val q = query.trim()
        Mt5BotBrokerIds.map { id -> id to mt5BotBrokerName(id) }
            .filter { (id, name) -> q.isBlank() || name.contains(q, true) || id.contains(q, true) }
    }
    Column(
        Modifier.fillMaxSize().background(DarkBackground).verticalScroll(scrollState)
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
                    onClick = { if (mode != selectedMode) onModeChange(mode) },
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
            if (selectedMode == "LIVE") "Live mode selected — real money. Sign in with your live account, then START requires typing CONFIRM REAL TRADE."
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
                    Text("$name MT4/MT5 · ${if (selectedMode == "LIVE") "Live" else "Demo"}",
                        color = TextSecondary, fontSize = 11.sp)
                    Text(
                        mt5BrokerSupportNote(id, selectedMode),
                        color = if (mt5BrokerSupportIsWarning(id, selectedMode)) WarningAmber else ProfitGreen,
                        fontSize = 10.sp, lineHeight = 13.sp,
                        modifier = Modifier.testTag("mt5_broker_note_$id"),
                    )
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
                        if (saved) "Login ••••${slot.login.takeLast(4)} · ${slot.server.ifBlank { "server not saved" }}"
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
            onClick = {
                // This picker is the add-account screen: clear any search
                // filter and return to the broker list at the top, so the
                // button always does something visible.
                onQueryChange("")
                onAddAccount()
                scope.launch { scrollState.animateScrollTo(0) }
            },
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
    // Platform selection: MT5 is the terminal platform. MT4 is selectable
    // so an MT4 owner finds their exact server (e.g. FBS-Real-5) in the
    // catalogue and gets the exact platform error instead of a doomed
    // sign-in; the password field and SIGN IN stay disabled on MT4.
    var platform by remember(brand, mode, initialServer) {
        mutableStateOf(
            if (Mt5ServerCatalog.isMt4OnlyServer(brand, initialServer)) TradingPlatform.MT4
            else TradingPlatform.MT5
        )
    }
    // Catalogue rows for this broker/mode/platform only. When the
    // catalogue is empty the typed exact-server field is the only
    // route: never invent a broker-name Demo/Live label, which
    // looks selectable but is not a real broker server.
    val servers = remember(brand, mode, platform) {
        Mt5ServerCatalog.labelsForMode(brand, loginMode, platform)
    }
    // The caller seeds initialLogin for the mode the screen opened in.
    // Toggling DEMO<->LIVE must never carry that login (or a typed
    // password) into the other mode: the other mode starts blank and
    // toggling back restores the seeded login for the opening mode.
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
                Mt5ServerCatalog.defaultLabel(brand, loginMode).ifBlank { servers.firstOrNull().orEmpty() }
            }
        )
    }
    var serverMenu by remember { mutableStateOf(false) }
    // Search inside long server lists (Exness Live, FBS MT4): filters the
    // catalogue rows only; typed exact server stays available below.
    var serverQuery by remember(brand, mode, platform) { mutableStateOf("") }
    val visibleServers = Mt5ServerCatalog.searchLabels(brand, loginMode, platform, serverQuery)
    // A saved exact server that is not in the catalog opens in typed mode so
    // the saved slot is preserved and editable, never silently replaced.
    var customServer by remember(brand, mode, initialServer) {
        mutableStateOf(mt5ServerIsCustom(brand, mode, initialServer) || servers.isEmpty())
    }
    var savePassword by remember(brand, mode) { mutableStateOf(false) }
    val platformBlocked = platform == TradingPlatform.MT4 ||
        Mt5ServerCatalog.isMt4OnlyServer(brand, server)
    val canSubmit = !platformBlocked && login.trim().matches(Regex("[0-9]{1,20}")) &&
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
            Spacer(Modifier.weight(1f))
            Text("MT5", color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BrokerBadge(brand, 48)
            Column {
                Text(name, color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Black)
                Text("MT4/MT5 account sign-in", color = TextSecondary, fontSize = 12.sp)
            }
        }
        Text(
            mt5BrokerSupportNote(brand, mode),
            color = if (mt5BrokerSupportIsWarning(brand, mode)) WarningAmber else ProfitGreen,
            fontSize = 11.sp, lineHeight = 15.sp,
            modifier = Modifier.testTag("mt5_support_note"),
        )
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TradingPlatform.values().forEach { value ->
                val active = platform == value
                Button(
                    onClick = {
                        if (!busy && value != platform) {
                            platform = value
                            // Never carry a typed password into a platform
                            // that cannot sign in, and reseed the server
                            // from that platform's catalogue.
                            password = ""
                            val options = Mt5ServerCatalog.labelsForMode(brand, loginMode, value)
                            server = if (value == TradingPlatform.MT5) {
                                Mt5ServerCatalog.defaultLabel(brand, loginMode)
                                    .ifBlank { options.firstOrNull().orEmpty() }
                            } else options.firstOrNull().orEmpty()
                            customServer = options.isEmpty()
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(44.dp)
                        .testTag("mt5_platform_${value.name.lowercase()}"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) MT5Blue else DarkSurfaceVariant,
                        contentColor = if (active) Color.White else TextPrimary,
                    ),
                    shape = RoundedCornerShape(8.dp),
                ) { Text(value.name, fontWeight = FontWeight.Black) }
            }
        }
        if (platformBlocked) {
            Text(
                mt5PlatformBlockMessage(brand, server, mode),
                color = LossRed, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.testTag("mt5_platform_block"),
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
            enabled = !busy && !platformBlocked,
            trailingIcon = {
                IconButton(onClick = { passwordVisible = !passwordVisible }, enabled = !busy && !platformBlocked) {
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
                        if (Mt5ServerCatalog.isMt4OnlyServer(brand, server)) password = ""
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
                        server = if (platform == TradingPlatform.MT5) {
                            Mt5ServerCatalog.defaultLabel(brand, loginMode)
                                .ifBlank { servers.firstOrNull().orEmpty() }
                        } else servers.firstOrNull().orEmpty()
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
                    placeholder = { Text("e.g. Trial10, Real15, Real-5") },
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
                                Text("$option · ${platform.name}", fontFamily = FontFamily.Monospace)
                            },
                            onClick = {
                                server = option
                                if (Mt5ServerCatalog.isMt4OnlyServer(brand, option)) password = ""
                                serverMenu = false
                            },
                            modifier = Modifier.testTag("mt5_server_$option"),
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Type exact server…", fontWeight = FontWeight.Bold) },
                        onClick = {
                            customServer = true
                            serverMenu = false
                        },
                        modifier = Modifier.testTag("mt5_server_custom_option"),
                    )
                }
            }
            Text(
                "Server not listed? Open the list and choose “Type exact server…”.",
                color = TextMuted, fontSize = 10.sp,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Checkbox(
                checked = savePassword,
                enabled = !busy && !platformBlocked,
                onCheckedChange = { savePassword = it },
                modifier = Modifier.testTag("mt5_save_password"),
            )
            Text("Save password on this phone", color = TextSecondary, fontSize = 11.sp)
        }
        message?.let {
            Text(
                it,
                color = if (it.contains("Wrong", true) || it.contains("failed", true) ||
                    it.contains("not matched", true) || it.contains("does not match", true) ||
                    it.contains("not found on the terminal", true) ||
                    it.contains("could not connect", true) || it.contains("different account", true)
                ) LossRed else WarningAmber,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.testTag("mt5_login_message"),
            )
        }
        Button(
            onClick = { onSignIn(login.trim(), password, server.trim(), savePassword) },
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
