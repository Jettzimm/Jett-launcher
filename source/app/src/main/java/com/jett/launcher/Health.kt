package com.jett.launcher

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What's working and what isn't, for the phone app's status (so a silently lost permission or a
 * feed that stopped loading shows up), plus the crash-loop guard ([safeMode]). The last success
 * and last error of each area ("espn", "feed", "photos", "sleep", "wake", …) are kept on the box,
 * so they survive a restart.
 */
object Health {
    private const val TAG = "JettHealth"
    private const val PREFS = "health"
    @Volatile private var app: Context? = null

    /** Called first thing at start-up. */
    fun init(ctx: Context) { app = ctx.applicationContext }

    // Areas used often (ESPN is asked every minute) are written at most every 10 minutes.
    private val written = ConcurrentHashMap<String, Long>()
    private fun prefs() = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ok(area: String) {
        val now = System.currentTimeMillis()
        val p = prefs() ?: return
        // (Always written straight away after an error, so the phone stops showing it.)
        if (now - (written["ok_$area"] ?: 0L) < 10 * 60_000L && p.getLong("errAt_$area", 0) < p.getLong("ok_$area", 0)) return
        written["ok_$area"] = now
        p.edit().putLong("ok_$area", now).apply()
    }

    /** ESPN answered with a real scoreboard (a list of games, even an empty one). */
    fun espnOk() = ok("espn")

    fun error(area: String, t: Throwable) = error(area, "${t.javaClass.simpleName}: ${t.message.orEmpty()}")
    fun error(area: String, msg: String) {
        val now = System.currentTimeMillis()
        val p = prefs() ?: return
        val m = msg.take(160)
        if (p.getString("err_$area", null) == m && now - (written["err_$area"] ?: 0L) < 10 * 60_000L) return
        written["err_$area"] = now
        p.edit().putString("err_$area", m).putLong("errAt_$area", now).apply()
    }

    private val LOCAL = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
    private fun stamp(ms: Long): Any = if (ms <= 0) JSONObject.NULL else Instant.ofEpochMilli(ms).atZone(Config.ZONE).format(LOCAL)
    private fun agoMin(ms: Long, now: Long): Any = if (ms <= 0) JSONObject.NULL else (now - ms) / 60_000

    fun adminActive(ctx: Context) = try {
        ctx.getSystemService(DevicePolicyManager::class.java).isAdminActive(ComponentName(ctx, SleepAdmin::class.java))
    } catch (e: Throwable) { false }

    fun json(ctx: Context): JSONObject {
        val now = System.currentTimeMillis()
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val up = ctx.getSharedPreferences("updater", Context.MODE_PRIVATE)
        val ph = ctx.getSharedPreferences("photos", Context.MODE_PRIVATE)
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Each area: last success and last error, with how many minutes ago (for the phone's warnings).
        val areas = JSONObject()
        val names = p.all.keys.mapNotNull { k -> listOf("ok_", "err_").firstOrNull { k.startsWith(it) }?.let { k.removePrefix(it) } }.toSet()
        for (a in names) {
            val okAt = p.getLong("ok_$a", 0); val errAt = p.getLong("errAt_$a", 0)
            areas.put(a, JSONObject().put("ok", stamp(okAt)).put("okAgoMin", agoMin(okAt, now))
                .put("error", p.getString("err_$a", null) ?: JSONObject.NULL).put("errorAgoMin", agoMin(errAt, now)))
        }
        val feedAt = up.getLong("lastFeed", 0)
        return JSONObject()
            .put("overlay", try { Settings.canDrawOverlays(ctx) } catch (e: Throwable) { false })
            .put("admin", adminActive(ctx))
            .put("exactAlarms", Alarms.canExact(ctx))
            .put("tvName", up.getString("tvName", null)?.ifBlank { null } ?: JSONObject.NULL)   // the learned TV, to confirm after re-learning
            .put("relearning", up.getBoolean("tvRelearn", false))
            .put("versionCode", info.longVersionCode).put("versionName", info.versionName)
            .put("safeMode", safeMode).put("safeUntil", stamp(safeUntil))
            .put("feedAt", stamp(feedAt)).put("feedAgoMin", agoMin(feedAt, now))
            .put("feedFailed", up.getBoolean("feedFailed", false))
            .put("photoSyncAt", stamp(ph.getLong("syncedAt", 0)))
            .put("photosComplete", ph.getBoolean("complete", false))
            .put("relayConnected", Relay.connected)
            .put("relaySeenAt", stamp(Relay.lastSeenAt))
            .put("relayLast", Relay.lastResult()?.let { r -> JSONObject(r.toString()).put("agoMin", agoMin(r.optLong("at"), now)).put("at", stamp(r.optLong("at"))) } ?: JSONObject.NULL)
            .put("areas", areas)
    }

    // ------------------------------------------------------------------ crash-loop guard

    /**
     * True when this version keeps crashing (3 real crashes within 10 minutes; see
     * [Logic.crashGuard]). Normal restarts never count, only crashes caught as they happen.
     * Then only the essentials run: a plain home screen (clock and apps), the phone app on the
     * Wi-Fi, wake-ups and the 4am update check (so a fixed version can still arrive); the sports
     * bar, game switching, close-game alerts, photo downloads and the anywhere relay stay off.
     * It ends by itself after 30 minutes without a crash, or when a new version is installed.
     */
    @Volatile var safeMode = false; private set
    @Volatile private var safeUntil = 0L

    private fun guardPrefs(ctx: Context) = ctx.getSharedPreferences("guard", Context.MODE_PRIVATE)
    private fun crashes(ctx: Context) = guardPrefs(ctx).getString("crashes", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }

    fun startGuard(ctx: Context) {
        val p = guardPrefs(ctx)
        val v = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
        // A new version starts with a clean slate (that's also how safe mode ends after an update).
        if (p.getLong("version", 0) != v) p.edit().clear().putLong("version", v).commit()
        // Record real crashes as they happen, then let Android handle them as before.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val list = crashes(ctx) + System.currentTimeMillis()
                // commit, not apply: the process ends a moment from now.
                p.edit().putString("crashes", list.takeLast(20).joinToString(",")).commit()
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("err_crash", "${e.javaClass.simpleName}: ${e.message.orEmpty()}".take(160))
                    .putLong("errAt_crash", System.currentTimeMillis()).commit()
            } catch (t: Throwable) { }
            previous?.uncaughtException(thread, e)
        }
        val g = Logic.crashGuard(crashes(ctx), System.currentTimeMillis())
        p.edit().putString("crashes", g.keep.joinToString(",")).apply()
        if (!g.safe) return
        safeMode = true; safeUntil = g.safeUntil
        Log.w(TAG, "Version $v keeps crashing: safe mode until ${Instant.ofEpochMilli(g.safeUntil)}")
        error("crash", "repeated crashes: safe mode")
        // Never offer this exact version again (only a newer one installs anyway).
        ctx.getSharedPreferences("updater", Context.MODE_PRIVATE).edit().putInt("fails_$v", 3).putLong("unhealthyVersion", v).apply()
        armExit(ctx, g.safeUntil)
    }

    private fun armExit(ctx: Context, at: Long) {
        val pi = PendingIntent.getBroadcast(ctx, 18, Intent(ctx, SafeModeReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        Alarms.inexact(ctx, at + 60_000L, pi)
    }

    /** The quiet half hour is up: if there was no crash since, back to normal, without a restart. */
    fun checkExit(ctx: Context) {
        if (!safeMode) return
        val g = Logic.crashGuard(crashes(ctx), System.currentTimeMillis())
        if (g.safe) { safeUntil = g.safeUntil; armExit(ctx, g.safeUntil); return }
        Log.i(TAG, "No crash for 30 minutes: leaving safe mode")
        safeMode = false; safeUntil = 0
        ok("crash")
        val app = ctx.applicationContext
        guard("relay") { if (!Relay.running) Relay.start(app) }
        guard("nfl check") { Rules.scheduleNflCheck(app) }
        if (app.getSystemService(PowerManager::class.java).isInteractive) guard("alerts") { Alerts.schedule(app, 1) }
        android.os.Handler(android.os.Looper.getMainLooper()).post { guard("home screen") { MainActivity.current?.leftSafeMode() } }
    }
}

/** Ends safe mode once its quiet half hour is up (see [Health.checkExit]). */
class SafeModeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = guard("safe mode") { Health.checkExit(ctx) }
}
