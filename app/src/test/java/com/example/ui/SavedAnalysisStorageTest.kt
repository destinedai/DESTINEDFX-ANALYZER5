package com.example.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Saved analyses must survive a restart, load in order, and delete for good. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavedAnalysisStorageTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun sample(id: String, signal: String) = SavedAnalysis(
        id = id,
        symbol = "XAUUSD",
        timeframe = "M15",
        signal = signal,
        currentPrice = 2400.5,
        entry = 2400.5,
        stopLoss = 2395.0,
        takeProfit1 = 2406.0,
        takeProfit2 = 2411.5,
        rewardRisk = "1 : 2.0",
        confidence = 72,
        reason = "Price is above EMA20 and EMA50.",
        createdAtMs = 1_700_000_000_000L,
    )

    @Test
    fun saveLoadOpenAndDeleteRoundTrip() {
        val context = context()
        persistSavedAnalyses(context, emptyList())
        assertTrue(loadSavedAnalyses(context).isEmpty())

        val first = sample("id-1", "BUY")
        val second = sample("id-2", "WAIT")
        persistSavedAnalyses(context, listOf(first, second))

        val loaded = loadSavedAnalyses(context)
        assertEquals(2, loaded.size)
        assertEquals(first, loaded[0])
        assertEquals(second, loaded[1])

        persistSavedAnalyses(context, loaded.filterNot { it.id == first.id })
        val afterDelete = loadSavedAnalyses(context)
        assertEquals(1, afterDelete.size)
        assertEquals("id-2", afterDelete.single().id)
    }

    @Test
    fun corruptStorageReturnsEmptyListInsteadOfCrashing() {
        val context = context()
        context.getSharedPreferences("destinedfx_saved_analyses", Context.MODE_PRIVATE)
            .edit().putString("items", "{not json").commit()
        assertTrue(loadSavedAnalyses(context).isEmpty())
        persistSavedAnalyses(context, emptyList())
    }
}
