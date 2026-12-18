package com.example

import android.Manifest
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.destinedfx.core.autobot.NotificationCategory
import com.destinedfx.core.autobot.NotificationTarget
import com.destinedfx.core.autobot.NotificationTone
import com.example.autobot.AutoBotRuntime
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationDeliveryTest {

    @Test
    fun testNotificationReachesTheAndroidNotificationTray() {
        val app = ApplicationProvider.getApplicationContext<MyApplication>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AutoBotRuntime.init(app)

        AutoBotRuntime.post(
            NotificationCategory.SYSTEM,
            NotificationTone.INFO,
            "Test notification",
            "DestinedFX notifications are working on this phone.",
            NotificationTarget.BOT,
        )

        val manager = app.getSystemService(NotificationManager::class.java)
        val titles = shadowOf(manager).allNotifications.map { it.extras.getString("android.title") }
        assertTrue("Test notification was not posted: $titles", "Test notification" in titles)
    }
}
