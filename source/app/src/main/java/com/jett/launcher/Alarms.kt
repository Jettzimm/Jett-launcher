package com.jett.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log

/**
 * Every alarm in the app goes through here. Exact alarms need a permission on Android 12+
 * that a system update can take away; without it this falls back to an inexact alarm (a few
 * minutes late beats never), and a refused alarm never crashes the caller.
 */
object Alarms {
    private const val TAG = "JettAlarms"

    fun canExact(ctx: Context): Boolean = try {
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    } catch (e: Throwable) { false }

    /** At [at] (epoch ms), even in deep sleep; exact when allowed. */
    fun exact(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) { inexact(ctx, at, pi) }
    }

    /** Around [at], even in deep sleep (Android may batch it a few minutes). */
    fun inexact(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
        catch (e: Exception) {
            Log.w(TAG, "Alarm refused", e)
            try { am.set(AlarmManager.RTC_WAKEUP, at, pi) } catch (x: Exception) { Log.w(TAG, "Alarm refused twice", x) }
        }
    }

    /** An alarm clock: the most dependable way to wake a sleeping box at an exact minute. */
    fun clock(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (canExact(ctx)) am.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), pi) else exact(ctx, at, pi)
        } catch (e: SecurityException) { exact(ctx, at, pi) }
    }

    /**
     * Re-plans every alarm from the current clock (after the time or time zone changed, or a
     * boot). Each one on its own, so one failing can't stop the rest.
     */
    fun replanAll(ctx: Context) {
        val app = ctx.applicationContext
        guard("wake plan") { WakeUp.schedule(app) }
        guard("sleep timer") { Sleep.rearm(app) }
        guard("update check") { Updater.scheduleDaily(app) }
        guard("power-on windows") { WindowAlarm.scheduleNext(app) }
        if (!Health.safeMode) {
            guard("nfl check") { Rules.scheduleNflCheck(app) }
            guard("relay") { Relay.armCatchUp(app) }
            if (app.getSystemService(PowerManager::class.java).isInteractive) guard("alerts") { Alerts.schedule(app, 1) }
        }
    }
}

/** Runs [block], logging (never throwing) anything that goes wrong: start-up must never crash-loop. */
inline fun guard(what: String, block: () -> Unit) {
    try { block() } catch (t: Throwable) { Log.w("Jett", "Failed: $what", t); Health.error(what, t) }
}

/** The box's clock or time zone changed: every planned time needs working out again. */
class TimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIME_CHANGED && intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        Log.i("JettAlarms", "Clock changed (${intent.action}): re-planning alarms")
        Alarms.replanAll(ctx)
    }
}
