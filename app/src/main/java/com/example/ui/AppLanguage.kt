package com.example.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.ui.theme.ElectricCyan

enum class AppLanguage(val code: String, val label: String) {
    EN("EN", "English"),
    FR("FR", "Français"),
    ES("ES", "Español"),
}

object AppLanguageState {
    var current by mutableStateOf(AppLanguage.EN)
}

/** Inline translation for the screens wired in Phase 1. English is always the fallback. */
fun tr(en: String, fr: String, es: String): String = when (AppLanguageState.current) {
    AppLanguage.EN -> en
    AppLanguage.FR -> fr.ifBlank { en }
    AppLanguage.ES -> es.ifBlank { en }
}

fun localizedScreenTitle(screen: DestinedFXScreen): String = when (screen) {
    DestinedFXScreen.Home -> tr("Home", "Accueil", "Inicio")
    DestinedFXScreen.Brokers -> tr("Brokers", "Courtiers", "Brókers")
    DestinedFXScreen.Settings -> tr("Settings", "Réglages", "Ajustes")
    DestinedFXScreen.Quotes -> tr("Quotes", "Cotations", "Cotizaciones")
    DestinedFXScreen.Charts -> tr("Charts", "Graphiques", "Gráficos")
    DestinedFXScreen.Bot -> tr("Trade", "Trade", "Operar")
    DestinedFXScreen.TradeReview -> tr("History", "Historique", "Historial")
    else -> screen.title
}

@Composable
fun LanguageButton(modifier: Modifier = Modifier) {
    val language = AppLanguageState.current
    TextButton(
        onClick = {
            AppLanguageState.current = AppLanguage.entries[
                (language.ordinal + 1) % AppLanguage.entries.size
            ]
        },
        modifier = modifier.testTag("language_button"),
    ) {
        Text(
            language.code,
            color = ElectricCyan,
            fontSize = 11.sp,
            fontWeight = FontWeight.Black,
        )
    }
}
