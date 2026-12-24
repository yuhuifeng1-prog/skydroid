package com.skyphone.overlay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.R
import com.skyphone.overlay.net.ChatGptOAuth
import com.skyphone.overlay.net.SignIn

class SignInService : Service() {
    companion object {
        const val ACTION_START = "com.skyphone.overlay.SIGN_IN_START"
        const val ACTION_STOP = "com.skyphone.overlay.SIGN_IN_STOP"
        private const val CHANNEL_ID = "skyphone_signin"
        private const val NOTIF_ID = 1002
        private const val TIMEOUT_MS = ChatGptOAuth.ATTEMPT_TTL_MS

        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, SignInService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SignInService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val timeoutAction = Runnable {
        SignIn.peek()?.onServiceTimeout()
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "账号登录", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        startForeground(NOTIF_ID, buildNotification(), serviceType)
        running = true
        handler.removeCallbacks(timeoutAction)
        handler.postDelayed(timeoutAction, TIMEOUT_MS)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        SignIn.peek()?.onServiceTimeout()
        stopSelf(startId)
    }

    override fun onDestroy() {
        handler.removeCallbacks(timeoutAction)
        running = false
        SignIn.peek()?.onServiceDestroyed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .setAction(SignIn.ACTION_RETURN)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SkyDroid · 等待浏览器授权")
            .setContentText("完成 ChatGPT 登录后自动返回，点按回到登录页")
            .setSmallIcon(R.drawable.mark)
            .setOngoing(true)
            .setColor(Color.BLACK)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
