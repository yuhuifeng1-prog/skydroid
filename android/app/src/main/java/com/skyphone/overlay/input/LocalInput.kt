package com.skyphone.overlay.input

import android.content.Context
import android.os.Build
import android.os.IBinder
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.Surface
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

private class ThisPhone : AbsAdbConnectionManager() {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "skydroid-adb-v2"
    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(6, TimeUnit.SECONDS)
        if (!store.containsAlias(alias)) {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests("NONE","SHA-1","SHA-256","SHA-384","SHA-512")
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                // Conscrypt encodes the TLS signature internally and uses the
                // platform's signing operation with a preformatted block.
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            KeyPairGenerator.getInstance("RSA","AndroidKeyStore").run {
                initialize(spec)
                generateKeyPair()
            }
        }
    }
    override fun getDeviceName() = "SkyDroid"
    override fun getPrivateKey() = store.getKey(alias,null) as PrivateKey
    override fun getCertificate() = checkNotNull(store.getCertificate(alias))
}

internal object MousePolicy {
    fun textCodes(value: String): List<Int>? {
        if (value.length !in 1..128 || value.any { it.code !in 32..126 }) return null
        return value.map { it.code }
    }
    fun command(x:Float, y:Float, ex:Float, ey:Float, ms:Long): String? {
        if (listOf(x,y,ex,ey).any { !it.isFinite() || it < 0 || it > 16384 }) return null
        return "M ${x.roundToInt()} ${y.roundToInt()} ${ex.roundToInt()} ${ey.roundToInt()} ${ms.coerceIn(16,1200)}"
    }
    fun wheel(dx: Float, dy: Float): Pair<Int,Int> {
        fun steps(v:Float) = if (v == 0f || !v.isFinite()) 0 else
            (kotlin.math.abs(v) / 105f).coerceIn(1f,8f).roundToInt() * if (v < 0f) -1 else 1
        return steps(dx) to steps(-dy)
    }
}

private class PairedLink(private val pipe: Socket) {
    private val reader = pipe.inputStream.bufferedReader(Charsets.US_ASCII)
    private val writer = pipe.outputStream.bufferedWriter(Charsets.US_ASCII)
    init { check(reader.readLine() == "SKYDROID2") { "本机键鼠服务未就绪" } }
    fun close() = pipe.close()
    fun request(line: String): Boolean {
        writer.write(line)
        writer.write("\n")
        writer.flush()
        return (reader.readLine() ?: throw IOException("输入服务退出")) == "OK"
    }
}

class LocalInput private constructor(
    val viaShizuku: Boolean,
    private val mirror: IMouse?,
    private val send: (String) -> Boolean,
    private val release: () -> Unit,
) : InputBackend {
    @Volatile private var closed = false
    @Volatile private var inputEpoch = 0L
    fun cancelTyping() { inputEpoch++ }
    private val available get() = !closed
    val canMirror: Boolean get() = available && mirror?.asBinder()?.isBinderAlive == true
    private var heartbeat: java.util.concurrent.ScheduledFuture<*>? = null
    private fun close() {
        if (closed) return
        closed = true
        heartbeat?.cancel(false)
        runCatching { mirror?.stopMirror() }
        runCatching { release() }
        synchronized(stateLock) {
            if (current === this) {
                current = null
                linked.value = false
            }
        }
    }
    fun startMirror(client: IBinder, surface: Surface, width: Int, height: Int, densityDpi: Int): Boolean {
        if (!available || this !== instance) return false
        return runCatching { mirror?.startMirror(client, surface, width, height, densityDpi) == true }
            .getOrDefault(false)
    }
    fun resizeMirror(width: Int, height: Int, densityDpi: Int): Boolean {
        if (!available || this !== instance) return false
        return runCatching { mirror?.resizeMirror(width, height, densityDpi) == true }
            .getOrDefault(false)
    }
    fun stopMirror() {
        runCatching { mirror?.stopMirror() }
    }
    fun linkMirrorDeath(recipient: IBinder.DeathRecipient): Boolean =
        runCatching { mirror?.asBinder()?.linkToDeath(recipient, 0); mirror != null }.getOrDefault(false)
    fun unlinkMirrorDeath(recipient: IBinder.DeathRecipient) {
        runCatching { mirror?.asBinder()?.unlinkToDeath(recipient, 0) }
    }
    @Synchronized private fun request(line: String): Boolean {
        if (!available || this !== instance) return false
        return try {
            send(line)
        } catch (_: Exception) { close(); false }
    }
    override suspend fun tap(x: Float,y: Float,durationMs: Long) =
        MousePolicy.command(x,y,x,y,durationMs)?.let(::request) ?: false
    override suspend fun swipe(points: List<Pair<Float,Float>>, durationMs: Long): Boolean {
        if (points.size < 2) return false
        val (x,y) = points.first()
        val (ex,ey) = points.last()
        return MousePolicy.command(x,y,ex,ey,durationMs)?.let(::request) ?: false
    }
    fun wheel(x:Float,y:Float,dx:Float,dy:Float): Boolean {
        val (h,v) = MousePolicy.wheel(dx,dy)
        return request("W ${x.toInt()} ${y.toInt()} $h $v")
    }
    override suspend fun pinch(cx:Float, cy:Float, startHalfSpan:Float, endHalfSpan:Float, durationMs:Long) = false
    override fun globalBack() = pressKeyCode(4)
    override fun globalHome() = pressKeyCode(3)
    override fun globalRecents() = pressKeyCode(187)
    override fun globalNotifications() = pressKeyCode(83)
    override fun pressKeyCode(keyCode:Int) = request("K $keyCode")
    override fun pressEnter() = if (pressKeyCode(66)) "keyboard" else InputStatus.UNHANDLED
    override fun backspace() = if (pressKeyCode(67)) "keyboard" else InputStatus.UNHANDLED
    override fun typeText(text:String): String {
        val start = inputEpoch
        val codes = MousePolicy.textCodes(text) ?: return InputStatus.UNHANDLED
        return if (codes.all { start == inputEpoch && request("T $it") }) "keyboard" else InputStatus.UNHANDLED
    }

    companion object {
        private val clock = Executors.newSingleThreadScheduledExecutor()
        private val stateLock = Any()
        private val linked = MutableStateFlow(false)
        val changes = linked.asStateFlow()
        private var generation = 0L
        @Volatile private var current: LocalInput? = null
        val instance: LocalInput? get() = current?.takeIf { it.available }
        fun disconnect() = synchronized(stateLock) {
            generation++
            current?.close()
            linked.value = false
        }

        internal fun attachShizuku(remote: IMouse, release: () -> Unit): LocalInput? =
            synchronized(stateLock) {
                if (!ControlInput.advanced || instance != null || !remote.asBinder().isBinderAlive) return null
                generation++
                val client = LocalInput(true, remote, remote::request, release)
                current = client
                linked.value = true
                client
            }

        internal fun drop(client: LocalInput) = synchronized(stateLock) {
            if (current === client) client.close()
        }

        // Only connect to loopback, including when mDNS reports a LAN address.
        @Synchronized fun pair(port:Int, code:String) {
            require(port in 1024..65535 && code.matches(Regex("[0-9]{6}"))) { "检查配对端口与六位配对码" }
            check(ThisPhone().pair("127.0.0.1",port,code))
        }
        private fun discover(ctx: Context, type: String = AdbMdns.SERVICE_TYPE_TLS_CONNECT): Int {
            val latch=CountDownLatch(1)
            var port=0
            val mdns=AdbMdns(ctx,type) { host,p ->
                if (host != null && p in 1024..65535) { port=p; latch.countDown() }
            }
            try {
                mdns.start()
                check(latch.await(4500,TimeUnit.MILLISECONDS)) { "未发现本机，请填写无线调试主页上的连接端口" }
            } finally { runCatching { mdns.stop() } }
            return port
        }
        fun pairFromNotification(ctx:Context, value:String) {
            val parts=value.trim().split(Regex("[ :，,]+"))
            val code=parts.last()
            require(code.matches(Regex("[0-9]{6}")))
            val port=when(parts.size) {
                1 -> discover(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING)
                2 -> parts.first().toInt()
                else -> error("格式错误")
            }
            pair(port,code)
        }
        @Synchronized fun connect(ctx:Context, manualPort:Int?) {
            if (instance != null) return
            val ticket = synchronized(stateLock) { ++generation }
            val port=manualPort ?: discover(ctx)
            require(port in 1024..65535) { "连接端口有误" }
            val adb=ThisPhone()
            val next = try {
                check(adb.connect("127.0.0.1",port)) { "连接失败，请检查是否配对" }
                val path=ctx.applicationInfo.sourceDir
                check(path.startsWith("/") && !path.contains("'"))
                val pkg = ctx.packageName
                check(pkg.matches(Regex("[a-zA-Z0-9._]+")))
                val handoff = UUID.randomUUID().toString()
                val slot = LocalBinderHandoff.open(handoff)
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                    listener.soTimeout = 4000
                    // Give the helper its own session so closing the launch terminal doesn't close the input link.
                    val cmd = "CLASSPATH='$path' setsid app_process /system/bin com.skyphone.overlay.input.MouseAgent " +
                        "${listener.localPort} '$pkg' ${ctx.applicationInfo.uid} '$handoff' </dev/null 2>/dev/null & wait"
                    val launch = adb.openStream("exec:$cmd")
                    val timeout = clock.schedule({ runCatching { launch.close() } }, 7, TimeUnit.SECONDS)
                    try {
                        val proofs = launch.openInputStream().bufferedReader(Charsets.US_ASCII)
                            .lineSequence().take(12).firstOrNull { it.matches(Regex("SD2 [a-f0-9-]{36} [a-f0-9-]{36}")) }
                            ?.split(' ') ?: error("系统未启动本机键鼠服务")
                        val link = listener.accept()
                        try {
                            link.soTimeout = 3000
                            link.tcpNoDelay = true
                            val proof = ByteArray(36)
                            DataInputStream(link.getInputStream()).readFully(proof)
                            check(MessageDigest.isEqual(proof, proofs[1].toByteArray(Charsets.US_ASCII))) {
                                "无法确认本机键鼠服务身份"
                            }
                            link.getOutputStream().write(proofs[2].toByteArray(Charsets.US_ASCII))
                            val paired = PairedLink(link)
                            val remote = slot.await(500)
                            LocalInput(false, remote, paired::request, paired::close)
                        } catch (e: Throwable) {
                            link.close()
                            throw e
                        }
                    } finally {
                        LocalBinderHandoff.clear(slot)
                        timeout.cancel(false)
                        runCatching { launch.close() }
                    }
                }
            } finally {
                runCatching { adb.disconnect() }
            }
            // Wait for Android to finish closing the launch shell before signalling readiness.
            android.os.SystemClock.sleep(1250)
            synchronized(stateLock) {
                if (ticket != generation || !ControlInput.advanced) {
                    next.close()
                    error("已取消激活")
                }
                current=next
            }
            if (!next.request("PING")) {
                next.close()
                error("键鼠服务未能独立运行")
            }
            synchronized(stateLock) {
                check(next === instance) { "已取消激活" }
                next.heartbeat = clock.scheduleWithFixedDelay({
                    if (!next.request("PING")) next.close()
                }, 5, 5, TimeUnit.SECONDS)
                linked.value = true
            }
        }
    }
}
