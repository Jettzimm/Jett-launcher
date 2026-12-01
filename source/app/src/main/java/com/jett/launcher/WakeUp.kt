package com.jett.launcher

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.time.ZonedDateTime

/**
 * Scheduled wake-ups, set in the phone app (Settings "wake"): each weekday has its own plan
 * (turn on at a time with a channel or a nature video at a volume, optionally switch to
 * another channel at a set time and volume, optionally turn off), and any date can have a
 * one-off plan or be skipped. Only turns on while the TV is off, so it never interrupts you.
 * The switch and the turn-off only happen if the TV is still on from that wake-up (turn it
 * off and on yourself and it's left alone).
 */
object WakeUp {
    private const val TAG = "JettWake"
    private const val PREFS = "updater"

    /** The old feed list is no longer used (the phone app owns the schedule); kept harmless. */
    fun onFeed(ctx: Context, json: String) { schedule(ctx) }

    private fun pi(ctx: Context, code: Int, extra: Intent.() -> Unit = {}) = PendingIntent.getBroadcast(ctx, code,
        Intent(ctx, WakeUpReceiver::class.java).apply(extra),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // An alarm clock: the most dependable way to wake a sleeping box at an exact minute.
    private fun arm(ctx: Context, at: ZonedDateTime, p: PendingIntent) = Alarms.clock(ctx, at.toInstant().toEpochMilli(), p)

    /**
     * Every alarm carries its planned time, so one delivered late (see [Logic.alarmStale]) is
     * ignored, and whether it could be exact: an inexact one (no exact-alarm permission) is
     * allowed more slack before it counts as late.
     */
    @Volatile private var exactNow = true
    private fun Intent.planned(at: ZonedDateTime) = putExtra("at", at.toInstant().toEpochMilli()).putExtra("exact", exactNow)

    /** The next on / switch / off, from the phone app's schedule. */
    fun upcoming(ctx: Context, afterSeconds: Long = 0) =
        ControlCore.nextEvents(AppSettings.wake(), ZonedDateTime.now(Config.ZONE), Config.ZONE, afterSeconds)

    /** Bedtime: the next automatic turn-off at night, or null. */
    fun nextNight(afterSeconds: Long = 0) =
        ControlCore.nextNightly(AppSettings.section("night"), ZonedDateTime.now(Config.ZONE), Config.ZONE, afterSeconds)

    /**
     * Arms the next turn-on, switch, turn-off and bedtime (or clears them). [afterSeconds]: an
     * alarm that just fired passes a minute so the same moment isn't armed again.
     */
    fun schedule(ctx: Context, afterSeconds: Long = 0) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        exactNow = Alarms.canExact(ctx)
        val next = upcoming(ctx, afterSeconds)
        nextNight(afterSeconds)?.let { arm(ctx, it, pi(ctx, 16) { action = ACTION_NIGHT; planned(it) }) }
            ?: am.cancel(pi(ctx, 16) { action = ACTION_NIGHT })
        next[ControlCore.Step.ON]?.let { e ->
            arm(ctx, e.at, pi(ctx, 12) { action = ACTION_ON; putExtra("channel", e.m.content); putExtra("volume", e.m.volume); putExtra("date", e.date.toString()); planned(e.at) })
            Log.i(TAG, "Next wake-up ${e.at} → ${e.m.content}")
        } ?: am.cancel(pi(ctx, 12) { action = ACTION_ON })
        next[ControlCore.Step.SWITCH]?.let { e ->
            arm(ctx, e.at, pi(ctx, 15) { action = ACTION_SWITCH; putExtra("channel", e.m.switchTo); putExtra("volume", e.m.switchVolume); planned(e.at) })
        } ?: am.cancel(pi(ctx, 15) { action = ACTION_SWITCH })
        next[ControlCore.Step.OFF]?.let { e -> arm(ctx, e.at, pi(ctx, 13) { action = ACTION_OFF; planned(e.at) }) }
            ?: am.cancel(pi(ctx, 13) { action = ACTION_OFF })
    }

    /**
     * One wake-up in progress (its volume, tuning and "press OK" steps). Turning the TV off,
     * by anyone, ends it: none of its later steps may touch the TV again (Nov 30: the morning's
     * leftover volume presses and OK presses kept switching the TV back on after it was
     * turned off, four times in a minute).
     */
    private val session = java.util.concurrent.atomic.AtomicLong(0)

    /** Starts a new wake-up (cancelling any earlier one) and returns its id. */
    fun begin(): Long = session.incrementAndGet()

    /** True while wake-up [id] is the current one and the TV hasn't been turned off since. */
    fun alive(id: Long) = session.get() == id

    /** "Turn on" / "Try my morning now" from the phone app. */
    fun wakeNow(ctx: Context, content: String, volume: Int) {
        val app = ctx.applicationContext
        if (app.getSystemService(PowerManager::class.java).isInteractive) {
            val id = begin()
            // Box awake. If the TV itself is off (the box can outlast it), turn it on over Wi-Fi first.
            if (SamsungTv.powerState(app) != "on") { SamsungTv.wake(app); Thread.sleep(4000) }
            if (!alive(id)) return
            setVolume(app, volume, id) { openAndPlay(app, content, id) }
            return
        }
        Thread { try { SamsungTv.wake(app) } catch (t: Throwable) { Log.w(TAG, "Wi-Fi wake failed", t) } }.start()   // alongside the box's own HDMI wake-up
        // From the phone: not a scheduled morning, so the 9:00 switch and 11:00 off don't apply to it.
        app.startActivity(Intent(app, WakeUpActivity::class.java).putExtra("channel", content).putExtra("volume", volume)
            .putExtra("scheduled", false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
    }

    /** After waking: let the TV power up and switch input, set the volume, then tune. */
    fun runSequence(app: Context, channel: String, volume: Int, scheduled: Boolean = true) {
        val id = begin()
        Handler(Looper.getMainLooper()).postDelayed({
            if (!alive(id)) { Log.i(TAG, "TV turned off before tuning: wake-up stopped"); return@postDelayed }
            if (scheduled) app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("wokeAt", System.currentTimeMillis()).apply()
            setVolume(app, volume, id) {
                if (!alive(id)) { Log.i(TAG, "TV turned off: not tuning $channel"); return@setVolume }
                Log.i(TAG, "Tuning $channel")
                openAndPlay(app, channel, id)
            }
        }, 5_000)
    }

    fun armTest(ctx: Context, at: ZonedDateTime, channel: String, volume: Int) {
        exactNow = Alarms.canExact(ctx)
        arm(ctx, at, pi(ctx, 14) { action = ACTION_ON; putExtra("channel", channel); putExtra("volume", volume); planned(at) })
    }

    /**
     * Opens a channel or video, then makes sure it actually plays: YouTube sometimes stops on its
     * "Who's watching?" screen. If nothing is playing a few seconds later, presses OK once
     * (picks the highlighted account, which is the last one used); checks again, and tries
     * once more. Never presses anything while sound is playing, so it can't pause a video.
     */
    fun openAndPlay(app: Context, target: String, id: Long = begin()) {
        val opened = try { Router.openTarget(app, target) } catch (e: Exception) { Log.w(TAG, "Tune failed", e); false }
        Log.i(TAG, "Tuned $target: $opened")
        if (!target.startsWith("youtube:")) return
        val am = app.getSystemService(android.media.AudioManager::class.java)
        val pm = app.getSystemService(PowerManager::class.java)
        Thread {
            try {
                repeat(2) { attempt ->
                    Thread.sleep(if (attempt == 0) 10_000 else 8_000)
                    // Nothing playing because the TV was turned off is not the account screen: a key
                    // press then would switch the TV back on. Only press while the TV is really on.
                    if (!alive(id) || !pm.isInteractive) { Log.i(TAG, "TV turned off: no OK press"); return@Thread }
                    if (am.isMusicActive) { Log.i(TAG, "Playing"); return@Thread }
                    if (SamsungTv.powerState(app) != "on" || !alive(id)) { Log.i(TAG, "TV not on: no OK press"); return@Thread }
                    Log.i(TAG, "Nothing playing (account screen?): pressing OK")
                    SamsungTv.pressKey(app, "KEY_ENTER")
                }
            } catch (t: Throwable) { Log.w(TAG, "OK press failed", t) }
        }.start()
    }

    const val ACTION_ON = "com.jett.launcher.WAKE_ON"
    const val ACTION_OFF = "com.jett.launcher.WAKE_OFF"
    const val ACTION_SWITCH = "com.jett.launcher.WAKE_SWITCH"
    const val ACTION_NIGHT = "com.jett.launcher.WAKE_NIGHT"

    /** The TV was switched off (by anyone): a later turn-off time no longer applies. */
    fun onScreenOff(ctx: Context) {
        session.incrementAndGet()   // ends any wake-up still in progress
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("wokeAt").apply()
    }

    /**
     * Sets the TV's volume to [percent] before the channel starts (Samsung remote over Wi-Fi,
     * checked against the TV's own reading). The box's own volume stays at full. [done] is
     * always called on the main thread, within about 45 seconds, whether or not the volume could
     * be set; at 45 seconds the volume attempt itself is called off too. [graceMs]: how long a
     * TV that's still starting up may not answer as "on" before it's taken to be off.
     */
    fun setVolume(ctx: Context, percent: Int, id: Long = begin(), graceMs: Long = 25_000, done: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        try {
            val am = ctx.getSystemService(android.media.AudioManager::class.java)
            val s = android.media.AudioManager.STREAM_MUSIC
            // Turning the box down instead makes everything near-silent at any TV volume.
            if (!am.isVolumeFixed) am.setStreamVolume(s, am.getStreamMaxVolume(s), 0)
        } catch (t: Throwable) { Log.w(TAG, "Box volume", t) }
        if (percent < 0) { main.post(done); return }
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        val finish = { if (once.compareAndSet(false, true)) main.post(done) }
        val job = SamsungTv.requestVolume(ctx, percent, graceMs = graceMs) { alive(id) }
        main.postDelayed({
            if (!once.get()) {
                Log.w(TAG, "Volume took too long; tuning anyway"); job.cancel()
                if (alive(id)) Health.error("wake", "the wake-up volume couldn't be set in time")
            }
            finish()
        }, 45_000)
        Thread {
            // Only a real failure is worth a note (not one stopped because the TV was turned off).
            val outcome = try { job.result.get() } catch (t: Throwable) { Log.w(TAG, "Volume failed", t); null }
            when {
                outcome == SamsungTv.Outcome.SET -> Health.ok("wake")
                outcome == SamsungTv.Outcome.FAILED && alive(id) -> Health.error("wake", "the wake-up volume couldn't be set")
            }
            finish()
        }.start()
    }
}

class WakeUpReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        guard("wake plan") { WakeUp.schedule(ctx, afterSeconds = 2) }   // arm the next ones first (not this one again)
        // Delivered long after its planned minute (the clock jumped, or Android held it): only re-plan.
        val planned = intent.getLongExtra("at", 0)
        val slack = if (intent.getBooleanExtra("exact", true)) Logic.ALARM_SLACK_MS else Logic.INEXACT_SLACK_MS
        if (Logic.alarmStale(planned, System.currentTimeMillis(), slack)) {
            Log.w("JettWake", "Ignoring ${intent.action} planned for ${java.time.Instant.ofEpochMilli(planned)}: too late")
            return
        }
        guard("wake alarm") { act(ctx, intent) }
    }

    private fun act(ctx: Context, intent: Intent) {
        val on = ctx.getSystemService(PowerManager::class.java).isInteractive
        val prefs = ctx.getSharedPreferences("updater", Context.MODE_PRIVATE)
        when (intent.action) {
            WakeUp.ACTION_ON -> {
                val channel = intent.getStringExtra("channel").orEmpty()
                if (channel.isEmpty()) return
                val volume = intent.getIntExtra("volume", -1)
                if (on) {
                    // The box is awake, but that doesn't mean the TV is: the box can stay awake after
                    // the TV is turned off (Nov 16: it did, and the morning was skipped). Ask the TV.
                    val done = goAsync()
                    Thread {
                        try {
                            val state = SamsungTv.powerState(ctx)
                            if (state == "on") { Log.i("JettWake", "TV already on: leaving it alone"); return@Thread }
                            Log.i("JettWake", "Box awake but TV is ${state ?: "not answering"}: turning it on for $channel")
                            SamsungTv.wake(ctx)
                            ctx.startActivity(Intent(ctx, WakeUpActivity::class.java).putExtra("channel", channel)
                                .putExtra("volume", volume).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                        } catch (t: Throwable) { Log.w("JettWake", "Couldn't wake", t); Health.error("wake", "couldn't wake: ${t.message}") } finally { done.finish() }
                    }.start()
                    return
                }
                Log.i("JettWake", "Waking for $channel")
                // Also over Wi-Fi, in case the TV ignores the box's HDMI wake-up signal.
                Thread { try { SamsungTv.wake(ctx) } catch (t: Throwable) { Log.w("JettWake", "Wi-Fi wake failed", t) } }.start()
                try {
                    // Belt and braces: a screen wake lock also turns the box on where allowed.
                    @Suppress("DEPRECATION")
                    ctx.getSystemService(PowerManager::class.java).newWakeLock(
                        PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "jett:wake").acquire(20_000)
                } catch (e: Exception) { Log.w("JettWake", "Wake lock refused", e) }
                try {
                    ctx.startActivity(Intent(ctx, WakeUpActivity::class.java).putExtra("channel", channel)
                        .putExtra("volume", intent.getIntExtra("volume", -1))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                } catch (e: Exception) { Log.w("JettWake", "Couldn't wake", e); Health.error("wake", "couldn't start the wake-up screen: ${e.message}") }
            }
            WakeUp.ACTION_SWITCH -> {
                // e.g. 9am: from the morning nature video to CNBC, only if still on from the wake-up.
                val woke = prefs.getLong("wokeAt", 0)
                val ch = intent.getStringExtra("channel").orEmpty()
                if (!(on && ch.isNotEmpty() && woke > 0 && System.currentTimeMillis() - woke < 12 * 3600_000L)) return
                val app = ctx.applicationContext
                val done = goAsync()
                Thread {
                    try {
                        // The box can outlast the TV: only switch a TV that is really on (volume keys
                        // or a channel change sent to one in standby can switch it back on).
                        val state = SamsungTv.powerState(app)
                        if (state != "on") {
                            Log.i("JettWake", "TV is ${state ?: "not answering"}: not switching to $ch")
                            // Off ("standby") is fine: it was turned off. No answer at all is worth a note.
                            if (state == null) Health.error("wake", "the switch to $ch was skipped: the TV didn't answer")
                            return@Thread
                        }
                        Log.i("JettWake", "Switching to $ch")
                        val id = WakeUp.begin()
                        // New volume first (if one is set), then the new channel.
                        WakeUp.setVolume(app, intent.getIntExtra("volume", -1), id, graceMs = 0) {
                            if (WakeUp.alive(id)) WakeUp.openAndPlay(app, ch, id)
                        }
                    } catch (t: Throwable) { Log.w("JettWake", "Switch failed", t) } finally { done.finish() }
                }.start()
            }
            WakeUp.ACTION_NIGHT -> {
                // Bedtime: if the TV is still on, a 5-minute sleep timer with a heads-up on screen.
                if (on && Sleep.minutesLeft(ctx) !in 1..5) {
                    Sleep.set(ctx, 5)
                    Handler(Looper.getMainLooper()).post { Router.toast(ctx.applicationContext, "Bedtime — the TV turns off in 5 minutes") }
                }
            }
            WakeUp.ACTION_OFF -> {
                // Only if it's still on from this morning's wake-up (within the last 12 hours).
                val woke = prefs.getLong("wokeAt", 0)
                if (on && woke > 0 && System.currentTimeMillis() - woke < 12 * 3600_000L) {
                    prefs.edit().remove("wokeAt").apply()
                    // Off the main thread: without the sleep permission it asks the TV whether it's on
                    // before pressing its power key (see Sleep.sleepNow).
                    val done = goAsync()
                    Thread {
                        try { if (!Sleep.sleepNow(ctx)) Log.w("JettWake", "Couldn't turn off") }
                        catch (t: Throwable) { Log.w("JettWake", "Turn-off failed", t) } finally { done.finish() }
                    }.start()
                }
            }
        }
    }
}

/**
 * Invisible screen that turns the box (and over HDMI-CEC the TV) on. The rest (volume, then the
 * channel) runs app-wide, so the home screen coming back on wake can't cancel it.
 */
class WakeUpActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        WakeUp.runSequence(applicationContext, intent.getStringExtra("channel").orEmpty(), intent.getIntExtra("volume", -1),
            intent.getBooleanExtra("scheduled", true))
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1500)
    }
}

/**
 * Test from a computer: `adb shell am broadcast -a com.jett.launcher.TEST_WAKE -n com.jett.launcher/.WakeTestReceiver --ei delay 90`
 * then turn the TV off; it should come back on CNBC after [delay] seconds. Only adb can send it.
 */
class WakeTestReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val delay = intent.getIntExtra("delay", 90).coerceIn(20, 3600)
        val ch = intent.getStringExtra("channel") ?: "CNBC"
        val at = ZonedDateTime.now(Config.ZONE).plusSeconds(delay.toLong())
        WakeUp.armTest(ctx, at, ch, intent.getIntExtra("volume", 10))
        Log.i("JettWake", "Test wake at $at → $ch")
    }
}

/**
 * Test the volume alone, from a computer, with the TV on:
 * `adb shell am broadcast -a com.jett.launcher.TEST_VOLUME -n com.jett.launcher/.VolumeTestReceiver --ei volume 10`
 * The first time, the TV asks to allow "Jett Home": choose Allow.
 */
class VolumeTestReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val v = intent.getIntExtra("volume", 10)
        val app = ctx.applicationContext
        Thread {
            try { Log.i("JettSamsung", "Test volume $v: " + SamsungTv.requestVolume(app, v, graceMs = 0).result.get()) }
            catch (t: Throwable) { Log.w("JettSamsung", "Test volume failed", t) }
        }.start()
    }
}
