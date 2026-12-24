package com.skyphone.overlay.service

import com.skyphone.overlay.net.SkydiveHttpException
import java.io.IOException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLPeerUnverifiedException

/** Only used while a single user-approved projection is alive. Times are elapsed milliseconds. */
internal class ReconnectPolicy {
    enum class Action { WAIT, REPLACE, CONNECT, GIVE_UP }
    private var attempt = 0
    private var lostAt: Long? = null
    private var retryAt: Long? = null
    private var deadline: Long? = null
    private var stableAt: Long? = null
    private var expires: Long? = null
    private var stopped = false

    fun connecting(now: Long) {
        retryAt = null
        deadline = now + 30_000
    }

    fun ready(now: Long) {
        deadline = null
        stableAt = now + 15_000
    }

    fun network(up: Boolean, now: Long) {
        if (up) lostAt = null else if (lostAt == null) lostAt = now
    }

    fun failed(now: Long): Action {
        if (stopped || retryAt != null) return Action.WAIT
        if (attempt >= 6) return Action.GIVE_UP
        if (expires == null) expires = now + 180_000
        lostAt = null
        stableAt = null
        deadline = null
        retryAt = now + (1000L shl attempt++)
        return Action.REPLACE
    }

    fun tick(now: Long, online: Boolean): Action {
        if (stopped) return Action.WAIT
        if (stableAt?.let { now >= it } == true && lostAt == null) {
            stableAt = null
            expires = null
            attempt = 0
        }
        if (stableAt == null && expires?.let { now >= it } == true) return Action.GIVE_UP
        if (retryAt?.let { online && now >= it } == true) {
            connecting(now)
            return Action.CONNECT
        }
        if (lostAt?.let { now - it >= 5000 } == true || deadline?.let { now >= it } == true)
            return failed(now)
        return Action.WAIT
    }

    fun stop() { stopped = true }

    companion object {
        fun transient(error: Throwable): Boolean {
            if (error is SkydiveHttpException) return error.status == 408 || error.status in 500..599
            // A VPN can drop the TCP socket mid-handshake during a network switch.
            // Keep TLS validation intact and never retry a rejected peer certificate.
            return error is IOException && generateSequence<Throwable>(error) { it.cause }.take(16).none {
                it is SSLPeerUnverifiedException || it is CertificateException || it is CertPathValidatorException
            }
        }
    }
}
