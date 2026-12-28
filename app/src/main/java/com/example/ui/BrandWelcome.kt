package com.example.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.GoldGlow
import com.example.ui.theme.GoldPrimary
import com.example.ui.theme.LossRed
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

private data class WelcomeCandle(val open: Double, val close: Double, val high: Double, val low: Double)

private data class WelcomeTicker(
    val symbol: String,
    val price: Double,
    val changePct: Double,
    val digits: Int,
)

private fun seedTickers(): List<WelcomeTicker> = listOf(
    WelcomeTicker("EURUSD", 1.08642, 0.18, 4),
    WelcomeTicker("GBPUSD", 1.27185, -0.11, 4),
    WelcomeTicker("XAUUSD", 2384.55, 0.42, 2),
    WelcomeTicker("USDJPY", 154.382, -0.23, 3),
    WelcomeTicker("BTCUSD", 67240.0, 1.07, 1),
)

private fun seedCandles(): List<WelcomeCandle> {
    val random = Random(20261211)
    var price = 1.0864
    return List(46) {
        val open = price
        val close = (open + random.nextDouble(-0.0012, 0.0013)).coerceAtLeast(0.9)
        val high = max(open, close) + random.nextDouble(0.0001, 0.0007)
        val low = min(open, close) - random.nextDouble(0.0001, 0.0007)
        price = close
        WelcomeCandle(open, close, high, low)
    }
}

private fun nextCandle(candles: List<WelcomeCandle>, random: Random): List<WelcomeCandle> {
    val last = candles.lastOrNull() ?: return seedCandles()
    val open = last.close
    val close = (open + random.nextDouble(-0.0009, 0.0010)).coerceAtLeast(0.9)
    val high = max(open, close) + random.nextDouble(0.00005, 0.00045)
    val low = min(open, close) - random.nextDouble(0.00005, 0.00045)
    return (candles + WelcomeCandle(open, close, high, low)).takeLast(46)
}

private fun nextTickers(tickers: List<WelcomeTicker>, random: Random): List<WelcomeTicker> =
    tickers.map { ticker ->
        val move = random.nextDouble(-1.0, 1.0) * ticker.price * 0.00055
        val price = (ticker.price + move).coerceAtLeast(0.0001)
        ticker.copy(price = price, changePct = ticker.changePct + move / price * 100.0)
    }

/**
 * Brand intro for a live trading terminal: a moving candlestick chart and ticking
 * FX prices. No network and no blocking work, so cold start stays fast on APK.
 * The user can enter at once with the button; it also continues alone after 7 s.
 */
@Composable
fun BrandWelcome(onFinished: () -> Unit) {
    val transition = rememberInfiniteTransition(label = "brand_motion")
    val glow by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(1150, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "brand_glow"
    )
    val sweep by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(3200, easing = FastOutSlowInEasing), RepeatMode.Restart),
        label = "chart_sweep"
    )

    var tickers by remember { mutableStateOf(seedTickers()) }
    var candles by remember { mutableStateOf(seedCandles()) }
    var entered by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val random = Random(System.currentTimeMillis().toInt())
        while (true) {
            delay(900L)
            tickers = nextTickers(tickers, random)
            candles = nextCandle(candles, random)
        }
    }
    LaunchedEffect(Unit) {
        delay(7000L)
        if (!entered) {
            entered = true
            onFinished()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF102534), DarkBackground, DarkBackground),
                    radius = 1100f
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize().alpha(0.45f)) {
            val columns = 8
            val rows = 12
            for (i in 1 until columns) {
                val x = size.width * i / columns
                drawLine(Color(0x1A33A69A), Offset(x, 0f), Offset(x, size.height))
            }
            for (i in 1 until rows) {
                val y = size.height * i / rows
                drawLine(Color(0x1A33A69A), Offset(0f, y), Offset(size.width, y))
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(GoldPrimary.copy(alpha = 0.08f + glow * 0.10f))
                    )
                    Image(
                        painter = painterResource(R.drawable.destinedfx_robot_icon),
                        contentDescription = "DestinedFX Bot icon",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(56.dp).clip(RoundedCornerShape(14.dp))
                    )
                }
                Column {
                    Text(
                        text = "DESTINEDFX",
                        color = Color.White,
                        fontSize = 26.sp,
                        letterSpacing = 3.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "LIVE MARKET INTELLIGENCE",
                        color = GoldGlow.copy(alpha = 0.9f),
                        fontSize = 9.sp,
                        letterSpacing = 2.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                tickers.forEach { ticker ->
                    Column(
                        modifier = Modifier
                            .background(DarkSurface, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            ticker.symbol,
                            color = TextSecondary,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            String.format(java.util.Locale.US, "%.${ticker.digits}f", ticker.price),
                            color = if (ticker.changePct >= 0) ProfitGreen else LossRed,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            String.format(java.util.Locale.US, "%+.2f%%", ticker.changePct),
                            color = if (ticker.changePct >= 0) ProfitGreen else LossRed,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(168.dp)
                    .background(DarkSurface.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
                    .padding(10.dp)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val high = candles.maxOf { it.high }
                    val low = candles.minOf { it.low }
                    val range = (high - low).takeIf { it > 0.0 } ?: 1.0
                    fun y(value: Double): Float = ((high - value) / range * size.height).toFloat()
                    val slot = size.width / candles.size.toFloat()
                    val bodyWidth = (slot * 0.6f).coerceAtLeast(2f)

                    val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                    for (i in 1..3) {
                        val gy = size.height * i / 4f
                        drawLine(Color(0x2233A69A), Offset(0f, gy), Offset(size.width, gy), 1f, pathEffect = dash)
                    }
                    candles.forEachIndexed { index, candle ->
                        val x = (index + 0.5f) * slot
                        val color = if (candle.close >= candle.open) ProfitGreen else LossRed
                        drawLine(color, Offset(x, y(candle.high)), Offset(x, y(candle.low)), 1.2f)
                        val top = min(y(candle.open), y(candle.close))
                        val body = abs(y(candle.open) - y(candle.close)).coerceAtLeast(1.5f)
                        drawRect(color, Offset(x - bodyWidth / 2f, top), Size(bodyWidth, body))
                    }
                    val last = candles.last()
                    val ly = y(last.close)
                    drawLine(GoldGlow, Offset(0f, ly), Offset(size.width, ly), 1f, pathEffect = dash)
                    drawCircle(GoldGlow, radius = 4f, center = Offset(sweep * size.width, ly))
                    drawRect(GoldGlow, Offset(size.width - 3.dp.toPx(), ly - 1.5f), Size(3.dp.toPx(), 3f))
                }
            }

            Text(
                text = "TRADE SMARTER · SEE THE STRUCTURE · ACT WITH DISCIPLINE",
                color = TextMuted,
                fontSize = 8.5.sp,
                letterSpacing = 1.2.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center
            )

            Button(
                onClick = {
                    if (!entered) {
                        entered = true
                        onFinished()
                    }
                },
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = DarkBackground)
            ) {
                Text(
                    "ENTER APP  →",
                    fontWeight = FontWeight.Black,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.5.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(ProfitGreen))
                Text(
                    "Market feed connects on the next screen",
                    color = TextSecondary,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(Modifier.width(2.dp))
            }
        }
    }
}
