package com.example

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Mt5FlowScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<Mt5FlowScreenshotActivity>()

    @Test
    fun capturesBrokerPickerDerivLoginAndFbsLogin() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = instrumentation.targetContext.contentResolver
        val relativePath = "${Environment.DIRECTORY_PICTURES}/DESTINEDFX-MT5-Flow/"
        resolver.delete(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "${MediaStore.Images.Media.RELATIVE_PATH} = ?",
            arrayOf(relativePath),
        )
        runShell(instrumentation, "wm density 160")
        runShell(instrumentation, "wm size 390x844")
        try {
            composeRule.activity.show("picker")
            waitForTag("mt5_account_picker")
            capture(instrumentation, relativePath, "bot_brokers_390dp.png")

            composeRule.activity.show("deriv")
            waitForTag("mt5_broker_login")
            capture(instrumentation, relativePath, "deriv_login_390dp.png")

            composeRule.activity.show("fbs")
            waitForTag("mt5_broker_login")
            capture(instrumentation, relativePath, "fbs_login_390dp.png")
        } finally {
            runShell(instrumentation, "wm size reset")
            runShell(instrumentation, "wm density reset")
            composeRule.waitForIdle()
        }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            runCatching { composeRule.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess
        }
        composeRule.waitForIdle()
        SystemClock.sleep(300)
    }

    private fun capture(
        instrumentation: android.app.Instrumentation,
        relativePath: String,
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
        val resolver = instrumentation.targetContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values),
        ) { "Could not create MediaStore entry for $fileName" }
        try {
            val stream = checkNotNull(resolver.openOutputStream(uri)) {
                "Could not open MediaStore entry for $fileName"
            }
            stream.use { destination ->
                assertTrue(image!!.compress(Bitmap.CompressFormat.PNG, 100, destination))
            }
            val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            check(resolver.update(uri, publish, null, null) == 1)
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
        image!!.recycle()
    }

    private fun runShell(instrumentation: android.app.Instrumentation, command: String): String {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }
}
