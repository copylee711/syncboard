package app.syncboard.daemon

import android.util.Base64
import android.util.Log
import app.syncboard.proto.CHUNK_SIZE
import app.syncboard.proto.Crypto
import app.syncboard.proto.Ecdh
import app.syncboard.proto.Message
import app.syncboard.proto.RecordCipher
import app.syncboard.proto.SecureReader
import app.syncboard.proto.SecureWriter
import app.syncboard.proto.readPlain
import app.syncboard.proto.toHex
import app.syncboard.proto.writeChunk
import app.syncboard.proto.writePlain
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phone side of docs/protocol.md: keeps a connection to every paired PC, syncs the
 * clipboard both ways and moves files. Reports state changes through [emit].
 */
class Engine(
    private val config: Config,
    private val bridge: ClipboardBridge,
    private val downloadDir: File,
    private val emit: (JSONObject) -> Unit,
) {
    private val io = Executors.newCachedThreadPool()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var trim: java.util.concurrent.ScheduledFuture<*>? = null

    /**
     * Gives memory back once a burst of work (transfers, image conversions) is over: chunk
     * buffers are garbage the GC only frees, and the heap stays grown until it is trimmed.
     */
    fun trimSoon() {
        trim?.cancel(false)
        trim = timer.schedule({
            System.gc()
            runCatching {
                val vm = Class.forName("dalvik.system.VMRuntime")
                vm.getMethod("trimHeap").invoke(vm.getMethod("getRuntime").invoke(null))
            }
        }, 5, TimeUnit.SECONDS)
    }
    private val sessions = ConcurrentHashMap<String, Session>()
    private val loops = ConcurrentHashMap<String, ConnLoop>()
    private val waiters = ConcurrentHashMap<String, Waiter>()
    private val seen = ArrayDeque<String>()

    private val media = MediaWatcher(bridge.resolver) { f, uri, mime ->
        val png = ClipboardBridge.toPng(f.readBytes(), MAX_IMAGE) ?: return@MediaWatcher
        // Paste on the phone too (our own clip is not re-sent). The image's MediaStore URI
        // works without the app running; when inotify saw it first it may take a moment
        // to be indexed.
        val known = uri?.let { it to (mime ?: "image/png") } ?: (0 until 5).firstNotNullOfOrNull { i ->
            if (i > 0) Thread.sleep(300)
            bridge.mediaUriOf(f.path)
        }
        if (known != null) bridge.setMediaImage(known.first, known.second) else bridge.setImage(png)
        // Paused, or images not synced: it stays on the phone.
        if (config.settings.paused || !config.settings.syncImages) return@MediaWatcher
        val n = pushImage(png)
        Log.i(TAG, "new image copied (${png.size} bytes, $n PC(s))")
        trimSoon()
    }

    /**
     * New text messages: with 新短信提醒 the whole message goes to the PCs; otherwise only
     * a verification code does (短信验证码同步), never the text around it.
     */
    private val sms = SmsWatcher(bridge.resolver) { address, body ->
        val s = config.settings
        val found = SmsCode.find(body)
        val m = if (s.syncSms && firstTime("text:" + body.take(60))) {
            // The code goes with it; mark it sent so the messaging app's notification doesn't repeat it.
            found?.let { firstTime("code:" + it.code) }
            Message.of("t" to "sms.new", "from" to address, "body" to body.take(4000),
                "code" to found?.code, "source" to found?.source, "ts" to System.currentTimeMillis())
        } else if (s.syncSmsCodes && found != null && firstTime("code:" + found.code)) {
            Message.of("t" to "sms.code", "code" to found.code, "source" to found.source, "ts" to System.currentTimeMillis())
        } else return@SmsWatcher
        Log.i(TAG, "SMS ${m.kind} to ${sessions.size} PC(s)")
        broadcast { it.writer.write(m) }
    }

    /** Codes and texts sent lately: a normal SMS shows up both in the inbox and as a notification. */
    private val recentSent = ArrayDeque<Pair<Long, String>>()

    private fun firstTime(key: String): Boolean = synchronized(recentSent) {
        val now = System.currentTimeMillis()
        while (recentSent.isNotEmpty() && now - recentSent.first().first > 120_000) recentSent.removeFirst()
        if (recentSent.any { it.second == key }) return false
        recentSent.addLast(now to key)
        true
    }

    /** The default SMS app, whose notifications carry 5G messages (RCS) that aren't in the SMS database. */
    private val smsApps: Set<String> by lazy {
        val holders = runCatching {
            ProcessBuilder("cmd", "role", "get-role-holders", "android.app.role.SMS").start().inputStream.bufferedReader().readText()
        }.getOrDefault("").split(Regex("""[\s;,]+""")).filter { it.contains('.') }
        (holders + listOf("com.android.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging")).toSet()
    }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = ShellContext.init().packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    }.getOrDefault(pkg)

    /** A notification from [app.syncboard.ipc.NotifListener]. */
    fun onNotification(o: JSONObject) {
        val s = config.settings
        val pkg = o.optString("pkg")
        DaemonLog.i("notification from $pkg (sync ${if (s.syncNotifications) "on" else "off"}, ${sessions.size} PC(s))")
        if (!s.syncNotifications) return
        val title = o.optString("title")
        val text = o.optString("text")
        // The messaging app may post from a helper package (vivo: com.android.mms.service).
        if (smsApps.any { pkg == it || pkg.startsWith("$it.") }) {
            val found = SmsCode.find("$title $text")
            if (found != null && s.syncSmsCodes) {
                if (firstTime("code:" + found.code)) {
                    broadcast { it.writer.write(Message.of("t" to "sms.code", "code" to found.code,
                        "source" to (found.source ?: title.ifBlank { null }), "ts" to System.currentTimeMillis())) }
                    DaemonLog.i("code from a messaging notification sent to ${sessions.size} PC(s)")
                }
                return
            }
            if (s.syncSms) {
                // Ordinary texts come from the SMS database (polled every few seconds); what
                // is still unseen after that is a 5G message, which only its notification carries.
                timer.schedule({
                    if (firstTime("text:" + text.take(60))) {
                        broadcast { it.writer.write(Message.of("t" to "sms.new", "from" to title, "body" to text.take(4000),
                            "ts" to System.currentTimeMillis())) }
                    }
                }, 5, TimeUnit.SECONDS)
                return
            }
        }
        if (!firstTime("n:$pkg:$title:$text")) return
        val m = Message.of("t" to "notif", "pkg" to pkg, "app" to appLabel(pkg), "title" to title, "text" to text,
            "ts" to o.optLong("ts", System.currentTimeMillis()))
        broadcast { it.writer.write(m) }
    }

    private val LISTENER = "app.syncboard/app.syncboard.ipc.NotifListener"

    /** Whether the app's listener says it is connected (see [onListenerState]). */
    @Volatile private var listenerBound = false

    fun onListenerState(bound: Boolean) {
        listenerBound = bound
        DaemonLog.i("notification listener ${if (bound) "connected" else "disconnected"}")
    }

    /** Grants (or takes back) the app's notification access; shell may do that. */
    private fun applyNotifSetting() = Thread {
        if (config.settings.syncNotifications) ensureListener(force = true) else {
            listenerBound = false
            DaemonLog.i("notification listener disallow_listener ${notificationCmd("disallow_listener")}")
        }
    }.start()

    private fun notificationCmd(verb: String): String = runCatching {
        ProcessBuilder("cmd", "notification", verb, LISTENER).redirectErrorStream(true).start()
            .inputStream.bufferedReader().readText().trim().ifEmpty { "ok" }
    }.getOrElse { it.toString() }

    /**
     * Android only delivers notifications to an app's listener service, and some ROMs (vivo)
     * bind it only while the app's process runs, never starting the process themselves.
     * When it isn't connected, start the app's process (touching its content provider does
     * that, even where background starts are blocked) and grant access again so the system
     * binds it. Checked once a minute; nothing is spawned while it is connected.
     */
    private fun ensureListener(force: Boolean = false) {
        if (!config.settings.syncNotifications) return
        if (!appRunning()) listenerBound = false
        if (listenerBound && !force) return
        runCatching { bridge.resolver.call(android.net.Uri.parse("content://app.syncboard.clip"), "wake", null, null) }
        Thread.sleep(500)
        DaemonLog.i("notification listener allow_listener ${notificationCmd("allow_listener")}")
    }

    private fun appRunning(): Boolean = File("/proc").listFiles()?.any { d ->
        d.name.firstOrNull()?.isDigit() == true &&
            runCatching { File(d, "cmdline").readText().substringBefore('\u0000') == "app.syncboard" }.getOrDefault(false)
    } ?: true

    private fun applySmsSetting() = sms.setEnabled(config.settings.syncSmsCodes || config.settings.syncSms)

    private fun applyMediaSettings() = with(config.settings) {
        media.configure(MediaWatcher.Targets(copyScreenshots, copyCameraPhotos, copyFolders.toList()))
    }

    /** Hash of the clipboard content both sides agree on (echo suppression). */
    @Volatile private var lastHash = ""

    fun start() {
        config.pcs.forEach { ensureLoop(it.id) }
        bridge.listen { io.execute { onLocalChange() } }
        applyToastSetting()
        applyMediaSettings()
        applySmsSetting()
        applyNotifSetting()
        timer.scheduleWithFixedDelay({ runCatching { ensureListener() } }, 60, 60, TimeUnit.SECONDS)
        timer.scheduleWithFixedDelay({
            sessions.values.forEach { s -> io.execute { runCatching { s.writer.write(Message.of("t" to "ping")) } } }
        }, 30, 30, TimeUnit.SECONDS)
    }

    // ---- status / control (called from IPC) ----

    fun status(): JSONObject {
        val pcs = JSONArray()
        synchronized(config) {
            config.pcs.forEach { pc ->
                val s = sessions[pc.id]
                pcs.put(JSONObject().put("id", pc.id).put("name", pc.name).put("hosts", JSONArray(pc.hosts))
                    .put("connected", s != null).put("addr", s?.addr ?: JSONObject.NULL)
                    .put("state", if (s != null) "connected" else loops[pc.id]?.state ?: "idle"))
            }
        }
        return JSONObject().put("event", "status").put("deviceId", config.deviceId).put("name", config.name)
            .put("pcs", pcs).put("settings", config.settings.toJson()).put("clients", clients())
            .put("relay", relayStatus())
    }

    // ---- online relay (protocol §13) ----

    /** "signedOut" after the relay refused our login; cleared by signing in again. */
    @Volatile private var relayProblem = ""
    @Volatile private var relayLogin: JSONObject? = null
    @Volatile private var relayLoginGen = 0

    private fun relayStatus(): JSONObject = synchronized(config) {
        JSONObject().put("loggedIn", config.relayToken != null).put("user", config.relayUser ?: "")
            .put("problem", relayProblem).put("login", relayLogin ?: JSONObject.NULL)
    }

    /**
     * Starts a browser login to copylee.cn (device code): emits {"event":"relayLogin","code","url"}
     * for the app to open, then polls until the user confirms there.
     */
    fun relayLoginStart() = io.execute {
        val gen = ++relayLoginGen
        try {
            val (st, body) = Relay.request("POST", "/v1/login/start", null,
                JSONObject().put("name", config.name).put("platform", "android"))
            if (st != 200) throw IOException(body.optString("detail").ifEmpty { "无法开始登录（$st）" })
            val url = body.getString("url")
            if (!url.startsWith("https://")) throw IOException("登录地址无效")
            relayLogin = JSONObject().put("code", body.getString("user_code")).put("url", url)
            emit(JSONObject().put("event", "relayLogin").put("code", body.getString("user_code")).put("url", url))
            pushStatus()
            val interval = body.optLong("interval", 3).coerceIn(1, 10) * 1000
            val deadline = System.currentTimeMillis() + body.optLong("expires_in", 600).coerceAtMost(1800) * 1000
            var failures = 0
            while (gen == relayLoginGen) {
                Thread.sleep(interval)
                if (gen != relayLoginGen) return@execute
                if (System.currentTimeMillis() > deadline) throw IOException("登录已超时，请重新登录")
                val (code, r) = try {
                    Relay.request("POST", "/v1/login/poll", null, JSONObject().put("device_code", body.getString("device_code")))
                } catch (e: IOException) {
                    if (++failures > 20) throw e
                    continue
                }
                when (code) {
                    202 -> {}
                    200 -> {
                        val user = r.optJSONObject("user")
                        val name = user?.optString("name").orEmpty()
                        val email = user?.optString("email").orEmpty()
                        synchronized(config) {
                            config.relayToken = r.getString("token")
                            config.relayUser = if (name.isEmpty()) email else "$name · $email"
                        }
                        config.save()
                        relayProblem = ""
                        relayLogin = null
                        relayRetryAt.clear()
                        emit(JSONObject().put("event", "relayLoggedIn").put("user", config.relayUser))
                        pushStatus()
                        reconnect()
                        return@execute
                    }
                    else -> throw IOException(r.optString("detail").ifEmpty { "登录失败（$code）" })
                }
            }
        } catch (e: Exception) {
            if (gen != relayLoginGen) return@execute
            Log.w(TAG, "relay login: $e")
            relayLogin = null
            emit(JSONObject().put("event", "relayLoginFailed").put("reason", e.message ?: "登录失败"))
            pushStatus()
        }
    }

    fun relayLoginCancel() {
        relayLoginGen++
        relayLogin = null
        pushStatus()
    }

    fun relayLogout() {
        val token = synchronized(config) {
            config.relayToken.also { config.relayToken = null; config.relayUser = null }
        }
        config.save()
        relayProblem = ""
        // Relayed sessions end; LAN ones stay.
        sessions.values.filter { it.addr == Relay.SHOWN }.forEach { it.close() }
        pushStatus()
        if (token != null) io.execute { runCatching { Relay.request("POST", "/v1/logout", token, null) } }
    }

    private fun pushStatus() = emit(status())

    /**
     * What the app needs to wake a PC after a reboot, when this daemon is gone:
     * device id, and each PC's addresses and key (see protocol §6).
     */
    fun wakeInfo(): JSONObject = synchronized(config) {
        JSONObject().put("event", "wakeInfo").put("deviceId", config.deviceId)
            .put("pcs", JSONArray(config.pcs.map { it.toJson() }))
    }

    fun updateSettings(o: JSONObject) {
        val before = config.settings.hideAccessToast
        val smsBefore = config.settings.syncSmsCodes to config.settings.syncSms
        val notifBefore = config.settings.syncNotifications
        config.settings.update(o)
        config.save()
        if (before != config.settings.hideAccessToast) applyToastSetting()
        applyMediaSettings()
        if (smsBefore != (config.settings.syncSmsCodes to config.settings.syncSms)) applySmsSetting()
        if (notifBefore != config.settings.syncNotifications) applyNotifSetting()
        if (!config.settings.relayEnabled) sessions.values.filter { it.addr == Relay.SHOWN }.forEach { it.close() }
        else relayRetryAt.clear()
        pushStatus()
    }

    private fun disableDevOptionsSoon() = Thread {
        // Let the PC finish with adb first; the daemon itself doesn't need it.
        Thread.sleep(3000)
        Log.i(TAG, "paired over adb, switching developer options off")
        // On vivo also hide the entry again (vivo_development_show), as before the build-number
        // taps; the app can still switch them on for a restart.
        val keys = listOf("adb_wifi_enabled", "development_settings_enabled") +
            if (android.os.Build.MANUFACTURER.equals("vivo", ignoreCase = true)) listOf("vivo_development_show") else emptyList()
        // Some ROMs (HyperOS) refuse these even to shell: check, and say so (issue #1).
        val failed = keys.filter { key ->
            runCatching { ProcessBuilder("settings", "put", "global", key, "0").redirectErrorStream(true).start().waitFor() }
            val now = runCatching {
                ProcessBuilder("settings", "get", "global", key).start().inputStream.bufferedReader().readText().trim()
            }.getOrDefault("")
            now != "0" && now != "null" && key != "vivo_development_show"
        }
        if (failed.isEmpty()) {
            Log.i(TAG, "developer options switched off")
            emit(JSONObject().put("event", "devOptionsOff").put("ok", true))
        } else {
            Log.w(TAG, "could not switch off $failed")
            emit(JSONObject().put("event", "devOptionsOff").put("ok", false))
            val m = Message.of("t" to "notif", "pkg" to Main.PACKAGE, "app" to "SyncBoard", "title" to "未能自动关闭调试",
                "text" to "这台手机不允许 SyncBoard 关闭开发者选项/无线调试，请在手机设置里手动关闭。手机服务不受影响。",
                "ts" to System.currentTimeMillis())
            broadcast { it.writer.write(m) }
        }
    }.start()

    fun unpair(id: String) {
        loops.remove(id)?.shutdown()
        sessions.remove(id)?.let { s ->
            // Lets the PC forget this phone too (ignored when the PC removed us first).
            runCatching { s.writer.write(Message.of("t" to "unpaired")) }
            s.close()
        }
        config.remove(id)
        pushStatus()
    }

    /** Opens an http(s) link on the PCs (share sheet 在电脑上打开). Returns how many got it. */
    fun openOnPc(url: String): Int {
        val n = sessions.size
        broadcast { it.writer.write(Message.of("t" to "open.url", "url" to url)) }
        return n
    }

    /** Re-try connections now (e.g. the UI was opened or the network changed). */
    fun reconnect() = loops.values.forEach { it.wake() }

    private fun applyToastSetting() {
        val cmd = if (config.settings.hideAccessToast) {
            arrayOf("settings", "put", "secure", "clipboard_show_access_notifications", "0")
        } else {
            arrayOf("settings", "delete", "secure", "clipboard_show_access_notifications")
        }
        runCatching { ProcessBuilder(*cmd).start().waitFor() }
    }

    // ---- clipboard ----

    private fun onLocalChange() {
        val s = config.settings
        if (s.paused) return
        val clip = runCatching { bridge.readIfNew(MAX_IMAGE) }
            .onFailure { Log.w(TAG, "reading the clipboard failed", it) }
            .getOrNull() ?: return
        if (clip.hash == lastHash) return
        lastHash = clip.hash
        when (clip) {
            is Clip.Text -> if (s.syncText && clip.text.length <= MAX_TEXT) broadcast {
                it.writer.write(Message.of("t" to "clip.text", "id" to Crypto.randomId(), "hash" to clip.hash,
                    body = clip.text.toByteArray()))
            }
            is Clip.Image -> if (s.syncImages) broadcast { sendImage(it, clip) }
        }
    }

    private fun broadcast(action: (Session) -> Unit) {
        sessions.values.forEach { s ->
            io.execute {
                runCatching { action(s) }.onFailure {
                    Log.w(TAG, "sending to ${s.pc.name} failed", it)
                    s.close()
                }
            }
        }
    }

    /**
     * Puts an image on the PCs' clipboards because the user asked to (share sheet), so it
     * ignores the pause and image-sync settings. Returns how many PCs it was sent to.
     */
    fun pushImage(png: ByteArray): Int {
        val clip = Clip.Image(png)
        lastHash = clip.hash
        val n = sessions.size
        broadcast { sendImage(it, clip) }
        Log.i(TAG, "pushed image (${png.size} bytes) to $n PC(s)")
        return n
    }

    private fun sendImage(s: Session, clip: Clip.Image) {
        val id = Crypto.randomId()
        s.writer.write(Message.of("t" to "clip.image", "id" to id, "hash" to clip.hash, "mime" to "image/png",
            "size" to clip.png.size))
        var seq = 0
        var off = 0
        while (off < clip.png.size) {
            val end = minOf(off + CHUNK_SIZE, clip.png.size)
            s.writer.write(Message.of("t" to "chunk", "id" to id, "seq" to seq++, body = clip.png.copyOfRange(off, end)))
            off = end
        }
        s.writer.write(Message.of("t" to "end", "id" to id, "sha256" to clip.hash))
    }

    private fun applyRemote(clip: Clip) {
        val s = config.settings
        if (s.paused) return
        when (clip) {
            is Clip.Text -> if (!s.syncText) return
            is Clip.Image -> if (!s.syncImages) return
        }
        lastHash = clip.hash
        when (clip) {
            is Clip.Text -> bridge.setText(clip.text)
            is Clip.Image -> bridge.setImage(clip.png)
        }
    }

    // ---- pairing ----

    /**
     * [viaAdb]: a PC started us over adb to pair. Once paired, developer options can go
     * off again (see [Settings.autoDisableDevOptions]); not when the pairing went through
     * the USB cable's reverse tunnel, which needs adb to stay up.
     */
    fun pairQr(uri: String, viaAdb: Boolean = false) = io.execute {
        try {
            val q = android.net.Uri.parse(uri)
            val hosts = q.getQueryParameter("h").orEmpty().split(',').filter { it.isNotBlank() }
            val port = q.getQueryParameter("p")?.toIntOrNull() ?: Config.PORT
            val token = Base64.decode(q.getQueryParameter("t").orEmpty(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (hosts.isEmpty() || token.size != 32) throw IOException("无效的二维码")
            var lastErr: Exception? = null
            for (host in hosts) {
                try {
                    pairWith(host, port, "qr", token, hosts)
                    if (viaAdb && host != "127.0.0.1" && config.settings.autoDisableDevOptions) disableDevOptionsSoon()
                    return@execute
                } catch (e: PairRejected) {
                    throw e
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            throw IOException("无法连接电脑（${hosts.joinToString()}）: ${lastErr?.message}")
        } catch (e: Exception) {
            emit(JSONObject().put("event", "pairFailed").put("reason", e.message ?: e.toString()))
        }
    }

    fun pairCode(host: String, port: Int) = io.execute {
        try {
            pairWith(host, port, "code", null, listOf(host))
        } catch (e: Exception) {
            emit(JSONObject().put("event", "pairFailed").put("reason", e.message ?: e.toString()))
        }
    }

    private class PairRejected(msg: String) : IOException(msg)

    private fun pairWith(host: String, port: Int, mode: String, token: ByteArray?, allHosts: List<String>) {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), 4000)
            sock.soTimeout = if (mode == "code") 130_000 else 15_000
            val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            val ecdh = Ecdh()
            val nonceC = Crypto.random(32)
            writePlain(out, JSONObject().put("t", "pair").put("v", 1).put("mode", mode)
                .put("id", config.deviceId).put("name", config.name).put("platform", "android")
                .put("pub", b64(ecdh.public)).put("nonce", b64(nonceC)))
            val resp = readPlain(input)
            val pubS = unb64(resp.getString("pub"))
            val nonceS = unb64(resp.getString("nonce"))
            val shared = ecdh.agree(pubS)
            val th = Crypto.transcript(ecdh.public, pubS, nonceC, nonceS)
            val pcName = resp.optString("name", "PC")
            if (token != null) {
                writePlain(out, JSONObject().put("t", "pair_proof").put("mac", b64(Crypto.hmac(token, "client".toByteArray(), th))))
            } else {
                emit(JSONObject().put("event", "pairCode").put("code", Crypto.pairingCode(th)).put("pc", pcName))
            }
            val ok = readPlain(input)
            if (ok.optString("t") != "pair_ok") throw PairRejected("电脑拒绝了配对")
            if (token != null) {
                val mac = unb64(ok.optString("mac"))
                if (!Crypto.ctEq(mac, Crypto.hmac(token, "server".toByteArray(), th))) throw PairRejected("电脑身份校验失败")
            }
            val hosts = (listOf(host) + allHosts).distinct().toMutableList()
            val pc = Pc(resp.getString("id"), pcName, Crypto.derivePsk(shared, token, th), hosts, port)
            config.upsert(pc)
            emit(JSONObject().put("event", "paired").put("id", pc.id).put("name", pc.name))
            loops.remove(pc.id)?.shutdown()
            ensureLoop(pc.id)
            pushStatus()
        }
    }

    // ---- connections ----

    private fun ensureLoop(id: String) {
        loops.computeIfAbsent(id) { ConnLoop(id).also { it.start() } }
    }

    private inner class ConnLoop(val pcId: String) : Thread("conn-$pcId") {
        @Volatile var running = true
        @Volatile var state = "connecting"
        private val lock = Object()

        fun shutdown() {
            running = false
            wake()
        }

        fun wake() = synchronized(lock) { lock.notifyAll() }

        override fun run() {
            var backoff = 1_000L
            while (running) {
                val pc = config.pc(pcId) ?: break
                var connected = false
                var wrongPc = false
                var refused = false
                for (host in pc.hosts.toList()) {
                    if (!running) break
                    try {
                        val s = connect(pc, host)
                        connected = true
                        state = "connected"
                        backoff = 1_000L
                        s.readLoop()
                    } catch (e: UnknownDevice) {
                        state = "rejected"
                        refused = true
                        pushStatus()
                        break
                    } catch (e: KeyMismatch) {
                        Log.w(TAG, "${pc.name}: pairing keys differ")
                        state = "keyMismatch"
                        refused = true
                        pushStatus()
                        break
                    } catch (e: WrongPc) {
                        // Another PC (or this one after a reset) now answers at this address.
                        Log.w(TAG, "$host: ${e.message}")
                        wrongPc = true
                    } catch (e: Exception) {
                        Log.d(TAG, "connect $host: $e")
                    }
                    if (connected) break
                }
                if (!running) break
                if (!connected && !refused) {
                    // Maybe the PC changed address; ask the LAN. (Not when it answered and
                    // refused us: it would be found at the same address and retried at once.)
                    discover(1200).firstOrNull { it.optString("id") == pcId }?.let { d ->
                        synchronized(config) { pc.rememberHost(d.getString("addr")) }
                        config.save()
                        backoff = 0
                    }
                    // Nowhere answers as this PC, but its address does with another id.
                    if (backoff != 0L && wrongPc) state = "rejected"
                    if (backoff != 0L && !wrongPc && running) {
                        try {
                            val s = connectRelay(pc)
                            if (s != null) {
                                connected = true
                                state = "connected"
                                backoff = 1_000L
                                s.watchLan()
                                s.readLoop()
                            }
                        } catch (e: UnknownDevice) {
                            state = "rejected"
                        } catch (e: KeyMismatch) {
                            state = "keyMismatch"
                        } catch (e: Exception) {
                            Log.d(TAG, "relay ${pc.name}: $e")
                        }
                    }
                }
                val stuck = state == "rejected" || state == "keyMismatch"
                if (!stuck) state = "connecting"
                pushStatus()
                if (backoff > 0) synchronized(lock) { lock.wait(backoff) }
                backoff = if (stuck) 60_000L else (backoff * 2).coerceIn(1_000L, 30_000L)
            }
            state = "idle"
        }
    }

    private class UnknownDevice : IOException("PC no longer knows this device")

    /** The PC at this address has a different device id than the one we paired with. */
    private class WrongPc(id: String) : IOException("answered as $id")

    /** The handshake reached the encrypted auth step but the PC's record didn't open: different psk. */
    private class KeyMismatch(cause: Throwable) : IOException("pairing key mismatch", cause)

    private fun connect(pc: Pc, host: String): Session {
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress(host, pc.port), 3000)
            sock.tcpNoDelay = true
            sock.keepAlive = true
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
        return handshake(pc, sock, host)
    }

    /** When the relay may next be tried for a PC (it said the PC is offline, or failed). */
    private val relayRetryAt = ConcurrentHashMap<String, Long>()

    /** A session through the relay, or null when the relay isn't in use (off, no login, waiting). */
    private fun connectRelay(pc: Pc): Session? {
        val token = synchronized(config) { config.relayToken } ?: return null
        if (!config.settings.relayEnabled || relayProblem.isNotEmpty()) return null
        if (System.currentTimeMillis() < (relayRetryAt[pc.id] ?: 0L)) return null
        val sock = try {
            Relay.open("/v1/connect?pc=" + java.net.URLEncoder.encode(pc.id, "UTF-8"), token)
        } catch (e: Relay.Refused) {
            when (e.status) {
                401 -> synchronized(config) {
                    // Revoked (password changed, removed on the web): ask to sign in again.
                    if (config.relayToken == token) { config.relayToken = null; config.save() }
                    relayProblem = e.detail
                }
                404 -> relayRetryAt[pc.id] = System.currentTimeMillis() + 30_000
                else -> relayRetryAt[pc.id] = System.currentTimeMillis() + 60_000
            }
            Log.d(TAG, "relay ${pc.name}: ${e.status} ${e.detail}")
            pushStatus()
            return null
        } catch (e: IOException) {
            relayRetryAt[pc.id] = System.currentTimeMillis() + 60_000
            throw e
        }
        return handshake(pc, sock, Relay.SHOWN)
    }

    /** Session handshake (§3) on a connected socket; [addr] is the LAN address or [Relay.SHOWN]. */
    private fun handshake(pc: Pc, sock: Socket, addr: String): Session {
        val host = addr
        try {
            sock.soTimeout = 15_000
            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 64 * 1024))
            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 64 * 1024))
            val nonceC = Crypto.random(32)
            writePlain(out, JSONObject().put("t", "hello").put("v", 1).put("id", config.deviceId).put("nonce", b64(nonceC)))
            val resp = readPlain(input)
            if (resp.optString("t") != "hello") {
                if (resp.optString("code") == "unknown_device") throw UnknownDevice()
                throw IOException("refused: $resp")
            }
            val pcId = resp.optString("id")
            if (pcId.isNotEmpty() && pcId != pc.id) throw WrongPc(pcId)
            val (c2s, s2c) = Crypto.sessionKeys(pc.psk, nonceC, unb64(resp.getString("nonce")))
            val reader = SecureReader(input, RecordCipher(s2c))
            val writer = SecureWriter(out, RecordCipher(c2s))
            writer.write(Message.of("t" to "auth", "name" to config.name, "platform" to "android"))
            val auth = try {
                reader.read()
            } catch (e: GeneralSecurityException) {
                // AEADBadTagException: our psk for this PC isn't the one it holds for us.
                throw KeyMismatch(e)
            }
            if (auth.kind != "auth") throw IOException("expected auth")
            sock.soTimeout = 90_000
            val s = Session(pc, sock, reader, writer, host)
            sessions.put(pc.id, s)?.close()
            if (host != Relay.SHOWN) {
                synchronized(config) { pc.rememberHost(host) }
                config.save()
            }
            pushStatus()
            return s
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
    }

    private sealed class Inbound {
        class Image(val size: Int) : Inbound() {
            val md: MessageDigest = MessageDigest.getInstance("SHA-256")
            val buf = java.io.ByteArrayOutputStream(size)
        }

        /** [quiet]: put in a folder the PC's file manager chose; the PC shows the progress. */
        class FileIn(val file: File, val name: String, val size: Long, val quiet: Boolean = false) : Inbound() {
            val md: MessageDigest = MessageDigest.getInstance("SHA-256")
            val out = FileOutputStream(file)
            var done = 0L
        }
    }

    private class Waiter {
        val latch = CountDownLatch(1)
        @Volatile var accepted = false
        @Volatile var error = ""
    }

    private inner class Session(
        val pc: Pc,
        val socket: Socket,
        val reader: SecureReader,
        val writer: SecureWriter,
        val addr: String,
    ) {
        private val inbound = HashMap<String, Inbound>()

        fun close() = runCatching { socket.close() }

        /**
         * For a relayed session: check the LAN now and then, and drop the relay once the PC
         * answers there, so the connection loop reconnects directly (faster, no relay traffic).
         */
        fun watchLan() = Thread {
            while (!socket.isClosed && sessions[pc.id] === this) {
                Thread.sleep(45_000)
                if (socket.isClosed) break
                val hosts = synchronized(config) { pc.hosts.toList() }
                val found = hosts.any { h ->
                    runCatching { Socket().use { it.connect(InetSocketAddress(h, pc.port), 1500) }; true }.getOrDefault(false)
                } || discover(800).any { it.optString("id") == pc.id }
                if (found) {
                    Log.i(TAG, "${pc.name} is on the LAN again, leaving the relay")
                    close()
                    break
                }
            }
        }.apply { isDaemon = true; name = "lan-watch-${pc.id}" }.start()

        fun readLoop() {
            try {
                while (true) handle(reader.read())
            } catch (e: Exception) {
                Log.d(TAG, "session ${pc.name} ended: $e")
            } finally {
                close()
                sessions.remove(pc.id, this)
                // Clients waiting on this PC get an answer instead of hanging.
                pullSinks.values.filter { it.pc == pc.id }.forEach { it.started.complete(lost()); it.done.complete("与电脑的连接已断开") }
                inbound.values.forEach { if (it is Inbound.FileIn) { runCatching { it.out.close() }; it.file.delete() } }
                pushStatus()
            }
        }

        private fun handle(m: Message) {
            val id = m.str("id")
            pullSinks[id]?.let { sink ->
                if (m.kind == "chunk") {
                    try {
                        sink.md.update(m.body)
                        writeChunk(sink.out, m.body, m.body.size)
                    } catch (e: IOException) {
                        // The client went away: stop the PC sending.
                        pullSinks.remove(id)
                        send(Message.of("t" to "file.cancel", "id" to id))
                        sink.done.complete("客户端已断开")
                    }
                    return
                }
                if (m.kind == "end") {
                    pullSinks.remove(id)
                    sink.done.complete(if (sink.md.digest().toHex() == m.str("sha256")) null else "校验失败")
                    return
                }
            }
            when (m.kind) {
                "ping" -> io.execute { runCatching { writer.write(Message.of("t" to "pong")) } }
                "unpaired" -> {
                    Log.i(TAG, "${pc.name} removed this phone")
                    emit(JSONObject().put("event", "unpairedByPc").put("name", pc.name))
                    io.execute { unpair(pc.id) }
                }
                "service.stop" -> {
                    Log.i(TAG, "stopped by ${pc.name}")
                    emit(JSONObject().put("event", "stopping"))
                    Thread { Thread.sleep(200); System.exit(0) }.start()
                }
                "clip.text" -> if (remember(id) && m.body.size <= MAX_TEXT) applyRemote(Clip.Text(String(m.body, Charsets.UTF_8)))
                "clip.image" -> {
                    val size = m.header.optLong("size")
                    if (remember(id) && size <= MAX_IMAGE) inbound[id] = Inbound.Image(size.toInt())
                }
                "fs" -> onFs(m)
                "file.offer" -> {
                    val name = sanitize(m.str("name"))
                    val size = m.header.optLong("size")
                    // From the PC's file manager, into a folder the user picked there.
                    if (m.header.has("dir")) {
                        try {
                            val dir = FileOps.checked(m.str("dir"))
                            if (!dir.isDirectory) throw IOException("no such folder")
                            inbound[id] = Inbound.FileIn(uniqueFile(dir, name), name, size, quiet = true)
                            send(Message.of("t" to "file.accept", "id" to id))
                        } catch (e: IOException) {
                            send(Message.of("t" to "file.reject", "id" to id))
                        }
                        return
                    }
                    if (!config.settings.autoAcceptFiles) {
                        send(Message.of("t" to "file.reject", "id" to id))
                        return
                    }
                    try {
                        downloadDir.mkdirs()
                        val f = uniqueFile(downloadDir, name)
                        inbound[id] = Inbound.FileIn(f, name, size)
                        send(Message.of("t" to "file.accept", "id" to id))
                        emitFile("fileProgress", id, name, 0, size, true)
                    } catch (e: IOException) {
                        send(Message.of("t" to "file.reject", "id" to id))
                    }
                }
                // Replies to requests a client (TwinFile) made through this session.
                "fs.res" -> {
                    val rid = m.str("rid")
                    pullSinks[rid]?.let { sink ->
                        if (!m.header.optBoolean("ok")) pullSinks.remove(rid)
                        sink.started.complete(m)
                    } ?: fsWaiting.remove(rid)?.complete(m)
                }
                "file.done", "file.failed" -> pushWaiting.remove(id)?.complete(m)
                "chunk" -> when (val ib = inbound[id]) {
                    is Inbound.Image -> {
                        ib.md.update(m.body)
                        ib.buf.write(m.body)
                        if (ib.buf.size() > ib.size) inbound.remove(id)
                    }
                    is Inbound.FileIn -> {
                        ib.md.update(m.body)
                        ib.out.write(m.body)
                        val before = ib.done * 50 / maxOf(ib.size, 1)
                        ib.done += m.body.size
                        if (!ib.quiet && ib.done * 50 / maxOf(ib.size, 1) != before) emitFile("fileProgress", id, ib.name, ib.done, ib.size, true)
                    }
                    null -> {}
                }
                "end" -> {
                    val want = m.str("sha256")
                    when (val ib = inbound.remove(id)) {
                        is Inbound.Image -> if (ib.md.digest().toHex() == want) applyRemote(Clip.Image(ib.buf.toByteArray()))
                        is Inbound.FileIn -> {
                            ib.out.close()
                            trimSoon()
                            if (ib.md.digest().toHex() == want) {
                                if (!ib.quiet) emit(JSONObject().put("event", "fileDone").put("id", id).put("name", ib.name)
                                    .put("path", ib.file.path).put("incoming", true))
                            } else {
                                ib.file.delete()
                                emitFailed(id, ib.name, "校验失败")
                            }
                        }
                        null -> {}
                    }
                }
                "file.cancel" -> {
                    (inbound.remove(id) as? Inbound.FileIn)?.let {
                        it.out.close()
                        it.file.delete()
                        if (!it.quiet) emitFailed(id, it.name, "对方已取消")
                    }
                    if (id in pulling) cancelled += id
                    pullSinks.remove(id)?.done?.complete("电脑已取消")
                }
                "file.accept", "file.reject" -> waiters[id]?.let {
                    it.accepted = m.kind == "file.accept"
                    it.error = m.str("error")
                    it.latch.countDown()
                }
            }
        }

        fun send(m: Message) = io.execute { runCatching { writer.write(m) }.onFailure { close() } }

        /** A file-manager request from the PC (protocol §8). */
        private fun onFs(m: Message) {
            val rid = m.str("rid")
            if (m.str("op") == "pull") {
                io.execute { pull(rid, m.str("path")) }
                return
            }
            fsPool.execute {
                val reply = try {
                    if (DeviceOps.handles(m.str("op"))) {
                        Message(DeviceOps.run(m.header, ShellContext.init()).put("t", "fs.res").put("rid", rid))
                    } else {
                        FileOps.run(m.header).let { r -> Message(r.header.put("t", "fs.res").put("rid", rid), r.body) }
                    }
                } catch (e: Exception) {
                    if (e !is FileOps.OpError) Log.w(TAG, "fs ${m.str("op")} failed", e)
                    Message.of("t" to "fs.res", "rid" to rid, "ok" to false, "error" to (e.message ?: e.toString()))
                }
                runCatching { writer.write(reply) }.onFailure { close() }
            }
        }

        /** Streams a phone file to the PC: `fs.res` with its size, then `chunk`s and `end` under the same id. */
        private fun pull(id: String, path: String) {
            pulling += id
            try {
                val f = FileOps.checked(path)
                if (!f.isFile) throw FileOps.OpError("文件不存在")
                val size = f.length()
                writer.write(Message.of("t" to "fs.res", "rid" to id, "ok" to true, "size" to size, "name" to f.name))
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(CHUNK_SIZE)
                var seq = 0
                f.inputStream().use { input ->
                    while (true) {
                        if (id in cancelled) {
                            writer.write(Message.of("t" to "file.cancel", "id" to id))
                            return
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        md.update(buf, 0, n)
                        writer.write(Message.of("t" to "chunk", "id" to id, "seq" to seq++, body = buf.copyOf(n)))
                    }
                }
                writer.write(Message.of("t" to "end", "id" to id, "sha256" to md.digest().toHex()))
            } catch (e: Exception) {
                runCatching { writer.write(Message.of("t" to "fs.res", "rid" to id, "ok" to false, "error" to (e.message ?: e.toString()))) }
            } finally {
                pulling -= id
                trimSoon()
                cancelled -= id
            }
        }
    }

    /** File-manager ops other than transfers; a few at a time (thumbnails decode images). */
    private val fsPool = Executors.newFixedThreadPool(3)
    private val pulling: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ---- files ----

    /** Streams a file to a PC (the first connected one if [pcId] is null). Blocking. */
    fun sendFile(pcId: String?, name: String, size: Long, input: InputStream): Boolean {
        val s = (pcId?.let { sessions[it] } ?: sessions.values.firstOrNull()) ?: run {
            emitFailed("", name, "电脑未连接")
            return false
        }
        val id = Crypto.randomId()
        val w = Waiter()
        waiters[id] = w
        try {
            s.writer.write(Message.of("t" to "file.offer", "id" to id, "name" to name, "size" to size))
            if (!w.latch.await(120, TimeUnit.SECONDS) || !w.accepted) {
                emitFailed(id, name, "对方未接收")
                return false
            }
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(CHUNK_SIZE)
            var done = 0L
            var seq = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                md.update(buf, 0, n)
                s.writer.write(Message.of("t" to "chunk", "id" to id, "seq" to seq++, body = buf.copyOf(n)))
                val before = done * 50 / maxOf(size, 1)
                done += n
                if (done * 50 / maxOf(size, 1) != before) emitFile("fileProgress", id, name, done, size, false)
            }
            s.writer.write(Message.of("t" to "end", "id" to id, "sha256" to md.digest().toHex()))
            emit(JSONObject().put("event", "fileDone").put("id", id).put("name", name).put("incoming", false))
            trimSoon()
            return true
        } catch (e: Exception) {
            runCatching { s.writer.write(Message.of("t" to "file.cancel", "id" to id)) }
            emitFailed(id, name, e.message ?: "发送失败")
            return false
        } finally {
            waiters.remove(id)
        }
    }

    // ---- clients browsing a PC through this phone's session (TwinFile) ----

    /** A pull a client asked for: the session's read loop writes its chunks to [out]. */
    private class PullSink(val pc: String, val out: DataOutputStream) {
        val md: MessageDigest = MessageDigest.getInstance("SHA-256")
        /** The PC's first reply: size, or an error. */
        val started = CompletableFuture<Message>()
        /** Null when every chunk arrived and the hash matched, else why not. */
        val done = CompletableFuture<String?>()
    }

    private val fsWaiting = ConcurrentHashMap<String, CompletableFuture<Message>>()
    private val pullSinks = ConcurrentHashMap<String, PullSink>()
    private val pushWaiting = ConcurrentHashMap<String, CompletableFuture<Message>>()

    /** Lets [pkg] (running as [uid]) use this daemon; the SyncBoard app asks after the user agrees. */
    fun authorize(pkg: String, uid: Int) {
        synchronized(config) {
            config.clients[pkg] = uid
            config.save()
        }
        pushStatus()
    }

    fun revoke(pkg: String) {
        synchronized(config) {
            config.clients.remove(pkg)
            config.save()
        }
        pushStatus()
    }

    fun clients(): JSONArray = synchronized(config) { JSONArray(config.clients.keys.toList()) }

    /** True when [uid] belongs to an approved app that still has that uid (not a reinstall or reuse). */
    fun isClient(uid: Int): Boolean {
        val pkgs = synchronized(config) { config.clients.filterValues { it == uid }.keys }
        if (pkgs.isEmpty()) return false
        val owned = runCatching { ShellContext.init().packageManager.getPackagesForUid(uid)?.toSet() }.getOrNull() ?: return false
        return pkgs.any { it in owned }
    }

    private fun lost() = Message.of("t" to "fs.res", "ok" to false, "error" to "与电脑的连接已断开")

    private fun session(pcId: String): Session = sessions[pcId] ?: throw IOException("电脑未连接")

    /** PCs with a live session, for a client's 电脑 list. */
    fun connectedPcs(): JSONArray = JSONArray(sessions.values.map { JSONObject().put("id", it.pc.id).put("name", it.pc.name) })

    /** One file-manager request (protocol §8.1) to [pcId]; returns the PC's `fs.res`. */
    fun pcRequest(pcId: String, req: JSONObject, timeoutMs: Long): Message {
        val s = session(pcId)
        val rid = Crypto.randomId()
        val f = CompletableFuture<Message>()
        fsWaiting[rid] = f
        try {
            s.writer.write(Message(JSONObject(req.toString()).put("t", "fs").put("rid", rid)))
            return f.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw IOException("电脑没有响应")
        } finally {
            fsWaiting.remove(rid)
        }
    }

    /**
     * Streams [path] from [pcId] to a client: a plain frame with the size (or the error), the
     * chunks, an empty chunk, then a plain frame saying whether it all arrived intact.
     */
    fun pcPull(pcId: String, path: String, out: DataOutputStream) {
        val s = session(pcId)
        val id = Crypto.randomId()
        val sink = PullSink(pcId, out)
        pullSinks[id] = sink
        try {
            s.writer.write(Message.of("t" to "fs", "rid" to id, "op" to "pull", "path" to path))
            val res = try {
                sink.started.get(30, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                lost()
            }
            if (!res.header.optBoolean("ok")) {
                writePlain(out, JSONObject().put("ok", false).put("error", res.str("error").ifEmpty { "读取失败" }))
                return
            }
            writePlain(out, JSONObject().put("ok", true).put("size", res.header.optLong("size")).put("name", res.str("name")))
            val err = sink.done.get()
            synchronized(out) { out.writeInt(0); out.flush() }
            writePlain(out, JSONObject().put("ok", err == null).put("error", err ?: ""))
        } finally {
            pullSinks.remove(id)
        }
    }

    /**
     * Pushes a client's file into folder [dir] on [pcId]: replies whether the PC accepted, then
     * reads the client's chunks (ending with an empty one) and replies with the PC's verdict.
     */
    fun pcPush(pcId: String, dir: String, name: String, size: Long, mtime: Long, input: DataInputStream, out: DataOutputStream) {
        val s = session(pcId)
        val id = Crypto.randomId()
        val w = Waiter()
        waiters[id] = w
        val finished = CompletableFuture<Message>()
        pushWaiting[id] = finished
        try {
            s.writer.write(Message.of("t" to "file.offer", "id" to id, "name" to name, "size" to size, "dir" to dir, "mtime" to mtime))
            if (!w.latch.await(60, TimeUnit.SECONDS) || !w.accepted) {
                writePlain(out, JSONObject().put("ok", false).put("error", w.error.ifEmpty { "电脑没有接收" }))
                return
            }
            writePlain(out, JSONObject().put("ok", true))
            val md = MessageDigest.getInstance("SHA-256")
            var seq = 0
            while (true) {
                val n = input.readInt()
                if (n == 0) break
                if (n < 0 || n > CHUNK_SIZE) throw IOException("bad chunk")
                val buf = ByteArray(n).also { input.readFully(it) }
                md.update(buf)
                s.writer.write(Message.of("t" to "chunk", "id" to id, "seq" to seq++, body = buf))
            }
            s.writer.write(Message.of("t" to "end", "id" to id, "sha256" to md.digest().toHex()))
            val r = try {
                finished.get(120, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                null
            }
            writePlain(out, JSONObject().put("ok", r?.kind == "file.done").put("error", r?.str("error") ?: "电脑没有确认收到"))
        } catch (e: IOException) {
            runCatching { s.writer.write(Message.of("t" to "file.cancel", "id" to id)) }
            throw e
        } finally {
            waiters.remove(id)
            pushWaiting.remove(id)
        }
    }

    private fun emitFile(event: String, id: String, name: String, done: Long, total: Long, incoming: Boolean) =
        emit(JSONObject().put("event", event).put("id", id).put("name", name).put("done", done).put("total", total)
            .put("incoming", incoming))

    private fun emitFailed(id: String, name: String, reason: String) =
        emit(JSONObject().put("event", "fileFailed").put("id", id).put("name", name).put("reason", reason))

    // ---- discovery ----

    /** Broadcasts a discovery probe and returns the PCs that answered (with "addr"). */
    fun discover(waitMs: Int): List<JSONObject> {
        val found = LinkedHashMap<String, JSONObject>()
        runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 300
                val probe = JSONObject().put("t", "discover").put("v", 1).put("id", config.deviceId).toString().toByteArray()
                broadcastAddresses().forEach { addr ->
                    runCatching { sock.send(DatagramPacket(probe, probe.size, addr, Config.PORT)) }
                }
                val deadline = System.currentTimeMillis() + waitMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    val p = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(p)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    runCatching {
                        val o = JSONObject(String(p.data, 0, p.length, Charsets.UTF_8))
                        if (o.optString("t") == "here") found[o.getString("id")] = o.put("addr", p.address.hostAddress)
                    }
                }
            }
        }
        return found.values.toList()
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val out = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.filter { it.isUp && !it.isLoopback }?.forEach { ni ->
                ni.interfaceAddresses.mapNotNullTo(out) { it.broadcast }
            }
        }
        return out.distinct()
    }

    // ---- helpers ----

    private fun remember(id: String): Boolean = synchronized(seen) {
        if (id in seen) return false
        seen.addLast(id)
        if (seen.size > 128) seen.removeFirst()
        true
    }

    companion object {
        const val TAG = "SyncBoard"
        const val MAX_TEXT = 1024 * 1024
        const val MAX_IMAGE = 20 * 1024 * 1024

        fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
        fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)

        fun sanitize(name: String): String {
            val base = name.substringAfterLast('/').substringAfterLast('\\')
            val cleaned = base.map { if (it.isISOControl() || it in "<>:\"/\\|?*") '_' else it }.joinToString("")
                .trim().trim('.')
            return cleaned.ifEmpty { "file" }
        }

        fun uniqueFile(dir: File, name: String): File {
            var f = File(dir, name)
            if (!f.exists()) return f
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            val stem = name.substring(0, dot)
            val ext = name.substring(dot)
            var n = 1
            while (f.exists()) f = File(dir, "$stem (${n++})$ext")
            return f
        }
    }
}
