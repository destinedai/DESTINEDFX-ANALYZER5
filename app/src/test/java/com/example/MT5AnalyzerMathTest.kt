package com.example

import com.example.data.trade.VerifiedBrokerCandle
import com.example.data.trade.VerifiedBrokerQuote
import com.example.ui.MT5AnalyzerMath
import com.example.ui.analyzerTradingViewInterval
import com.example.ui.analyzerTradingViewTicker
import org.junit.Assert.*
import org.junit.Test

class MT5AnalyzerMathTest{
    private fun bars()=(0 until 30).map{i->
        val close=1.10+i*0.001+if(i%2==0)0.0002 else -0.0001
        VerifiedBrokerCandle("EURUSD.a","M15",1_800_000_000_000L+i*900_000L,close-0.0001,close+0.0004,close-0.0004,close,100.0)
    }
    private val quote=VerifiedBrokerQuote("EURUSD.a",1.1300,1.1302,5,1_800_000_000_000L,0)
    @Test fun missingMT5QuoteNeverCreatesDirectionalSignalOrTradeLevels(){
        val result=MT5AnalyzerMath.analyze(null,bars());assertEquals("NEUTRAL",result.trend);assertNull(result.stopLoss);assertNull(result.takeProfit)
    }
    @Test fun insufficientMT5BarsRemainNeutral(){
        val result=MT5AnalyzerMath.analyze(quote,bars().take(10));assertEquals("NEUTRAL",result.trend)
        assertNull(result.stopLoss);assertNull(result.takeProfit);assertNotNull(result.support);assertNotNull(result.resistance)
    }
    @Test fun verifiedMT5QuoteAndClosedCandlesCalculateLevels(){
        val result=MT5AnalyzerMath.analyze(quote,bars());assertTrue(result.trend in setOf("BUY","SELL","NEUTRAL"))
        assertTrue(result.confidence in 0..92);assertNotNull(result.support);assertNotNull(result.resistance)
        assertTrue(result.support!!<=result.resistance!!)
    }
    @Test fun PublicTradingViewMapsSymbolsIndependentlyOfBrokerQuote(){
        assertEquals("FX:EURUSD",analyzerTradingViewTicker("EURUSD.a"))
        assertEquals("TVC:GOLD",analyzerTradingViewTicker("XAUUSDm"))
        assertEquals("TVC:SILVER",analyzerTradingViewTicker("XAGUSD"))
        assertEquals("60",analyzerTradingViewInterval("H1"));assertEquals("1D",analyzerTradingViewInterval("D1"))
    }
}
