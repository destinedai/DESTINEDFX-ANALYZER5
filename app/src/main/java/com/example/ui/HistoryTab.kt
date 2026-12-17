package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.CardBorder
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkSurfaceVariant
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * History tab in MT5 style: closed trades from the logged in MT5 account, and the analyses
 * saved on this phone. Every row opens.
 */
@Composable
fun HistoryTab(viewModel: DestinedFXViewModel, onOpenLogin: () -> Unit = {}) {
    var showSaved by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(DarkBackground).testTag("history_tab")) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HistorySwitch(tr("Closed trades", "Trades fermés", "Operaciones cerradas"), !showSaved, Modifier.weight(1f).testTag("history_toggle_trades")) {
                showSaved = false
            }
            HistorySwitch(tr("Saved analysis", "Analyses enregistrées", "Análisis guardados"), showSaved, Modifier.weight(1f).testTag("history_toggle_saved")) {
                showSaved = true
            }
        }
        if (showSaved) SavedAnalysisHistory() else TradeReviewTab(viewModel, onOpenLogin)
    }
}

@Composable
private fun HistorySwitch(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.fillMaxWidth().clickable { onClick() }
            .background(if (selected) ElectricCyan else DarkSurfaceVariant, RoundedCornerShape(8.dp))
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (selected) DarkBackground else TextSecondary,
            fontSize = 12.sp, fontWeight = if (selected) FontWeight.Black else FontWeight.Medium
        )
    }
}

@Composable
private fun SavedAnalysisHistory() {
    val context = LocalContext.current
    var items by remember { mutableStateOf(loadSavedAnalyses(context)) }
    var openItem by remember { mutableStateOf<SavedAnalysis?>(null) }

    Column(Modifier.fillMaxSize()) {
        if (items.isEmpty()) {
            Text(
                tr("No saved analysis yet. Open Charts, tap ANALYZE, then SAVE.", "Aucune analyse. Ouvrez Graphiques, ANALYSER puis ENREGISTRER.", "Sin análisis. Abre Gráficos, ANALIZAR y GUARDAR."),
                color = TextSecondary, fontSize = 12.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 16.dp)
            )
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize().testTag("saved_analysis_list")) {
            items(items, key = { it.id }) { item ->
                Row(
                    Modifier.fillMaxWidth().background(DarkSurface)
                        .clickable { openItem = item }
                        .padding(horizontal = 14.dp, vertical = 11.dp)
                        .testTag("saved_analysis_row_${item.id}"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${item.symbol} · ${item.timeframe}", color = TextPrimary,
                            fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Text(
                            SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(Date(item.createdAtMs)),
                            color = TextMuted, fontSize = 10.sp
                        )
                    }
                    Text(
                        item.signal,
                        color = when (item.signal) {
                            "BUY" -> ProfitGreen
                            "SELL" -> LossRed
                            else -> WarningAmber
                        },
                        fontSize = 13.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace
                    )
                }
                HorizontalDivider(color = CardBorder)
            }
        }
    }

    openItem?.let { item ->
        AlertDialog(
            onDismissRequest = { openItem = null },
            title = { Text("${item.symbol} · ${item.timeframe} · ${item.signal}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AnalysisLine(tr("Entry", "Entrée", "Entrada"), item.entry, item)
                    AnalysisLine(tr("Stop loss", "Stop loss", "Stop loss"), item.stopLoss, item)
                    AnalysisLine("TP1", item.takeProfit1, item)
                    AnalysisLine("TP2", item.takeProfit2, item)
                    Text(tr("Reward / risk", "Rendement / risque", "Beneficio / riesgo") + ": ${item.rewardRisk}", color = TextPrimary, fontSize = 12.sp)
                    if (item.confidence > 0) {
                        Text(tr("Confluence", "Confluence", "Confluencia") + ": ${item.confidence}/100", color = TextPrimary, fontSize = 12.sp)
                    }
                    if (item.reason.isNotBlank()) {
                        Text(item.reason, color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { openItem = null }) { Text(tr("Close", "Fermer", "Cerrar")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    items = items.filterNot { it.id == item.id }
                    persistSavedAnalyses(context, items)
                    openItem = null
                }) { Text(tr("Delete", "Supprimer", "Borrar"), color = LossRed) }
            },
        )
    }
}

@Composable
private fun AnalysisLine(label: String, value: Double, item: SavedAnalysis) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = TextSecondary, fontSize = 12.sp)
        Text(
            if (value > 0.0) formatQuotePrice(value, item.symbol) else "—",
            color = TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold
        )
    }
}
