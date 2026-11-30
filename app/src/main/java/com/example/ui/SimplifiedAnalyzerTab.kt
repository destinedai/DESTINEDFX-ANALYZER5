package com.example.ui

import androidx.compose.runtime.Composable

/** Clean Analyzer entry point; Bot and Trade Review are separate app destinations. */
@Composable
fun SimplifiedAnalyzerTab(viewModel: DestinedFXViewModel) {
    SuperiorAnalyzerDashboard(viewModel = viewModel)
}
