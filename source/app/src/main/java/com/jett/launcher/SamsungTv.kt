package com.jett.launcher

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Talks to the Samsung over the home Wi-Fi (Jett's QN55Q7F, Nov 2026):
 *  - reads the exact volume from its UPnP service (port 9197; reading works, setting is refused);
 *  - presses volume keys through Samsung's own remote-control connection (port 8002), which
 *    asks once on the TV to allow "Jett Home" and then remembers the box.
 * Volume is set by reading it, pressing up/down the difference, and reading again.
 * Plain sockets, so the app's no-cleartext rule for internet traffic doesn't apply to these
 * local calls. Network: call off the main thread.
 */
object SamsungTv {
    private const val TAG = "JettSamsung"
    private const val APP_NAME = "Jett Home"

    // ---------------------------------------------------------------- read volume (UPnP)

    private fun soap(ip: String, action: String, args: String): String? = try {
        val body = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1"><InstanceID>0</InstanceID><Channel>Master</Channel>$args</u:$action></s:Body></s:Envelope>"""
        val bytes = body.toByteArray(Charsets.UTF_8)
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, 9197), 1500); s.soTimeout = 3000
            val head = "POST /upnp/control/RenderingControl1 HTTP/1.1\r\nHost: $ip:9197\r\nContent-Type: text/xml; charset=\"utf-8\"\r\n" +
                "SOAPACTION: \"urn:schemas-upnp-org:service:RenderingControl:1#$action\"\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            s.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
            s.getInputStream().bufferedReader().readText()
        }
    } catch (e: Exception) { null }

    fun getVolume(ip: String): Int? =
        soap(ip, "GetVolume", "")?.let { Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(it)?.groupValues?.get(1)?.toInt() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updater", Context.MODE_PRIVATE)

    /** The TV's address: the last one that worked, else the feed's / built-in one, else a scan of the network. */
    @Volatile private var lastIp: String? = null
    @Volatile private var lastIpAt = 0L
    @Volatile private var lastScanAt = 0L

    /**
     * [scanEveryMs]: how often this call may fall back to a full network search (254 probes).
     * The phone app's passive volume reading passes a long one, so an open phone app can't keep
     * the box searching.
     */
    fun find(ctx: Context, scanEveryMs: Long = 120_000): String? {
        // Recently confirmed: skip the check (the phone remote presses keys in quick bursts).
        lastIp?.let { if (System.currentTimeMillis() - lastIpAt < 60_000) return it }
        return findNow(ctx, scanEveryMs)?.also { lastIp = it; lastIpAt = System.currentTimeMillis() }
    }

    /** What the TV's info page says about it (see [Logic.TvInfo]). */
    private fun info(ip: String, d: JSONObject) = Logic.TvInfo(ip, d.optString("wifiMac").ifBlank { null },
        d.optString("id").ifBlank { null }, name(d), d.optString("PowerState") == "on")
    private fun name(d: JSONObject) = (d.optString("modelName") + " " + d.optString("name")).trim().ifBlank { null }

    /** "Re-learn the TV" asked, and no TV learned since: only a full search may pick it. */
    private fun relearning(ctx: Context) = prefs(ctx).getBoolean("tvRelearn", false)

    /** Our TV's identity: its Wi-Fi hardware address (learned, else the built-in one) and its id once learned. */
    // The built-in address only until one is learned, and never after "Re-learn the TV".
    private fun knownMac(ctx: Context) = prefs(ctx).getString("tvMac", null)
        ?: Config.TV_MAC.ifBlank { null }?.takeIf { !prefs(ctx).getBoolean("tvRelearn", false) }
    private fun knownId(ctx: Context) = prefs(ctx).getString("tvId", null)
    private fun isOurs(ctx: Context, ip: String, d: JSONObject) = Logic.acceptTv(info(ip, d), knownMac(ctx), knownId(ctx))

    @Synchronized   // one network search at a time (two callers could otherwise both start one)
    private fun findNow(ctx: Context, scanEveryMs: Long): String? {
        // Saved addresses first, but only if it's still our TV there (see Logic.atAddress). Not when
        // re-learning: something else (a soundbar) may sit at an old address; search instead.
        for (ip in if (relearning(ctx)) emptyList() else candidates(ctx)) {
            val d = deviceInfo(ip)
            val volume = d == null && getVolume(ip) != null
            when (Logic.atAddress(ip, d?.let { info(ip, it) }, volume, prefs(ctx).getString("tvIpVerified", null), knownMac(ctx), knownId(ctx))) {
                Logic.AtAddress.OURS -> { if (d != null) { verified(ctx, ip); rememberMac(ctx, d) }; Health.ok("tv"); return ip }
                Logic.AtAddress.OTHER -> Health.error("tv", "a different Samsung is at the TV's address ($ip)")
                Logic.AtAddress.NONE -> {}
            }
        }
        if (System.currentTimeMillis() - lastScanAt < scanEveryMs) return null
        lastScanAt = System.currentTimeMillis()
        val base = network(ctx)?.first ?: Config.TV_IP.substringBeforeLast('.')
        val pool = Executors.newFixedThreadPool(64)
        val found = java.util.concurrent.ConcurrentLinkedQueue<Logic.TvInfo>()
        val identityKnown = knownMac(ctx) != null || knownId(ctx) != null
        for (i in 1..254) pool.execute {
            // Every device's info page (port 8001, which also answers in standby, so a TV that's
            // off can still be found): only our TV counts (see Logic.acceptTv). A device whose
            // sound service answers but has no info page only counts before we know our TV.
            // Throwable: an error in a pool thread would otherwise take the whole app down.
            try {
                val ip = "$base.$i"
                val d = deviceInfo(ip)
                if (d != null) found += info(ip, d)
                else if (!identityKnown && getVolume(ip) != null) found += Logic.TvInfo(ip, null, "volume:$ip", null)
            } catch (t: Throwable) { }
        }
        pool.shutdown(); pool.awaitTermination(20, TimeUnit.SECONDS)
        // Found addresses are remembered; the TV's identity is never changed by a search.
        val tv = Logic.chooseTv(found.toList(), knownMac(ctx), knownId(ctx), Config.TV_MODEL) ?: return null
        prefs(ctx).edit().putString("tvIpFound", tv.ip).apply(); Log.i(TAG, "TV found at ${tv.ip}")
        if (tv.mac != null) verified(ctx, tv.ip)
        Health.ok("tv")
        return tv.ip
    }

    /** The address our TV was last confirmed at by its own info page. */
    private fun verified(ctx: Context, ip: String) {
        if (prefs(ctx).getString("tvIpVerified", null) != ip) prefs(ctx).edit().putString("tvIpVerified", ip).apply()
    }

    /**
     * "Re-learn the TV" (phone app, home Wi-Fi only; after replacing the TV): forgets which TV
     * and where, and stops trusting the built-in address, so the next search learns whichever
     * Samsung answers.
     */
    fun relearn(ctx: Context) {
        prefs(ctx).edit().remove("tvMac").remove("tvId").remove("tvIpFound").remove("tvIpVerified")
            .remove("tvToken").putBoolean("tvRelearn", true).apply()
        lastIp = null; lastScanAt = 0
        Log.i(TAG, "Forgot the TV: re-learning")
    }

    /**
     * The box's own network right now: its /24 to search ("192.168.1") and the broadcast
     * address, from the active Wi-Fi/Ethernet connection. Null if there's none (then the
     * built-in address's network is used), so a new router with other numbers still works.
     */
    private fun network(ctx: Context): Pair<String, String>? = try {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val la = cm.getLinkProperties(cm.activeNetwork)?.linkAddresses
            ?.firstOrNull { it.address is java.net.Inet4Address && !it.address.isLoopbackAddress }
        la?.let { Logic.subnet(it.address.address, it.prefixLength) }
    } catch (t: Throwable) { null }

    // ------------------------------------------------------------- remote keys (WebSocket)

    /** A connected remote-control session; send keys with [key]. */
    private class Remote(private val sock: SSLSocket) : AutoCloseable {
        private val out: OutputStream = sock.outputStream
        private val inp: InputStream = sock.inputStream
        private val rnd = SecureRandom()

        fun sendText(text: String) {
            val payload = text.toByteArray(Charsets.UTF_8)
            val mask = ByteArray(4).also { rnd.nextBytes(it) }
            val frame = java.io.ByteArrayOutputStream()
            frame.write(0x81)
            when {
                payload.size < 126 -> frame.write(0x80 or payload.size)
                payload.size < 65536 -> { frame.write(0x80 or 126); frame.write(payload.size shr 8); frame.write(payload.size and 0xFF) }
                else -> error("too long")
            }
            frame.write(mask)
            payload.forEachIndexed { i, b -> frame.write(b.toInt() xor mask[i % 4].toInt()) }
            out.write(frame.toByteArray()); out.flush()
        }

        /** Next text message from the TV, or null on timeout/close (or an oversized message). */
        fun readText(): String? {
            try {
                while (true) {
                    val f = Logic.readFrame(inp) ?: return null
                    when (f.opcode) {
                        1 -> return String(f.data, Charsets.UTF_8)
                        8 -> return null
                        else -> {}   // ping/pong/binary: ignore
                    }
                }
            } catch (e: Exception) { return null }
        }

        fun key(code: String) = sendText(JSONObject().put("method", "ms.remote.control").put("params", JSONObject()
            .put("Cmd", "Click").put("DataOfCmd", code).put("Option", "false").put("TypeOfRemote", "SendRemoteKey")).toString())

        override fun close() { try { sock.close() } catch (e: Exception) { } }
    }

    private fun trustAll(): SSLContext = SSLContext.getInstance("TLS").apply {
        // The TV's certificate is self-signed; this is only ever used for the TV on the home network.
        init(null, arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }), SecureRandom())
    }

    /** Opens the remote connection (first time: waits up to 30 s for Allow on the TV). */
    private fun connect(ctx: Context, ip: String): Remote? {
        val token = prefs(ctx).getString("tvToken", null)
        val name = Base64.encodeToString(APP_NAME.toByteArray(), Base64.NO_WRAP)
        val sock = try {
            (trustAll().socketFactory.createSocket() as SSLSocket).apply {
                connect(InetSocketAddress(ip, 8002), 3000); soTimeout = 35_000; startHandshake()
            }
        } catch (e: Exception) { Log.w(TAG, "Remote connect failed", e); return null }
        val key = Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)
        val path = "/api/v2/channels/samsung.remote.control?name=$name" + (token?.let { "&token=$it" } ?: "")
        sock.outputStream.write(("GET $path HTTP/1.1\r\nHost: $ip:8002\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray())
        sock.outputStream.flush()
        // Response headers (at most 8 KB: anything longer isn't the TV).
        val head = try { Logic.readHead(sock.inputStream) } catch (e: Exception) { null }
        if (head == null || !head.startsWith("HTTP/1.1 101")) { Log.w(TAG, "Remote refused: ${head?.lineSequence()?.firstOrNull()}"); sock.close(); return null }
        val r = Remote(sock)
        val hello = r.readText() ?: run { r.close(); return null }
        val j = try { JSONObject(hello) } catch (e: Exception) { JSONObject() }
        if (j.optString("event") != "ms.channel.connect") { Log.w(TAG, "Remote not allowed: ${j.optString("event")}"); r.close(); return null }
        j.optJSONObject("data")?.optString("token")?.takeIf { it.isNotEmpty() }?.let {
            prefs(ctx).edit().putString("tvToken", it).apply(); Log.i(TAG, "TV allowed this box")
        }
        sock.soTimeout = 5000
        return r
    }

    /** Presses one key on the TV's remote (e.g. "KEY_ENTER"); the TV passes it to the box over HDMI. */
    // Phone-remote presses go one at a time, in order, over one connection kept open briefly.
    private val keys = Executors.newSingleThreadExecutor()
    private var open: Remote? = null
    private var openAt = 0L

    /** [onlyIfOn]: ask the TV right before pressing, and press only if its answer is exactly "on". */
    fun pressKey(ctx: Context, code: String, waitSeconds: Long = 25, onlyIfOn: Boolean = false): Boolean = try {
        val asked = System.currentTimeMillis()
        keys.submit<Boolean> {
            // Waited too long behind other presses (the TV was slow to answer): drop it. A
            // stale press arriving late does the wrong thing, and a late KEY_POWER could turn
            // the TV back on after it was turned off.
            if (System.currentTimeMillis() - asked > 3_000) { Log.i(TAG, "Dropped late $code"); return@submit false }
            val ip = find(ctx) ?: return@submit false
            if (onlyIfOn && powerState(ctx, tries = 1, search = false) != "on") { Log.i(TAG, "Not pressing $code: the TV isn't on"); return@submit false }
            var r = open?.takeIf { System.currentTimeMillis() - openAt < 20_000 }
            if (r == null) { open?.close(); r = connect(ctx, ip) ?: return@submit false; open = r }
            openAt = System.currentTimeMillis()
            try { r.key(code); Thread.sleep(120); true } catch (e: Exception) {
                // Connection went stale: one fresh try.
                r.close(); open = null
                val again = connect(ctx, ip) ?: return@submit false
                open = again; again.key(code); Thread.sleep(120); true
            }
        }.get(waitSeconds, TimeUnit.SECONDS)
    } catch (e: Exception) { false }

    // ---------------------------------------------------------------- power (TV's own answer)

    /** The TV's device info from its local API (port 8001), or null if it doesn't answer. */
    private fun deviceInfo(ip: String): JSONObject? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, 8001), 1500); s.soTimeout = 3000
            s.getOutputStream().apply { write("GET /api/v2/ HTTP/1.1\r\nHost: $ip:8001\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
            val text = s.getInputStream().bufferedReader().readText()
            JSONObject(text.substringAfter("\r\n\r\n")).optJSONObject("device")
        }
    } catch (e: Exception) { null }

    /** The TV's Wi-Fi hardware address, for [wake]. */
    /**
     * Learns what's missing of our TV's identity from its own answer (never replaces what's
     * known): its address if none was stored, and its id once its address matched.
     */
    private fun rememberMac(ctx: Context, d: JSONObject) {
        val p = prefs(ctx)
        val mac = d.optString("wifiMac").takeIf { it.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) }
        if (p.getString("tvMac", null) == null && mac != null)
            p.edit().putString("tvMac", mac).putString("tvName", name(d) ?: "").remove("tvRelearn").apply()   // name: for the phone to confirm
        if (p.getString("tvName", null).isNullOrBlank() && mac != null && mac.equals(knownMac(ctx), true))
            name(d)?.let { p.edit().putString("tvName", it).apply() }
        val id = d.optString("id")
        if (p.getString("tvId", null) == null && id.isNotBlank() && mac != null && mac.equals(knownMac(ctx), true))
            p.edit().putString("tvId", id).apply()
    }

    /** All the addresses to ask, best first (the TV's power check works even in standby). */
    private fun candidates(ctx: Context) = if (relearning(ctx)) listOfNotNull(prefs(ctx).getString("tvIpFound", null))   // only what the search chose
        else listOfNotNull(prefs(ctx).getString("tvIpFound", null), prefs(ctx).getString("tvIp", null), Config.TV_IP).distinct()

    /**
     * "on", "standby", or null if the TV doesn't answer at all. This is the TV itself talking,
     * unlike the box's own screen state (the box can stay awake after the TV is turned off).
     * Also remembers the TV's Wi-Fi address for [wake]. [tries]: rounds of asking (1.5 s apart).
     */
    fun powerState(ctx: Context, tries: Int = 3, search: Boolean = true): String? {
        var asked = emptyList<String>()
        for (attempt in 0 until tries) {
            asked = candidates(ctx)
            for (ip in asked) ask(ctx, ip)?.let { return it }
            if (attempt < tries - 1) Thread.sleep(1500)
        }
        // No saved address answered: maybe the TV moved. [find] (which never asks this, so no
        // loop) searches the network at most every 2 minutes; ask what it finds. [search] false
        // where the caller searches anyway.
        if (search) Logic.askAfterMiss(find(ctx), asked)?.let { ip -> ask(ctx, ip)?.let { return it } }
        seen(ctx, false)
        return null
    }

    /** One power check at [ip]: its answer if it's our TV, else null. */
    private fun ask(ctx: Context, ip: String): String? {
        val d = deviceInfo(ip) ?: return null
        if (!isOurs(ctx, ip, d)) {   // another device at an old address: not our TV
            Health.error("tv", "a different Samsung is at the TV's address ($ip)"); return null
        }
        rememberMac(ctx, d); verified(ctx, ip); seen(ctx, true)
        // Older answers have no field. A TV in network standby can still answer this, so
        // it only counts as on if its sound service (only up while it's on) answers too.
        return d.optString("PowerState").ifEmpty { if (getVolume(ip) != null) "on" else "standby" }
    }

    /**
     * Keeps count of power checks the TV didn't answer at all. Health only says "not found" after
     * more than a day of that (see Logic.tvMissing): a TV unplugged for an evening isn't a problem.
     */
    private fun seen(ctx: Context, answered: Boolean) {
        val p = prefs(ctx)
        if (answered) {
            Health.ok("tv")
            if (p.getInt("tvMisses", 0) != 0) p.edit().putInt("tvMisses", 0).putLong("tvMissFirst", 0).apply()
            return
        }
        val now = System.currentTimeMillis()
        val first = p.getLong("tvMissFirst", 0).takeIf { it > 0 } ?: now
        val misses = p.getInt("tvMisses", 0) + 1
        p.edit().putInt("tvMisses", misses).putLong("tvMissFirst", first).apply()
        if (Logic.tvMissing(first, misses, now)) Health.error("tv", "TV not found on the network (no answer for over a day)")
    }

    /** Turns the TV on over Wi-Fi (Wake-on-LAN: tested working on Jett's Q7F, Nov 2026). */
    fun wake(ctx: Context) {
        val mac = (prefs(ctx).getString("tvMac", null) ?: Config.TV_MAC).split(':').map { it.toInt(16).toByte() }.toByteArray()
        val packet = ByteArray(6) { 0xFF.toByte() } + (1..16).flatMap { mac.toList() }
        // The box's own network's broadcast address first, then the built-in address's network.
        val subnets = listOfNotNull(network(ctx)?.second, Config.TV_IP.substringBeforeLast('.') + ".255")
        try {
            java.net.DatagramSocket().use { s ->
                s.broadcast = true
                repeat(3) {
                    for (dst in (listOf("255.255.255.255") + subnets + candidates(ctx)).distinct()) for (port in listOf(9, 7)) try {
                        s.send(java.net.DatagramPacket(packet, packet.size, java.net.InetAddress.getByName(dst), port))
                    } catch (e: Exception) { }
                    Thread.sleep(300)
                }
            }
            Log.i(TAG, "Sent wake-up to the TV over Wi-Fi")
        } catch (e: Exception) { Log.w(TAG, "Wi-Fi wake-up failed", e) }
    }

    fun getMute(ip: String): Boolean? =
        soap(ip, "GetMute", "")?.let { Regex("<CurrentMute>(\\d)</CurrentMute>").find(it)?.groupValues?.get(1)?.let { v -> v == "1" } }

    /**
     * Sets the TV to [level] (0–100): reads the volume, presses up/down the difference, checks,
     * corrects. Keeps trying for about [waitSeconds] while the TV's network starts. True if it
     * ends exactly at [level]. Stops (pressing nothing more) as soon as [keepGoing] is false.
     * Keys are only pressed while the TV itself says "on" (asked at most every 5 s): a key press
     * to a TV in standby can switch it on. See [Logic.powerGate] for how its answers are read
     * ([graceMs]: how long a TV that's starting up may say "standby" before that means off).
     * Use [requestVolume] (one at a time, newest wins) rather than calling this directly.
     */
    private fun setVolume(ctx: Context, level: Int, waitSeconds: Int, graceMs: Long, keepGoing: () -> Boolean): Outcome {
        val target = level.coerceIn(0, 100)
        val started = System.currentTimeMillis()
        val until = started + waitSeconds * 1000L
        var askedAt = 0L; var seen = Logic.PowerSeen(); var gate = Logic.Gate.WAIT; var searched = false
        fun gate(): Logic.Gate {
            if (!keepGoing()) { Log.i(TAG, "Volume stopped: called off"); return Logic.Gate.STOP }
            if (System.currentTimeMillis() - askedAt >= 5_000) {
                // No search on every check (each can take ~20 s), but once if the TV doesn't answer at
                // its saved addresses: it may have moved (new router / address), and nothing else
                // on a morning wake-up would look for it.
                var state = powerState(ctx, tries = 1, search = false)
                if (state == null && !searched) { searched = true; state = powerState(ctx, tries = 1, search = true) }
                askedAt = System.currentTimeMillis()
                val (g, s) = Logic.powerGate(state, seen, askedAt - started, graceMs)
                gate = g; seen = s
                if (g == Logic.Gate.STOP) Log.i(TAG, "Volume stopped: the TV is in standby")
            }
            return gate
        }
        while (System.currentTimeMillis() < until) {
            when (gate()) {
                Logic.Gate.STOP -> return Outcome.STOPPED
                Logic.Gate.WAIT -> { Thread.sleep(1500); continue }   // not sure the TV is on: press nothing yet
                Logic.Gate.GO -> {}
            }
            val ip = find(ctx)
            if (ip == null) { Thread.sleep(2000); continue }
            val remote = connect(ctx, ip)
            if (remote == null) { Thread.sleep(2000); continue }
            remote.use { r ->
                repeat(4) {
                    val now = getVolume(ip) ?: run { Thread.sleep(1500); return@use }   // its sound service is still starting
                    if (now == target) { Log.i(TAG, "TV volume is $target"); return Outcome.SET }
                    val code = if (now > target) "KEY_VOLDOWN" else "KEY_VOLUP"
                    repeat(Math.abs(now - target)) {
                        when (gate()) { Logic.Gate.STOP -> return Outcome.STOPPED; Logic.Gate.WAIT -> return@use; Logic.Gate.GO -> {} }
                        r.key(code); Thread.sleep(130)
                    }
                    Thread.sleep(700)
                }
            }
            getVolume(ip)?.let { if (it == target) return Outcome.SET }
        }
        Log.w(TAG, "Couldn't set the TV volume"); return Outcome.FAILED
    }

    /** A volume change queued by [requestVolume]; [cancel] stops it (if it's still the newest). */
    /** SET; STOPPED on purpose (called off, or the TV is in standby); FAILED (the TV never let it be set). */
    enum class Outcome { SET, STOPPED, FAILED }

    class VolumeJob internal constructor(private val gen: Long, val result: java.util.concurrent.Future<Outcome>) {
        fun cancel() { volumeGen.compareAndSet(gen, gen + 1) }
    }

    // Every volume change (wake-up, the 9am switch, the phone's slider) goes through this one
    // thread, newest first: a newer request drops older ones still waiting and stops one that's
    // pressing keys, so two can never fight over the TV's volume.
    private val volumeExec = Executors.newSingleThreadExecutor()
    private val volumeGen = java.util.concurrent.atomic.AtomicLong(0)

    fun requestVolume(ctx: Context, level: Int, waitSeconds: Int = 40, graceMs: Long = 25_000,
                      keepGoing: () -> Boolean = { true }): VolumeJob {
        val gen = volumeGen.incrementAndGet()
        val f = volumeExec.submit<Outcome> {
            if (volumeGen.get() != gen) return@submit Outcome.STOPPED   // a newer one came in while this waited
            try { setVolume(ctx, level, waitSeconds, graceMs) { volumeGen.get() == gen && keepGoing() } }
            catch (t: Throwable) { Log.w(TAG, "Volume failed", t); Outcome.FAILED }
        }
        return VolumeJob(gen, f)
    }
}
