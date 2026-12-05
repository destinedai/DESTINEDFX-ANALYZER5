package com.example.autobot

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.destinedfx.core.autobot.NotificationTarget
import com.example.MainActivity
import com.example.R

/**
 * Keeps the process alive while the SIMULATED Auto Bot is running so scans, opens, closes and
 * notifications continue with the app closed. If Android kills the process anyway, the next
 * start posts "Bot was stopped by system - Tap to restart" (see [AutoBotRuntime.init]).
 */
class AutoBotForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AutoBotRuntime.init(this)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(AutoBotRuntime.EXTRA_TARGET, NotificationTarget.BOT.name),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("DestinedFX Auto Bot running")
            .setContentText("SIMULATED MT5 - scanning 17 pairs every 5s")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
            )
        } catch (_: Exception) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent is a system restart after process death: the session is gone, so do not
        // pretend the bot is running. The restart notice has already been posted by init().
        if (!AutoBotRuntime.isBotRunning()) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    companion object {
        const val CHANNEL = "dfx_bot_running"
        private const val NOTIFICATION_ID = 6_401

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, AutoBotForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AutoBotForegroundService::class.java))
        }
    }
}
