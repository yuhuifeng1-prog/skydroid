package com.skyphone.overlay.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import com.skyphone.overlay.R
import com.skyphone.overlay.input.LocalInput
import com.skyphone.overlay.ui.PairActivity

/** Owns the local link only. This service never requests microphone or screen capture. */
class InputStandby : Service() {
    companion object {
        private const val CHANNEL = "local_input"
        private const val STOP = "local_input.stop"
        fun start(context: Context) {
            context.startForegroundService(Intent(context, InputStandby::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val watch = object : Runnable {
        override fun run() {
            if (LocalInput.instance?.viaShizuku != false) stopSelf()
            else handler.postDelayed(this, 5000)
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            LocalInput.instance?.takeUnless { it.viaShizuku }?.let {
                LocalInput.drop(it)
                OverlayService.instance?.stopSession("user_stop")
            }
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "本机键鼠", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, PairActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, InputStandby::class.java)
            .setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.mark).setContentTitle("SkyDroid · 本机键鼠已就绪")
            .setContentText("可关闭 Wi-Fi。断开键鼠也会结束语音会话。")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "断开键鼠", stop).build()).build()
        startForeground(1002, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        handler.removeCallbacks(watch)
        watch.run()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(watch)
        LocalInput.instance?.takeUnless { it.viaShizuku }?.let(LocalInput::drop)
        super.onDestroy()
    }
}
