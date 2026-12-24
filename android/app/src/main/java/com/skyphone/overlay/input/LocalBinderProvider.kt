package com.skyphone.overlay.input

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object LocalBinderHandoff {
    private val lock = Any()
    private var activeSlot: Slot? = null

    class Slot(val token: String) {
        private val latch = CountDownLatch(1)
        @Volatile var mouse: IMouse? = null
            private set

        fun complete(remote: IMouse) {
            mouse = remote
            latch.countDown()
        }

        fun await(timeoutMs: Long): IMouse? {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return mouse
        }
    }

    fun open(token: String): Slot = synchronized(lock) {
        Slot(token).also { activeSlot = it }
    }

    fun clear(slot: Slot) = synchronized(lock) {
        if (activeSlot === slot) activeSlot = null
    }

    fun deliver(token: String, remote: IMouse): Boolean {
        val slot = synchronized(lock) {
            val current = activeSlot ?: return false
            val expected = current.token.toByteArray(Charsets.US_ASCII)
            val received = token.toByteArray(Charsets.US_ASCII)
            if (!MessageDigest.isEqual(expected, received)) return false
            activeSlot = null
            current
        }
        slot.complete(remote)
        return true
    }
}

class LocalBinderProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val caller = Binder.getCallingUid()
        if (caller != Process.SHELL_UID && caller != Process.ROOT_UID) {
            throw SecurityException("Only shell or root may publish local input binder")
        }
        if (method != "bind" || arg.isNullOrEmpty() || extras == null) return null
        val binder = extras.getBinder("mouse") ?: return null
        val remote = IMouse.Stub.asInterface(binder) ?: return null
        return if (LocalBinderHandoff.deliver(arg, remote)) Bundle() else null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
