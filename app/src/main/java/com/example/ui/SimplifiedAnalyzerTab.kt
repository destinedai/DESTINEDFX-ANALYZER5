package com.example.ui

import androidx.compose.runtime.Composable

/** Single native Analyzer dashboard; all Bot execution controls remain in the separate Bot workspace. */
@Composable
fun SimplifiedAnalyzerTab(
    viewModel: DestinedFXViewModel,
    onExportAnalysis: () -> Unit = {}
) {
    SuperiorAnalyzerDashboard(viewModel = viewModel, onExportAnalysis = onExportAnalysis)
}
