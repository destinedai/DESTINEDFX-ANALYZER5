package com.example.ui.autobot

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.destinedfx.core.autobot.AppNotification
import com.destinedfx.core.autobot.NotificationCategory
import com.destinedfx.core.autobot.NotificationTarget
import com.destinedfx.core.autobot.NotificationTone
import com.example.autobot.AutoBotRuntime
import com.example.ui.theme.*
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale

internal fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier = composed {
    clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
}

@Composable
fun NotificationBell(onClick: () -> Unit) {
    val items by AutoBotRuntime.notifications.collectAsStateWithLifecycle()
    val unread = items.count { !it.read }
    IconButton(onClick = onClick, modifier = Modifier.size(30.dp).testTag("notification_bell")) {
        BadgedBox(badge = {
            if (unread > 0) Badge(containerColor = LossRed, modifier = Modifier.testTag("notification_badge")) {
                Text(if (unread > 99) "99+" else unread.toString(), fontSize = 9.sp)
            }
        }) {
            Icon(Icons.Default.Notifications, contentDescription = "Notifications, $unread unread", tint = TextSecondary, modifier = Modifier.size(18.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationSheet(onDismiss: () -> Unit, onNavigate: (NotificationTarget) -> Unit) {
    val items by AutoBotRuntime.notifications.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    val groups = remember(items) {
        val zone = ZoneId.systemDefault()
        val today = Instant.now().atZone(zone).toLocalDate()
        items.sortedByDescending { it.timeMillis }.groupBy {
            when (Instant.ofEpochMilli(it.timeMillis).atZone(zone).toLocalDate()) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> "Earlier"
            }
        }.toList().sortedBy { listOf("Today", "Yesterday", "Earlier").indexOf(it.first) }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = DarkBackground) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("notification_sheet")) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (showSettings) "Notification settings" else "Notifications", color = TextPrimary,
                    fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { showSettings = !showSettings }, modifier = Modifier.testTag("notification_settings_toggle")) {
                    Text(if (showSettings) "List" else "Settings")
                }
            }
            if (showSettings) {
                NotificationSettings()
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = AutoBotRuntime::markAllRead, enabled = items.any { !it.read },
                        modifier = Modifier.testTag("mark_all_read")) { Text("Mark all read") }
                    TextButton(onClick = AutoBotRuntime::clearAll, enabled = items.isNotEmpty(),
                        modifier = Modifier.testTag("clear_all")) { Text("Clear all", color = LossRed) }
                }
                if (items.isEmpty()) {
                    Text("No notifications yet. Bot trades, MT5 login, signals and P/L alerts appear here.",
                        color = TextSecondary, fontSize = 14.sp, modifier = Modifier.padding(vertical = 24.dp))
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        groups.forEach { (label, list) ->
                            item(key = "h_$label") { Text(label, color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
                            items(list, key = { it.id }) { n ->
                                SwipeRow(n, onOpen = {
                                    AutoBotRuntime.markRead(n.id)
                                    onNavigate(n.target)
                                })
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeRow(n: AppNotification, onOpen: () -> Unit) {
    val state = rememberSwipeToDismissBoxState(confirmValueChange = {
        if (it != SwipeToDismissBoxValue.Settled) { AutoBotRuntime.delete(n.id); true } else false
    })
    SwipeToDismissBox(state = state, backgroundContent = {
        Box(Modifier.fillMaxSize().clip(MaterialTheme.shapes.medium).background(LossRed).padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterEnd) { Text("Delete", color = TextPrimary) }
    }) {
        val tint = toneColor(n.tone)
        val time = remember { SimpleDateFormat("HH:mm", Locale.US) }
        Row(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(DarkSurface)
                .clickable(onClick = onOpen).padding(12.dp).testTag("notification_item"),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.padding(top = 5.dp).size(10.dp).clip(CircleShape).background(tint))
            Column(Modifier.weight(1f)) {
                Text(n.title, color = TextPrimary, fontSize = 14.sp, fontWeight = if (n.read) FontWeight.Normal else FontWeight.Bold)
                Text(n.body, color = TextSecondary, fontSize = 13.sp, lineHeight = 18.sp)
            }
            Text(time.format(Date(n.timeMillis)), color = TextMuted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun NotificationSettings() {
    val prefs by AutoBotRuntime.prefs.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        NotificationCategory.entries.forEach { c ->
            ToggleRow(c.label, prefs.isOn(c), "notif_pref_${c.name.lowercase()}") { AutoBotRuntime.updatePrefs(prefs.with(c, it)) }
        }
        ToggleRow("Sound", prefs.sound, "notif_pref_sound") { AutoBotRuntime.updatePrefs(prefs.copy(sound = it)) }
        ToggleRow("Vibration", prefs.vibration, "notif_pref_vibration") { AutoBotRuntime.updatePrefs(prefs.copy(vibration = it)) }
    }
}

@Composable
private fun ToggleRow(label: String, on: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = onChange, modifier = Modifier.testTag(tag))
    }
}

internal fun toneColor(t: NotificationTone): Color = when (t) {
    NotificationTone.PROFIT -> ProfitGreen
    NotificationTone.LOSS -> LossRed
    NotificationTone.WARNING -> GoldWaiting
    NotificationTone.INFO -> ElectricCyan
}
