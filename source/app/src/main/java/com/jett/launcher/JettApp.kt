package com.jett.launcher

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper

/**
 * App-wide listener for the TV turning on/off. Lives as long as the launcher's process
 * (always, as the home app), so it works even when the box woke up inside another app.
 */
class JettApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Every part on its own: one failing must never crash-loop the home screen, and must never
        // stop the update check being planned (it's how a fixed version gets here).
        Health.init(this)
        guard("crash-loop guard") { Health.startGuard(this) }
        Rules.appContext = applicationContext
        AppSettings.app = applicationContext
        guard("update check") {
            // If Android closed the app between an alarm firing and its re-arm, restart the chain
            // (only when none is pending, so a planned check isn't moved).
            val p = getSharedPreferences("alarms", Context.MODE_PRIVATE)
            if (p.getLong("update", 0) < System.currentTimeMillis() - 2 * 60_000L) Updater.scheduleDaily(this)
        }
        guard("settings migrate") { AppSettings.migrate(applicationContext) }
        // The phone control app (served by the box on the home Wi-Fi).
        guard("control server") { ControlServer.start(applicationContext) }
        guard("relay") { Relay.init(applicationContext); if (!Health.safeMode) Relay.start(applicationContext) }
        // Started in the background (alarm, job) with the TV off: bring the home screen back so
        // Android treats the launcher as the active home app (and keeps TV-on signals flowing).
        guard("home restore") { if (!getSystemService(android.os.PowerManager::class.java).isInteractive) HomeRestore.run(this) }
        if (!Health.safeMode) guard("nfl check") {
            val p = getSharedPreferences("alarms", Context.MODE_PRIVATE)
            if (p.getLong("nfl", 0) < System.currentTimeMillis() - 2 * 60_000L) Rules.scheduleNflCheck(this)
        }
        guard("tv on/off listener") { registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    // No goAsync here: TV on/off are foreground broadcasts with a 10 s limit, and the
                    // work runs on its own thread anyway.
                    Intent.ACTION_SCREEN_ON -> {
                        guard("home return") { HomeReturn.onScreenOn(c) }
                        if (!Health.safeMode) { guard("power-on rules") { PowerOn.onWake(c) }; guard("alerts") { Alerts.schedule(c, 1) } }
                    }
                    // TV just went off: a downloaded update installs now, unseen.
                    Intent.ACTION_SCREEN_OFF -> {
                        // In a few minutes, put whatever app is open behind the home screen.
                        guard("home return") { HomeReturn.onScreenOff(c) }
                        guard("wake-up stop") { WakeUp.onScreenOff(c) }
                        // Hold a wakelock so the box doesn't suspend mid-install. Never let this
                        // crash the app (it's the TV-on listener too).
                        guard("screen-off install") {
                            val wl = c.getSystemService(android.os.PowerManager::class.java)
                                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "jett:update")
                            wl.acquire(3 * 60_000L)
                            Thread {
                                try { Updater.installIfReady(c) } catch (t: Throwable) { }
                                finally { if (wl.isHeld) wl.release() }
                            }.start()
                        }
                    }
                }
            }
        }, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }) }
    }
}

/** On each TV power-on: Saturday GameDay, Sunday RedZone, night games, playoffs. */
object PowerOn {
    @Volatile private var lastHandled = 0L

    /** Never hold the TV-on broadcast for this (it has a 10 s limit): all work is on a thread. */
    fun onWake(ctx: Context) {
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        // Only when the TV is actually on.
        if (!pm.isInteractive) return
        val now = System.currentTimeMillis()
        if (now - lastHandled < 30_000) return   // one check per power-on
        lastHandled = now
        val app = ctx.applicationContext
        Thread { try { check(app, pm, now) } catch (t: Throwable) { android.util.Log.w("JettApp", "power-on rules", t) } }.start()
    }

    private fun check(app: Context, pm: android.os.PowerManager, now: Long) {
        // Wi-Fi can take a few seconds to come back after wake; retry briefly.
        var target: AutoTarget? = null
        val started = System.currentTimeMillis()
        for (attempt in 0 until 4) {
            if (attempt > 0 && System.currentTimeMillis() - started > 30_000) break
            Rules.lastFetchFailed = false
            target = try { Rules.current() } catch (e: Exception) { null }
            // Only retry when ESPN couldn't be reached (Wi-Fi still reconnecting after wake).
            if (target != null || !Rules.lastFetchFailed) break
            Thread.sleep(4000)
        }
        target ?: return
        // Already offered (or dismissed with Back) today: don't ask again.
        if (Rules.alreadyDone(app, target, Rules.today())) return
        // TV turned back off while we were checking: offer it next time instead.
        if (!pm.isInteractive || System.currentTimeMillis() - now > 60_000) return
        try { Updater.refreshIfOlder(app, 20 * 60_000L) } catch (e: Exception) { }
        Rules.markDone(app, target, Rules.today())   // so the Sunday poller doesn't repeat it
        Handler(Looper.getMainLooper()).post { Rules.showCountdown(app, target) }
    }
}
