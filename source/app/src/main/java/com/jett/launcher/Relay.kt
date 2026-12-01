package com.jett.launcher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * "Use it anywhere": the phone app away from home reaches the box through ntfy.sh, a free
 * public message relay (no account). The box keeps one connection open to its private,
 * random topic; the phone posts sealed requests there and the box posts sealed replies to
 * "<topic>-r". Requests run through the same code as the home-Wi-Fi app ([ControlServer]).
 *
 * If the box was asleep, ntfy keeps messages for 12 hours: every 15 minutes (even in deep
 * sleep) and on every reconnect the box fetches what it missed, so a change made from the
 * office still lands. Old actions are dropped (no turning the TV on hours late); settings
 * changes are applied up to 12 hours late.
 *
 * Budget: ntfy.sh allows 250 messages a day per network; each reply is usually one message.
 */
object Relay {
    private const val TAG = "JettRelay"
    const val BASE = "https://ntfy.sh/"
    const val SITE = "https://jettzimm.github.io/Jett-launcher/"
    private const val CATCH_UP_MS = 15 * 60_000L

    private lateinit var app: Context
    @Volatile var connected = false; private set
    @Volatile var lastSeenAt = 0L; private set
    @Volatile private var generation = 0
    @Volatile private var current: HttpURLConnection? = null
    @Volatile private var thread: Thread? = null

    // One at a time, in order (a settings change sent before a refresh lands first).
    private val pool = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue(30))
    private val seen = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Boolean>?) = size > 500
    }

    private fun prefs() = app.getSharedPreferences("relay", Context.MODE_PRIVATE)

    /** This box's topic and key (made on first use). */
    @Synchronized fun creds(): Pair<String, ByteArray> {
        val p = prefs()
        val topic = p.getString("topic", null)
        val key = p.getString("key", null)?.let { RelayCrypto.dec(it) }
        if (topic != null && key != null && key.size == 32) return topic to key
        val t = RelayCrypto.newTopic(); val k = RelayCrypto.newKey()
        p.edit().putString("topic", t).putString("key", RelayCrypto.enc(k)).remove("since").commit()
        return t to k
    }

    /** The link that sets up the phone app away from home (key after #, which never leaves the phone). */
    fun link(): String { val (t, k) = creds(); return SITE + "#r=" + t + "." + RelayCrypto.enc(k) }

    /** New topic and key: every phone using the anywhere link has to be set up again. */
    @Synchronized fun reset() {
        prefs().edit().clear().commit(); doneCache = null; creds()
        generation++; try { current?.disconnect() } catch (e: Exception) { }
        thread?.interrupt()   // if it's waiting between retries, reconnect on the new topic now
    }

    /** Just the context, so the anywhere link can be shown even while the relay itself is paused (safe mode). */
    fun init(ctx: Context) { if (!::app.isInitialized) app = ctx.applicationContext }

    /** True once [start] has run (not in safe mode). */
    val running get() = thread != null

    fun start(ctx: Context) {
        init(ctx)
        creds()
        thread = Thread({ loop() }, "relay").apply { isDaemon = true; start() }
        armCatchUp(app)
    }

    // ------------------------------------------------------------------ receiving

    private fun loop() {
        var backoff = 10_000L
        while (true) {
            val gen = generation
            // Throwable: whatever goes wrong (even out of memory), the link just reconnects later.
            try { stream(gen); backoff = 10_000L } catch (t: Throwable) { Log.i(TAG, "relay link dropped: ${t.message}") }
            connected = false
            if (gen != generation) continue   // reset: reconnect at once on the new topic
            try { Thread.sleep(backoff) } catch (e: InterruptedException) { }
            backoff = minOf(backoff * 2, 120_000L)   // (each reconnect counts against ntfy's request limit)
        }
    }

    private fun open(path: String, readTimeout: Int, connectTimeout: Int = 15_000) = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
        this.connectTimeout = connectTimeout; this.readTimeout = readTimeout
        setRequestProperty("User-Agent", "JettHome/1")
    }

    private fun stream(gen: Int) {
        val (topic, _) = creds()
        val since = prefs().getString("since", null) ?: "10m"
        held = false   // this fetch starts from the held point again
        val c = open("$topic/json?since=$since", 90_000)   // ntfy sends a keepalive every ~45 s
        current = c
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            connected = true
            c.inputStream.bufferedReader().use { r ->
                while (gen == generation) { val line = r.readLine() ?: break; onLine(line) }
            }
        } finally { c.disconnect(); current = null }
    }

    /**
     * Fetches anything missed (from the 15-minute alarm) and waits for those requests to run, all
     * by [deadline] (epoch ms): Android allows a background broadcast about a minute. Messages
     * not read by then are fetched next time ("since" only moves past what has run); requests
     * already queued finish in the background.
     */
    fun catchUp(deadline: Long) {
        if (!::app.isInitialized) return
        val (topic, _) = creds()
        val since = prefs().getString("since", null) ?: "10m"
        held = false
        fun left() = (deadline - System.currentTimeMillis()).coerceIn(1L, 15_000L).toInt()
        val c = open("$topic/json?poll=1&since=$since", left(), left())
        val queued = ArrayList<java.util.concurrent.Future<*>>()
        try {
            if (c.responseCode == 200) c.inputStream.bufferedReader().use { r ->
                while (System.currentTimeMillis() < deadline) { val line = r.readLine() ?: break; onLine(line)?.let { queued += it } }
            }
        } catch (e: Exception) { Log.i(TAG, "catch-up failed: ${e.message}") } finally { c.disconnect() }
        for (f in queued) try { f.get(maxOf(0L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) } catch (e: Exception) { }
    }

    /**
     * One line from ntfy. Everything runs on the one [pool] thread, in arrival order, whichever
     * path (live link or catch-up) saw it first. "since" moves on only once a request has run, so
     * a restart mid-way runs it again (safe: each request id runs once, see [plan]).
     */
    private fun onLine(line: String): java.util.concurrent.Future<*>? {
        val j = try { JSONObject(line) } catch (e: Exception) { return null }
        lastSeenAt = System.currentTimeMillis()
        if (j.optString("event") != "message") return null
        val id = j.optString("id")
        val msg = j.optString("message")
        // Cheap filter before queueing: only something shaped like ours (junk can't crowd it out).
        if (!msg.startsWith("v1.") || msg.length > 4096) return null
        val relayAt = j.optLong("time") * 1000   // when ntfy received it (its clock, not the phone's)
        synchronized(seen) {
            if (seen.containsKey(id)) return null
            seen[id] = true
            return try { pool.submit { try { handle(msg, relayAt) } finally { advance(id) } } }
            catch (e: java.util.concurrent.RejectedExecutionException) { seen.remove(id); held = true; null }   // full: hold "since" so it's fetched again
        }
    }

    @Volatile private var held = false
    private fun advance(id: String) { if (!held) prefs().edit().putString("since", id).apply() }

    private fun handle(sealed: String, relayAt: Long) {
        val (topic, key) = creds()
        val plain = RelayCrypto.open(key, sealed) ?: return   // not ours: ignore
        try {
            val q = JSONObject(plain)
            val id = q.optString("id").takeIf { it.matches(Regex("[a-z0-9]{6,24}")) } ?: return
            val method = q.optString("m", "GET").uppercase()
            val path = q.optString("p")
            val write = path == "/api/settings" && method == "POST"
            val nr = q.optBoolean("nr")
            fun reply(status: Int, body: String) {
                val r = JSONObject().put("id", id).put("s", status).put("b", body).toString()
                for (piece in RelayCrypto.pieces(id, RelayCrypto.seal(key, r))) post("$topic-r", piece)
            }
            // Too old by the phone's sealed time, re-posted later (the relay's time far from the
            // sealed one), a wrong phone clock, or already run: see Logic.relayPlan. A request that
            // runs is recorded.
            val plan = plan(id, q.optLong("t"), relayAt, write, nr)
            val action = if (path == "/api/action") try { JSONObject(q.optString("b")).optString("do") } catch (e: Exception) { null } else null
            val keep = Logic.rememberRelay(method, path, action, plan.verdict)
            if (plan.verdict != Logic.Verdict.RUN) {
                Log.i(TAG, "Refused $method $path: ${plan.verdict}")
                if (keep) remember(path, "rejected", plan.refusal ?: "")
                plan.refusalStatus?.let { st ->
                    val clock = plan.verdict == Logic.Verdict.CLOCK
                    if (!clock || clockReplies.allow(id, System.currentTimeMillis()))
                        reply(st, JSONObject().put("error", if (clock) "clock" else "too old").toString())
                }
                return
            }
            val madeAt = plan.orderAt   // for ordering against changes made on the box
            val res = ControlServer.relayRoute(method, path, q.optString("b"), madeAt)
            val body = String(res.body, Charsets.UTF_8)
            if (keep) {
                // Settings changed on the box since this was sent were left alone (see ControlServer).
                val skipped = try { JSONObject(body).optJSONArray("notApplied") } catch (e: Exception) { null }
                when {
                    res.status >= 400 -> remember(path, "rejected", body.take(120))
                    skipped != null && skipped.length() > 0 -> remember(path, "partly applied", "changed on the TV since: " + ControlCore.strings(skipped).joinToString(", ").take(120))
                    write -> remember(path, "applied", "")
                }
            }
            if (!plan.answerAfterRun) return   // the phone stopped waiting long ago / wants no answer
            reply(res.status, String(res.body, Charsets.UTF_8))
        } catch (e: Throwable) { Log.w(TAG, "relay request failed", e) }
    }

    /** The last change from away and what became of it, for the phone app ("not applied"). */
    private fun remember(path: String, result: String, reason: String) {
        prefs().edit().putString("last", JSONObject().put("path", path).put("result", result).put("reason", reason)
            .put("at", System.currentTimeMillis()).toString()).apply()
    }

    fun lastResult(): JSONObject? = if (!::app.isInitialized) null else
        try { prefs().getString("last", null)?.let { JSONObject(it) } } catch (e: Exception) { null }

    /**
     * Request ids already run, kept until they're too old to be accepted anyway (12 h + margin),
     * so a re-posted copy of an old request never runs twice. Kept across restarts.
     */
    private var doneCache: MutableMap<String, Long>? = null
    private val clockReplies = Logic.ReplyLimiter()
    @Synchronized private fun plan(id: String, sentAt: Long, relayAt: Long, write: Boolean, nr: Boolean): Logic.RelayPlan {
        val done = doneCache ?: (try {
            val j = JSONObject(prefs().getString("done", "{}")!!)
            j.keys().asSequence().associateWith { j.optLong(it) }.toMutableMap()
        } catch (e: Exception) { HashMap() }).also { doneCache = it }
        val plan = Logic.relayPlan(System.currentTimeMillis(), sentAt, relayAt, write, nr, done, id)
        if (plan.verdict == Logic.Verdict.RUN)
            prefs().edit().putString("done", JSONObject(done as Map<*, *>).toString()).apply()   // written in the background
        return plan
    }

    private fun post(topic: String, body: String) {
        val c = open(topic, 15_000)
        try {
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("X-Firebase", "no")      // don't forward to Google's push service
            c.setRequestProperty("Content-Type", "text/plain")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) Log.w(TAG, "reply not sent: HTTP ${c.responseCode}")
        } finally { c.disconnect() }
    }

    // ------------------------------------------------------------------ while asleep

    fun armCatchUp(ctx: Context) {
        val pi = PendingIntent.getBroadcast(ctx, 17, Intent(ctx, RelayReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Allowed in deep sleep (Android limits these to about one per 9 minutes, fine here).
        Alarms.inexact(ctx, System.currentTimeMillis() + CATCH_UP_MS, pi)
    }
}

class RelayReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Health.safeMode) return
        guard("relay") { Relay.armCatchUp(ctx) }
        // Live link heard from in the last minute: nothing to fetch. (Not just "connected": in deep
        // sleep the link can look open while nothing gets through.)
        if (Relay.connected && System.currentTimeMillis() - Relay.lastSeenAt < 70_000) return
        val done = goAsync()
        val deadline = System.currentTimeMillis() + 40_000
        Thread { try { Relay.catchUp(deadline) } catch (t: Throwable) { Log.w("JettRelay", "catch-up failed", t) } finally { done.finish() } }.start()
    }
}
