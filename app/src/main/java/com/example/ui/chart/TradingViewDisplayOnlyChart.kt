package com.example.ui.chart

import android.graphics.Color as AndroidColor
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

internal object TradingViewDisplayOnlyChartRuntime {
    @Volatile var widgetEnabled: Boolean = true
}

internal fun tradingViewSymbolForAnalyzer(symbol: String): String = when (symbol.trim().uppercase()) {
    "GOLD", "XAUUSD" -> "FX_IDC:XAUUSD"
    "SILVER", "XAGUSD" -> "FX_IDC:XAGUSD"
    "BTCUSD" -> "COINBASE:BTCUSD"
    "ETHUSD" -> "COINBASE:ETHUSD"
    "SOLUSD" -> "COINBASE:SOLUSD"
    "BNBUSD" -> "BINANCE:BNBUSDT"
    "XRPUSD" -> "COINBASE:XRPUSD"
    "DOGEUSD" -> "COINBASE:DOGEUSD"
    "LTCUSD" -> "COINBASE:LTCUSD"
    else -> "FX_IDC:${symbol.trim().uppercase()}"
}

internal fun tradingViewChartIdentity(symbol: String, timeframe: String): String =
    tradingViewSymbolForAnalyzer(symbol) + "|" + tradingViewIntervalForAnalyzer(timeframe)

internal fun tradingViewIntervalForAnalyzer(timeframe: String): String = when (timeframe.trim().uppercase()) {
    "M1" -> "1"
    "M2" -> "2"
    "M5" -> "5"
    "M15" -> "15"
    "M30" -> "30"
    "H1" -> "60"
    "H4" -> "240"
    else -> "15"
}

@Composable
fun TradingViewDisplayOnlyChart(
    symbol: String,
    timeframe: String,
    modifier: Modifier = Modifier
) {
    val tvSymbol = tradingViewSymbolForAnalyzer(symbol)
    val interval = tradingViewIntervalForAnalyzer(timeframe)
    val identity = tradingViewChartIdentity(symbol, timeframe)
    val html = remember(tvSymbol, interval) { widgetHtml(tvSymbol, interval) }

    if (!TradingViewDisplayOnlyChartRuntime.widgetEnabled) {
        Box(
            modifier = modifier.fillMaxSize().background(Color(0xFF1B1528)),
            contentAlignment = Alignment.Center
        ) {
            Text("TRADINGVIEW · DISPLAY ONLY", color = Color(0xFF9A78D8), fontSize = 10.sp)
        }
    } else AndroidView(
        modifier = modifier.background(Color(0xFF1B1528)).testTag("tradingview_display_chart"),
        factory = { context ->
            WebView(context).apply {
                tag = identity
                setBackgroundColor(AndroidColor.rgb(27, 21, 40))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                webViewClient = WebViewClient()
                webChromeClient = WebChromeClient()
                loadDataWithBaseURL("https://www.tradingview.com/", html, "text/html", "UTF-8", null)
            }
        },
        update = { view ->
            if (view.tag != identity) {
                view.tag = identity
                view.loadDataWithBaseURL("https://www.tradingview.com/", html, "text/html", "UTF-8", null)
            }
        },
        onRelease = { view ->
            view.stopLoading()
            view.webChromeClient = null
            view.destroy()
        }
    )
}

private fun widgetHtml(symbol: String, interval: String): String {
    val options = JSONObject()
        .put("autosize", true)
        .put("symbol", symbol)
        .put("interval", interval)
        .put("timezone", "Etc/UTC")
        .put("theme", "dark")
        .put("style", "1")
        .put("locale", "en")
        .put("enable_publishing", false)
        .put("allow_symbol_change", false)
        .put("hide_top_toolbar", true)
        .put("hide_side_toolbar", true)
        .put("hide_volume", true)
        .put("save_image", false)
        .put("calendar", false)
        .put("withdateranges", false)
        .put("backgroundColor", "#1B1528")
        .put("gridColor", "rgba(215,179,90,0.10)")
        .put("support_host", "https://www.tradingview.com")
    return """
        <!doctype html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
          <style>
            html,body,.tradingview-widget-container,.tradingview-widget-container__widget {
              width:100%;height:100%;margin:0;padding:0;overflow:hidden;background:#1B1528;
            }
          </style>
        </head>
        <body>
          <div class="tradingview-widget-container">
            <div class="tradingview-widget-container__widget"></div>
            <script type="text/javascript" src="https://s3.tradingview.com/external-embedding/embed-widget-advanced-chart.js" async>
              $options
            </script>
          </div>
        </body>
        </html>
    """.trimIndent()
}
