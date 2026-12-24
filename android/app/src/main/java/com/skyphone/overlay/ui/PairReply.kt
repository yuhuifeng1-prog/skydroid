package com.skyphone.overlay.ui

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.skyphone.overlay.R
import com.skyphone.overlay.input.LocalInput
import com.skyphone.overlay.input.ControlInput
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.active
import java.util.concurrent.atomic.AtomicLong

/** A short-lived, user-initiated reply to pair with this phone only. */
class PairReply : BroadcastReceiver() {
    companion object {
        private const val CHANNEL = "pairing"
        private const val ID = 621
        private const val KEY = "code"
        private val deadline = AtomicLong()
        val activationPending = java.util.concurrent.atomic.AtomicBoolean()
        @Volatile var message: String? = null
        private fun notice(ctx:Context,text:String):Notification.Builder {
            val open=PendingIntent.getActivity(ctx,0,Intent(ctx,PairActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(ctx,CHANNEL).setSmallIcon(R.drawable.mark)
                .setContentTitle("SkyDroid · 本机配对").setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).setTimeoutAfter(120000)
        }
        fun cancel(ctx: Context) {
            deadline.set(0)
            activationPending.set(false)
            message = null
            ctx.getSystemService(NotificationManager::class.java).cancel(ID)
        }
        fun show(ctx:Context) {
            val nm=ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL,"无线调试配对",NotificationManager.IMPORTANCE_DEFAULT))
            val token=SystemClock.elapsedRealtime()+120000
            deadline.set(token)
            val intent=Intent(ctx,PairReply::class.java).putExtra("expires",token)
            val reply=PendingIntent.getBroadcast(ctx,ID,intent,PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            val input=RemoteInput.Builder(KEY).setLabel("六位配对码").setAllowFreeFormInput(true).build()
            val action=Notification.Action.Builder(null,"填写配对码",reply).addRemoteInput(input)
                .setAllowGeneratedReplies(false).setAuthenticationRequired(true).build()
            nm.notify(ID,notice(ctx,"打开系统配对弹窗后回复六位码。找不到服务时可回复“端口 配对码”。两分钟内有效。")
                .addAction(action).build())
        }
    }
    override fun onReceive(context:Context,intent:Intent) {
        val token=intent.getLongExtra("expires",0)
        if (!ControlInput.advanced || token<=SystemClock.elapsedRealtime() || !deadline.compareAndSet(token,0L) || OverlayService.status.active) return
        val value=RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY)?.toString() ?: return
        val pending=goAsync()
        val ctx=context.applicationContext
        val nm=ctx.getSystemService(NotificationManager::class.java)
        nm.cancel(ID)
        Thread {
            try {
                val result=runCatching { LocalInput.pairFromNotification(ctx,value) }
                if (!ControlInput.advanced) return@Thread
                val msg=if (result.isSuccess) "配对成功，点此通知返回并激活键鼠" else "配对失败，请重试或分屏手动配对"
                activationPending.set(result.isSuccess)
                message=msg
                nm.notify(ID,notice(ctx,msg).build())
            } finally { pending.finish() }
        }.start()
    }
}
