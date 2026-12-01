package com.example.ui.chart

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Display-only chart host. It accepts no market prices, quotes or candle data. */
@Composable
fun TradingChartContainer(
    activeSymbol: String,
    selectedTimeframe: String,
    modifier: Modifier = Modifier
) {
    TradingViewDisplayOnlyChart(activeSymbol, selectedTimeframe, modifier)
}
