package com.example

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.ui.bot.BotTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BotTradingScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<BotScreenshotActivity>()

    @Test
    fun capturesBotTradeHistoryTicketAndAccount() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val outputDirectory = File(instrumentation.targetContext.filesDir, "bot-ui-review")
        outputDirectory.deleteRecursively()
        check(outputDirectory.mkdirs()) { "Unable to create bot screenshot output directory" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "Shared screenshot export requires Android 10 or later" }
        val resolver = instrumentation.targetContext.contentResolver
        val relativePath = "${Environment.DIRECTORY_PICTURES}/DESTINEDFX-Bot-UI-Review/"
        resolver.delete(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "${MediaStore.Images.Media.RELATIVE_PATH} = ?",
            arrayOf(relativePath),
        )

        setLogicalDisplay(instrumentation, 390, 844)
        try {
            composeRule.activity.showTab(BotTab.TRADE)
            waitForTag("bot_balance")
            capture(instrumentation, resolver, relativePath, outputDirectory, "bot_trade_390dp.png")

            composeRule.activity.showTab(BotTab.HISTORY)
            waitForTag("bot_history_50123457")
            capture(instrumentation, resolver, relativePath, outputDirectory, "bot_history_390dp.png")

            composeRule.activity.showTab(BotTab.TRADE)
            composeRule.activity.showTicket()
            waitForTag("bot_ticket_buy")
            capture(instrumentation, resolver, relativePath, outputDirectory, "bot_ticket_390dp.png")

            composeRule.activity.showTab(BotTab.ACCOUNT)
            waitForTag("bot_logout", scrollTo = true)
            capture(instrumentation, resolver, relativePath, outputDirectory, "bot_account_390dp.png")

            assertEquals("Expected four Bot screenshots", 4, outputDirectory.listFiles()?.size)
        } finally {
            runShell(instrumentation, "wm size reset")
            runShell(instrumentation, "wm density reset")
            composeRule.waitForIdle()
        }
    }

    private fun waitForTag(tag: String, scrollTo: Boolean = false) {
        // AccountTab is a verticalScroll Column and bot_logout sits below the
        // fold at 390x844: the node exists but assertIsDisplayed never passes
        // until it is scrolled into view.
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            runCatching {
                val node = composeRule.onNodeWithTag(tag)
                if (scrollTo) node.performScrollTo()
                node.assertIsDisplayed()
            }.isSuccess
        }
        composeRule.waitForIdle()
        SystemClock.sleep(200)
    }

    private fun capture(
        instrumentation: android.app.Instrumentation,
        resolver: android.content.ContentResolver,
        relativePath: String,
        outputDirectory: File,
        fileName: String,
    ) {
        var image = instrumentation.uiAutomation.takeScreenshot()
        var attempts = 1
        while (image == null && attempts < 8) {
            SystemClock.sleep(500)
            composeRule.waitForIdle()
            image = instrumentation.uiAutomation.takeScreenshot()
            attempts++
        }
        assertNotNull("Screenshot unavailable for $fileName", image)
        val screenshot = File(outputDirectory, fileName)
        screenshot.outputStream().use { stream ->
            assertTrue("PNG encoding failed for $fileName", image!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
        assertTrue("Screenshot is unexpectedly small: $fileName", screenshot.length() > 2_000L)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val imageUri = checkNotNull(
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values),
        ) { "Could not create shared MediaStore entry for $fileName" }
        try {
            val stream = checkNotNull(resolver.openOutputStream(imageUri)) {
                "Could not open shared MediaStore entry for $fileName"
            }
            stream.use { destination ->
                screenshot.inputStream().use { source -> source.copyTo(destination) }
            }
            val publishValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            check(resolver.update(imageUri, publishValues, null, null) == 1) {
                "Could not publish shared MediaStore entry for $fileName"
            }
        } catch (failure: Throwable) {
            resolver.delete(imageUri, null, null)
            throw failure
        }
        image!!.recycle()
    }

    private fun setLogicalDisplay(instrumentation: android.app.Instrumentation, widthDp: Int, heightDp: Int) {
        runShell(instrumentation, "wm density 160")
        runShell(instrumentation, "wm size ${widthDp}x${heightDp}")
        SystemClock.sleep(200)
    }

    private fun runShell(instrumentation: android.app.Instrumentation, command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }
}
