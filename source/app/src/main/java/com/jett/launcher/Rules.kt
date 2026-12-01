package com.jett.launcher

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/** Something the TV should be showing right now. */
data class AutoTarget(val id: String, val title: String, val channel: String, val link: String? = null)

object Rules {

    private val ZONE: ZoneId = Config.ZONE
    private val DATE = DateTimeFormatter.BASIC_ISO_DATE

    /** What should be on right now, or null. Does network calls — call off the main thread. */
    fun current(now: ZonedDateTime = ZonedDateTime.now(ZONE)): AutoTarget? {
        for (r in Config.POWER_ON_RULES) {
            if (now.dayOfWeek == r.day && now.hour >= r.startHour && now.hour < r.endHour) {
                // GameDay only on college-football Saturdays (not in April).
                if (r.id == "gameday" && (!AppSettings.autoOn("gameday") || Morning.mode(now) !== Config.COLLEGE_SATURDAY)) continue
                return AutoTarget(r.id, r.title, r.channel)
            }
        }
        return nflTarget(now)
    }

    /** Set when the last ESPN fetch failed (so power-on knows whether retrying could help). */
    @Volatile var lastFetchFailed = false

    /** Real games only: regular season and playoffs; no preseason, no Pro Bowl. */
    fun counts(g: Game) = (g.seasonType == 2 || g.seasonType == 3) &&
        g.homeAbbr !in PRO_BOWL && g.awayAbbr !in PRO_BOWL
    private val PRO_BOWL = setOf("AFC", "NFC")

    /**
     * Today's NFL games (Eastern date), or null if ESPN couldn't be reached. Before 3am this
     * also includes last night's games that are still being played (overtime past midnight).
     * Last night's games are skipped if there's no time left before [deadline] (epoch ms).
     */
    fun nflGamesToday(now: ZonedDateTime, deadline: Long = Long.MAX_VALUE): List<Game>? {
        val nfl = Config.LEAGUES.first { it.key == "nfl" }
        fun day(d: java.time.LocalDate) = Sports.fetchLeague(nfl, DATE.format(d))
            .filter { it.start.atZone(ZONE).toLocalDate() == d && counts(it) }
        return try {
            val today = day(now.toLocalDate())
            if (now.hour < 3 && System.currentTimeMillis() + FETCH_MS < deadline)
                day(now.toLocalDate().minusDays(1)).filter { it.state == "in" } + today else today
        } catch (e: Exception) { lastFetchFailed = true; null }
    }

    /** About the longest one ESPN or Prime lookup takes (connect + read timeouts). */
    const val FETCH_MS = 16_000L

    private fun isNight(g: Game, now: ZonedDateTime) = g.start.atZone(ZONE).hour >= Config.NIGHT_GAME_HOUR ||
        g.start.atZone(ZONE).toLocalDate().isBefore(now.toLocalDate())   // last night's, past midnight
    private fun isSundayAfternoon(g: Game) =
        g.start.atZone(ZONE).dayOfWeek == Config.NFL_SUNDAY && g.start.atZone(ZONE).hour in 12..17

    /** Among games about to start: the Dolphins' first, then the earliest. (A live game is never
     *  interrupted, even for the Dolphins — it stays the target until it ends.) */
    private val PICK = compareByDescending<Game> { it.pinned }.thenBy { it.start }
    /** Live games: the one that started first stays (ties → the Dolphins). */
    private val LIVE_PICK = compareBy<Game> { it.start }.thenByDescending { it.pinned }

    /** Games today that can trigger a switch: playoffs, Sunday afternoon (RedZone), night games. */
    fun watched(today: List<Game>, now: ZonedDateTime) = today.filter { it.seasonType == 3 || isNight(it, now) || isSundayAfternoon(it) }

    /** The channel to switch to: a YouTube TV network if any, else the first listed (Prime etc.). */
    /** Prime-only game (e.g. Thursday night): a direct link to it, when Prime's search finds it. */
    @Volatile var appContext: Context? = null
    private fun primeLink(g: Game, deadline: Long): String? {
        val ctx = appContext ?: return null
        if (System.currentTimeMillis() + FETCH_MS > deadline) return null   // no time left: Prime just opens
        if (!Prime.isPrime(g) || channelOf(g, "") .let { Router.appForNetwork(it, null) } == "yttv") return null
        return Prime.gtiFor(ctx, g)?.let { Prime.link(it) }
    }

    private fun channelOf(g: Game, default: String): String {
        val nets = g.nationalNetworks
        return Router.normalize(nets.firstOrNull { Router.appForNetwork(it, null) == "yttv" } ?: nets.firstOrNull() ?: default)
    }

    /**
     * What the NFL rules want on right now, or null.
     * Playoffs: each game on its own channel. Sundays: RedZone, then the night game.
     * Thursday / Monday / any other night game: its channel from just before kickoff.
     * [deadline] (epoch ms): a Prime link lookup that wouldn't finish by then is skipped.
     */
    fun nflTarget(now: ZonedDateTime, gamesToday: List<Game>? = null, deadline: Long = Long.MAX_VALUE): AutoTarget? {
        val today = gamesToday ?: nflGamesToday(now, deadline) ?: return null
        val nowI = now.toInstant()
        fun startsWithin(g: Game, minutes: Long) = g.state == "in" || (g.state == "pre" && g.start.isBefore(nowI.plusSeconds(minutes * 60)))

        // Playoff days (no RedZone): follow each game. While one is live it stays the target
        // (never pulled away mid-game); the next game takes over once it's over.
        if (today.any { it.seasonType == 3 }) {
            if (!AppSettings.autoOn("playoffs")) return null
            val playoff = today.filter { it.seasonType == 3 }
            val g = (playoff.filter { it.state == "in" }.minWithOrNull(LIVE_PICK)
                ?: playoff.filter { startsWithin(it, Config.PLAYOFF_SWITCH_MINUTES_BEFORE) }.minWithOrNull(PICK))
                ?: return null
            val ch = channelOf(g, "CBS")
            return AutoTarget("playoff_${g.id}", "${g.awayAbbr} @ ${g.homeAbbr} on $ch", ch, primeLink(g, deadline))
        }
        // Sunday afternoon: RedZone while any afternoon game is still on (but not while a London
        // morning game is still being played — that one finishes first).
        if (now.dayOfWeek == Config.NFL_SUNDAY && now.hour >= Config.REDZONE_START_HOUR &&
            today.any { isSundayAfternoon(it) && it.state != "post" }
        ) {
            if (today.any { it.state == "in" && it.start.atZone(ZONE).hour < 12 }) return null
            if (AppSettings.autoOn("redzone")) return AutoTarget("redzone", "NFL RedZone", Config.REDZONE_CHANNEL)
            return null
        }

        // Night game. Sundays switch as soon as RedZone ends (the pregame show); other nights just
        // before kickoff. Monday doubleheader: a live game stays the target (game 1 is never
        // interrupted); once it ends, the next one is offered.
        val night = today.filter { isNight(it, now) && it.state != "post" }
        // A late-afternoon game still going (Saturday 5pm, Thanksgiving/Christmas OT): don't pull
        // you off it before it ends; the night game is offered as soon as it does.
        if (today.any { !isNight(it, now) && it.state == "in" }) return null
        if (!AppSettings.autoOn("nightGames")) return null
        val g = (night.filter { it.state == "in" }.minWithOrNull(LIVE_PICK)
            ?: (if (now.dayOfWeek == Config.NFL_SUNDAY && now.hour >= Config.REDZONE_START_HOUR) night
                else night.filter { startsWithin(it, Config.NIGHT_SWITCH_MINUTES_BEFORE) }).minWithOrNull(PICK))
            ?: return null
        val ch = channelOf(g, g.localNetworks.firstOrNull() ?: "NBC")
        return AutoTarget("night_${g.id}", "${g.awayAbbr} @ ${g.homeAbbr} on $ch", ch, primeLink(g, deadline))
    }

    // ------------------------------------------------------------- alarms
    const val ACTION_NFL_CHECK = "com.jett.launcher.NFL_CHECK"

    /** Re-plans the NFL checks (called on launcher start and boot): one check in a minute. */
    fun scheduleNflCheck(ctx: Context) = schedule(ctx, ZonedDateTime.now(ZONE).plusMinutes(1))

    /** Tomorrow's (or today's, if still ahead) daily check. */
    fun scheduleDailyCheck(ctx: Context, now: ZonedDateTime) {
        var next = now.withHour(Config.NFL_DAILY_CHECK_HOUR).withMinute(0).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        schedule(ctx, next)
    }

    fun schedule(ctx: Context, at: ZonedDateTime) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            ctx, 1, Intent(ctx, RuleAlarmReceiver::class.java).setAction(ACTION_NFL_CHECK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val t = at.toInstant().toEpochMilli()
        ctx.getSharedPreferences("alarms", Context.MODE_PRIVATE).edit().putLong("nfl", t).apply()
        if (Health.safeMode) { am.cancel(pi); return }
        Alarms.exact(ctx, t, pi)
    }

    // Remembers what we've already offered so we never offer the same thing twice. GameDay and
    // RedZone are once per day; a specific game (night_/playoff_<id>) is once ever ("once@<date>",
    // the date only so it can be forgotten a month later), so a game that runs past midnight
    // isn't offered again.
    private fun once(target: AutoTarget) = target.id.startsWith("night_") || target.id.startsWith("playoff_")
    private fun sessionKey(target: AutoTarget, sessionKey: String) = if (once(target)) "once@$sessionKey" else sessionKey

    fun alreadyDone(ctx: Context, target: AutoTarget, sessionKey: String): Boolean {
        val v = ctx.getSharedPreferences("rules", Context.MODE_PRIVATE).getString("done_${target.id}", null) ?: return false
        return if (once(target)) v.startsWith("once") else v == sessionKey
    }

    fun unmark(ctx: Context, id: String) {
        ctx.getSharedPreferences("rules", Context.MODE_PRIVATE).edit().remove("done_$id").apply()
    }

    fun markDone(ctx: Context, target: AutoTarget, sessionKey: String) {
        val prefs = ctx.getSharedPreferences("rules", Context.MODE_PRIVATE)
        val e = prefs.edit().putString("done_${target.id}", sessionKey(target, sessionKey))
        // Forget anything offered more than 30 days ago (one entry per game would grow forever).
        val today = LocalDate.now(ZONE)
        for ((k, v) in prefs.all) {
            if (!k.startsWith("done_") || k == "done_${target.id}" || v !is String) continue
            if (v == "once") { e.putString(k, "once@$today"); continue }   // from older versions: dated now
            val d = try { LocalDate.parse(v.substringAfter('@')) } catch (x: Exception) { null }
            if (d == null || d.isBefore(today.minusDays(30))) e.remove(k)
        }
        e.apply()
    }

    fun today() = LocalDate.now(ZONE).toString()

    fun showCountdown(ctx: Context, target: AutoTarget) {
        // In safe mode (repeated crashes) the auto-switch stays off.
        if (Health.safeMode) return
        try {
            ctx.startActivity(
                Intent(ctx, CountdownActivity::class.java)
                    .putExtra("title", target.title)
                    .putExtra("channel", target.channel)
                    .putExtra("id", target.id)
                    .putExtra("link", target.link)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            // Android refused to open it from the background (overlay permission lost?): say so in health.
            android.util.Log.w("JettRules", "Countdown refused", e)
            Health.error("autoswitch", "couldn't show the switch to ${target.title}: ${e.message}")
        }
    }
}

/**
 * NFL checks: once a day at noon; on days with watched games, every 5 minutes from shortly
 * before the first kickoff until the last watched game ends. Off days cost one small request.
 */
open class RuleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // The exported receiver only takes the system's boot signal; our own alarms go to the
        // private RuleAlarmReceiver, so no other app can trigger checks.
        val ok = if (this is RuleAlarmReceiver) intent.action == Rules.ACTION_NFL_CHECK
                 else intent.action == Intent.ACTION_BOOT_COMPLETED
        if (!ok || Health.safeMode) return
        val pending = goAsync()
        // One deadline for everything below (ESPN, the feed, Prime): Android allows a background
        // broadcast about a minute. What doesn't fit is skipped and tried on the next check.
        val deadline = System.currentTimeMillis() + 40_000
        Thread {
            val now = ZonedDateTime.now(Config.ZONE)
            val day = now.toLocalDate().toString()
            try {
                HomeRestore.run(ctx)   // self-heal if Android had killed the launcher
                val today = Rules.nflGamesToday(now, deadline)
                if (today == null) {   // offline: try again soon
                    Rules.schedule(ctx, now.plusMinutes(10)); return@Thread
                }
                val target = Rules.nflTarget(now, today, deadline)
                val awake = ctx.getSystemService(PowerManager::class.java).isInteractive
                if (target != null && awake && !Rules.alreadyDone(ctx, target, day)) {
                    if (System.currentTimeMillis() + Rules.FETCH_MS < deadline)
                        try { Updater.refreshIfOlder(ctx, 20 * 60_000L) } catch (e: Exception) { }
                    Rules.markDone(ctx, target, day)
                    Handler(Looper.getMainLooper()).post { Rules.showCountdown(ctx, target) }
                }
                val left = Rules.watched(today, now).filter { it.state != "post" }
                if (left.isEmpty()) { Rules.scheduleDailyCheck(ctx, now); return@Thread }
                // Poll every 5 min while something's live; otherwise wake ~40 min before the next kickoff.
                val soon = now.plusMinutes(5)
                val nextKick = left.filter { it.state == "pre" }.minOfOrNull { it.start }?.atZone(Config.ZONE)?.minusMinutes(40)
                val live = left.any { it.state == "in" } || (now.dayOfWeek == Config.NFL_SUNDAY && now.hour >= Config.REDZONE_START_HOUR)
                Rules.schedule(ctx, if (live || nextKick == null || nextKick.isBefore(soon)) soon else nextKick)
            } catch (t: Throwable) {
                guard("nfl check") { Rules.schedule(ctx, now.plusMinutes(10)) }
            } finally { pending.finish() }
        }.start()
    }
}

/** Private (not exported) target for the NFL-check alarms. */
class RuleAlarmReceiver : RuleReceiver()

/** "Switching to RedZone in 10… press Back to stay." */
class CountdownActivity : Activity() {
    companion object { @Volatile var showing = false }

    private val handler = Handler(Looper.getMainLooper())
    private var remaining = Config.COUNTDOWN_SECONDS
    private lateinit var countText: TextView
    private var channel = ""

    private lateinit var titleText: TextView

    override fun onNewIntent(intent: Intent) {
        // A newer switch while one is showing: show that one instead, from 10 again.
        super.onNewIntent(intent); setIntent(intent)
        channel = intent.getStringExtra("channel").orEmpty()
        titleText.text = "Switching to ${intent.getStringExtra("title").orEmpty()}"
        handler.removeCallbacksAndMessages(null); remaining = Config.COUNTDOWN_SECONDS; tick()
    }

    override fun onResume() { super.onResume(); showing = true }
    override fun onPause() { super.onPause(); showing = false }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        channel = intent.getStringExtra("channel").orEmpty()
        val title = intent.getStringExtra("title").orEmpty()
        val dp = resources.displayMetrics.density

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((48 * dp).toInt(), (32 * dp).toInt(), (48 * dp).toInt(), (32 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xE6121418.toInt()); cornerRadius = 28 * dp }
        }
        titleText = TextView(this).apply {
            text = "Switching to $title"; setTextColor(Color.WHITE); textSize = 30f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); gravity = Gravity.CENTER
        }
        card.addView(titleText)
        countText = TextView(this).apply {
            setTextColor(0xFFBFC6D4.toInt()); textSize = 20f; gravity = Gravity.CENTER
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        card.addView(countText)
        card.addView(TextView(this).apply {
            text = "OK  go now     ·     BACK  stay here"
            setTextColor(0x99FFFFFF.toInt()); textSize = 15f; gravity = Gravity.CENTER
            setPadding(0, (18 * dp).toInt(), 0, 0)
        })
        val root = LinearLayout(this).apply { gravity = Gravity.CENTER; addView(card) }
        setContentView(root)
        tick()
    }

    private fun tick() {
        if (remaining <= 0) { go(); return }
        countText.text = "in $remaining…"
        remaining--
        handler.postDelayed({ tick() }, 1000)
    }

    private fun go() {
        handler.removeCallbacksAndMessages(null)
        val link = intent.getStringExtra("link")
        if (link == null || !Prime.open(this, link)) Router.openChannel(this, channel)
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { go(); return true }
            KeyEvent.KEYCODE_BACK -> { handler.removeCallbacksAndMessages(null); finish(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        super.onStop()
        // Home pressed during the countdown: cancel, don't switch from the background.
        if (!isFinishing) {
            handler.removeCallbacksAndMessages(null)
            // TV turned off mid-countdown (not your choice): offer it again next time.
            if (!getSystemService(PowerManager::class.java).isInteractive)
                intent.getStringExtra("id")?.let { Rules.unmark(this, it) }
            finish()
        }
    }

    override fun onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy() }
}

/**
 * Wakes the app at the start of each power-on window (e.g. Saturday 9:00) so the TV-on
 * listener is definitely running, even if Android had closed the app in the background.
 * Shows nothing itself.
 */
object WindowAlarm {
    fun scheduleNext(ctx: Context) {
        val now = ZonedDateTime.now(Config.ZONE)
        val next = Config.POWER_ON_RULES.map { r ->
            var t = now.with(java.time.temporal.TemporalAdjusters.nextOrSame(r.day))
                .withHour(r.startHour).withMinute(0).withSecond(0).withNano(0)
            if (!t.isAfter(now)) t = t.plusWeeks(1)
            t
        }.minOrNull() ?: return
        val pi = android.app.PendingIntent.getBroadcast(ctx, 11, Intent(ctx, WindowAlarmReceiver::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        Alarms.exact(ctx, next.toInstant().toEpochMilli(), pi)
    }
}

class WindowAlarmReceiver : BroadcastReceiver() {
    // Receiving this starts the app process (JettApp registers the TV-on listener); then re-arm.
    override fun onReceive(ctx: Context, intent: Intent) {
        guard("power-on windows") { WindowAlarm.scheduleNext(ctx) }
        guard("home restore") { HomeRestore.run(ctx) }   // make sure the TV-on listener is truly live for this window
    }
}
