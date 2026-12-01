package com.jett.launcher

import java.io.IOException
import java.io.InputStream

/**
 * Small decisions with no Android in them, kept apart so they're unit-tested on a computer:
 * stale alarms, the TV remote's message framing, the relay's "run it or not", pairing lockouts,
 * the box's network, and the update crash-loop guard.
 */
object Logic {

    // ------------------------------------------------------------------ alarms

    /** How far from its planned minute a wake alarm may fire and still act. */
    const val ALARM_SLACK_MS = 10 * 60_000L
    /** The same for an inexact alarm (no exact-alarm permission): Android may batch it later. */
    const val INEXACT_SLACK_MS = 30 * 60_000L

    /**
     * True if an alarm planned for [plannedAt] (epoch ms) firing at [now] is stale: Android held
     * it (deep sleep, a reboot) or the clock jumped, so the 8:00 wake-up mustn't run at 9:40.
     * Alarms armed before planned times were recorded (0) are trusted.
     */
    fun alarmStale(plannedAt: Long, now: Long, slackMs: Long = ALARM_SLACK_MS) =
        plannedAt > 0 && Math.abs(now - plannedAt) > slackMs

    // ------------------------------------------------------------------ Samsung remote (websocket)

    class Frame(val opcode: Int, val data: ByteArray)

    /** Largest message the TV's remote ever needs to send us (its hello is a few hundred bytes). */
    const val MAX_FRAME = 1 shl 20

    /**
     * One websocket frame from [inp], or null at end of stream. Throws IOException on a frame
     * longer than [max] (a broken or hostile answer must not make us allocate gigabytes).
     */
    fun readFrame(inp: InputStream, max: Int = MAX_FRAME): Frame? {
        val b0 = inp.read(); if (b0 < 0) return null
        val b1 = inp.read(); if (b1 < 0) return null
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = ((byte(inp) shl 8) or byte(inp)).toLong()
        else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or byte(inp).toLong() } }
        if (len < 0 || len > max) throw IOException("frame too long: $len")
        val mask = if (b1 and 0x80 != 0) ByteArray(4) { byte(inp).toByte() } else null
        val data = ByteArray(len.toInt()); var off = 0
        while (off < data.size) { val n = inp.read(data, off, data.size - off); if (n < 0) return null; off += n }
        if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
        return Frame(b0 and 0x0F, data)
    }

    private fun byte(inp: InputStream): Int { val c = inp.read(); if (c < 0) throw IOException("closed"); return c }

    /** HTTP response headers up to the blank line, at most [max] bytes; null if cut short or too long. */
    fun readHead(inp: InputStream, max: Int = 8192): String? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val c = inp.read(); if (c < 0) return null
            head.append(c.toChar())
            if (head.length > max) return null
        }
        return head.toString()
    }

    // ------------------------------------------------------------------ the box's network

    /**
     * The /24 to search for the TV ("192.168.1") and the network's broadcast address, from the
     * box's own IPv4 [addr] and its [prefix] length. A bigger network than /24 is still only
     * searched in the box's own /24 (65,000 probes would take far too long).
     */
    fun subnet(addr: ByteArray, prefix: Int): Pair<String, String> {
        require(addr.size == 4)
        val ip = addr.fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFF) }
        val p = prefix.coerceIn(0, 32)
        val mask = if (p == 0) 0L else (0xFFFFFFFFL shl (32 - p)) and 0xFFFFFFFFL
        val bcast = (ip and mask) or (mask.inv() and 0xFFFFFFFFL)
        fun dotted(v: Long) = (3 downTo 0).joinToString(".") { ((v shr (it * 8)) and 0xFF).toString() }
        return dotted(ip).substringBeforeLast('.') to dotted(bcast)
    }

    // ------------------------------------------------------------------ which TV

    /** A device found on the network: its address and what its info page (port 8001) said, if anything. */
    data class TvInfo(val ip: String, val mac: String?, val id: String?, val model: String?, val on: Boolean = false)

    private fun macEq(a: String?, b: String?) = !a.isNullOrBlank() && !b.isNullOrBlank() &&
        a.replace("-", ":").equals(b.replace("-", ":"), ignoreCase = true)

    /**
     * Is [d] our TV? Once the TV's identity is known ([knownMac] / [knownId]) only a device with
     * the same Wi-Fi hardware address or id is (another Samsung on the network, a neighbour's
     * TV on a shared network, must never get our key presses). With no identity yet (first
     * set-up), any device that answers like a Samsung TV (has an address or id) will do.
     */
    fun acceptTv(d: TvInfo, knownMac: String?, knownId: String?): Boolean {
        if (!knownMac.isNullOrBlank() || !knownId.isNullOrBlank())
            return macEq(d.mac, knownMac) || (!knownId.isNullOrBlank() && d.id == knownId)
        return !d.mac.isNullOrBlank() || !d.id.isNullOrBlank()
    }

    /**
     * From everything a network search found, our TV: only ones passing [acceptTv]; among those,
     * one that says it's on first (when re-learning, the owner is looking at the new TV), then
     * one whose model matches [modelHint].
     */
    fun chooseTv(found: List<TvInfo>, knownMac: String?, knownId: String?, modelHint: String?): TvInfo? {
        fun model(t: TvInfo) = !modelHint.isNullOrBlank() && t.model?.contains(modelHint, ignoreCase = true) == true
        return found.filter { acceptTv(it, knownMac, knownId) }
            .sortedWith(compareByDescending<TvInfo> { it.on }.thenByDescending { model(it) }).firstOrNull()
    }

    /**
     * No saved address answered a power check: which address the search ([find] result
     * [foundIp]) offers that hasn't been asked yet, or null.
     */
    fun askAfterMiss(foundIp: String?, asked: List<String>) = foundIp?.takeIf { it !in asked }

    /**
     * At most one "check your phone's clock" answer per request, and one a minute overall: each
     * answer costs one of the relay's 250 messages a day, and re-posted copies mustn't burn them.
     */
    class ReplyLimiter(private val minGapMs: Long = 60_000L) {
        private val ids = LinkedHashSet<String>()
        private var lastAt = Long.MIN_VALUE / 2
        @Synchronized fun allow(id: String, now: Long): Boolean {
            if (id in ids || now - lastAt < minGapMs) return false
            ids += id; if (ids.size > 200) ids.remove(ids.first())
            lastAt = now
            return true
        }
    }

    enum class AtAddress { OURS, OTHER, NONE }

    /**
     * Who's at a saved address? Its info page decides when it answers ([info], see [acceptTv]):
     * our TV or another device. With no info page, the sound service answering ([volumeAnswers])
     * is only trusted at the address our TV was last confirmed at ([verifiedIp]).
     */
    fun atAddress(ip: String, info: TvInfo?, volumeAnswers: Boolean, verifiedIp: String?, knownMac: String?, knownId: String?) = when {
        info != null -> if (acceptTv(info, knownMac, knownId)) AtAddress.OURS else AtAddress.OTHER
        volumeAnswers && ip == verifiedIp -> AtAddress.OURS
        else -> AtAddress.NONE
    }

    /** "TV not found on the network": no answer at all for more than a day, at least 5 times in a row. */
    fun tvMissing(firstMissAt: Long, misses: Int, now: Long) = misses >= 5 && firstMissAt > 0 && now - firstMissAt > 24 * 3600_000L

    // ------------------------------------------------------------------ relay

    /**
     * RUN; REJECT (too old, phone told) / REJECT_SILENT (too old, nobody listening); DUPLICATE
     * (already ran); REPLAY (an old sealed request re-posted later: ignored); CLOCK (just
     * relayed, but the phone's sealed time is far off: its clock is wrong, so it's told so).
     */
    enum class Verdict { RUN, REJECT, REJECT_SILENT, DUPLICATE, REPLAY, CLOCK }

    /** Past the age a relayed request may still run at (or more than 10 minutes in the future). */
    fun tooOld(ageMs: Long, write: Boolean) = ageMs > (if (write) 12 * 3600_000L else 3 * 60_000L) || ageMs < -10 * 60_000L

    /**
     * When a relayed request was made, for ordering it against changes made on the box: the
     * relay's own receive time ([relayTime], epoch ms, 0 if missing) when there is one, as that
     * doesn't depend on the phone's clock; else the phone's [sentAt]. Never later than [now].
     * Ordering only: the relay's time isn't sealed, so it never decides whether a request runs.
     */
    fun relayTime(relayTime: Long, sentAt: Long, now: Long) = minOf(if (relayTime > 0) relayTime else sentAt, now)

    /** How far the relay's receive time may be from the phone's sealed time before it's taken as a replay. */
    const val RELAY_SKEW_MS = 10 * 60_000L
    /** Request ids are remembered at least as long as a request can be accepted (12 h + 10 min ahead + margin). */
    const val RELAY_REMEMBER_MS = 12 * 3600_000L + 20 * 60_000L

    /**
     * What to do with a request from the anywhere relay. Its age comes from [sentAt], the phone's
     * time sealed inside it (the only time an outsider can't change). Settings changes may run up
     * to 12 hours late; other actions only within 3 minutes (a 9am "turn on" mustn't run at noon).
     * A copy re-posted later is refused: the relay's receive time ([relayAt], unsealed, 0 if
     * missing) must be within 10 minutes of [sentAt], and each id runs only once ([duplicate]).
     * A refusal is answered while the phone could still be listening (so it shows an error
     * instead of "asleep"), but not later: each answer costs one of the relay's 250 messages a day.
     * (Settings changes that clash with a newer change made on the box are sorted out per
     * setting: see ControlCore.splitStale.)
     */
    fun relayVerdict(now: Long, sentAt: Long, relayAt: Long, write: Boolean, noReply: Boolean, duplicate: Boolean): Verdict {
        if (duplicate) return Verdict.DUPLICATE
        if (relayAt > 0 && Math.abs(relayAt - sentAt) > RELAY_SKEW_MS) {
            // The relay got it just now: the phone that sent it has a wrong clock (or someone
            // re-posted an old one now; either way it never runs). Got it long ago: a replay.
            return if (now - relayAt in -RELAY_SKEW_MS..15 * 60_000L) Verdict.CLOCK else Verdict.REPLAY
        }
        val age = now - sentAt
        if (!tooOld(age, write)) return Verdict.RUN
        return if (noReply || age > 15 * 60_000L) Verdict.REJECT_SILENT else Verdict.REJECT
    }

    /**
     * Should the outcome of a relayed request be kept as "the last change from away" (shown on
     * the phone when it wasn't applied)? Only for changes (a settings save or an action that does
     * something, not a remote key press or a volume reading), never for reads like /api/state, and
     * never for duplicates, replays or a wrong phone clock (the phone is told that directly).
     */
    fun rememberRelay(method: String, path: String, action: String?, verdict: Verdict): Boolean {
        if (method != "POST" || verdict !in setOf(Verdict.RUN, Verdict.REJECT, Verdict.REJECT_SILENT)) return false
        return path == "/api/settings" || (path == "/api/action" && action != null && action !in setOf("key", "getVolume"))
    }

    /**
     * Records that request [id] (sent at [sentAt]) has run, in [done] (id → sent time), and
     * forgets ids too old to be accepted anyway. False if it had already run.
     */
    fun firstRun(done: MutableMap<String, Long>, id: String, sentAt: Long, now: Long): Boolean {
        if (done.containsKey(id)) return false
        done.entries.removeAll { now - it.value > RELAY_REMEMBER_MS }
        done[id] = sentAt
        return true
    }

    /** The whole plan for one relayed request: whether it runs, what to answer, and its time for ordering. */
    data class RelayPlan(val verdict: Verdict, val orderAt: Long, val refusalStatus: Int?, val answerAfterRun: Boolean,
                         val refusal: String? = null)

    /** [relayVerdict] plus the run-once memory [done]: a request that runs is recorded there. */
    fun relayPlan(now: Long, sentAt: Long, relayAt: Long, write: Boolean, noReply: Boolean, done: MutableMap<String, Long>, id: String): RelayPlan {
        val v = relayVerdict(now, sentAt, relayAt, write, noReply, done.containsKey(id))
        if (v == Verdict.RUN) firstRun(done, id, sentAt, now)
        val status = if (v == Verdict.REJECT || (v == Verdict.CLOCK && !noReply)) 410 else null
        val why = when (v) { Verdict.CLOCK -> "clock"; Verdict.REJECT, Verdict.REJECT_SILENT -> "too old"; else -> null }
        return RelayPlan(v, relayTime(relayAt, sentAt, now), status, v == Verdict.RUN && !noReply && now - sentAt <= 2 * 60_000L, why)
    }

    // ------------------------------------------------------------------ TV power while pressing keys

    enum class Gate { GO, WAIT, STOP }

    /** What the TV's power answers so far add up to (see [powerGate]). */
    data class PowerSeen(val seenOn: Boolean = false, val standbys: Int = 0)

    /**
     * May volume keys be pressed now, given the TV's latest power answer [state] ("on",
     * "standby", anything else or null = unknown), what was seen before, and how long ago
     * ([elapsedMs]) the attempt started? A key press to a TV in standby can switch it on, so:
     *  - "on": go.
     *  - unknown (no answer, a blip): press nothing this time, but keep trying.
     *  - "standby" before the TV was ever seen on: it may still be starting up, so wait, until
     *    [graceMs] has passed; then stop.
     *  - "standby" after it was seen on: stop at the second one in a row (one odd answer while
     *    the TV is busy isn't enough).
     */
    fun powerGate(state: String?, seen: PowerSeen, elapsedMs: Long, graceMs: Long): Pair<Gate, PowerSeen> = when (state) {
        "on" -> Gate.GO to PowerSeen(true, 0)
        "standby" -> {
            val next = seen.copy(standbys = seen.standbys + 1)
            val stop = if (seen.seenOn) next.standbys >= 2 else elapsedMs >= graceMs
            (if (stop) Gate.STOP else Gate.WAIT) to next
        }
        else -> Gate.WAIT to seen
    }

    // ------------------------------------------------------------------ pairing

    /** [count] halved for every [halfLifeMs] since the last failure at [lastAt]. */
    fun decayed(count: Int, lastAt: Long, now: Long, halfLifeMs: Long = 6 * 3600_000L): Int {
        if (count <= 0 || now <= lastAt) return maxOf(count, 0)
        val halvings = (now - lastAt) / halfLifeMs
        return if (halvings >= 31) 0 else count shr halvings.toInt()
    }

    /**
     * Guessing protection for pairing: every 5 wrong codes burn the code on screen; 10 lock
     * pairing (10 min, then 20, 40 … up to a day). Both counts fade (halve every 6 hours without a
     * wrong code), so a few typos spread over weeks never add up to a lockout.
     */
    class PairLock {
        var bad = 0; private set
        var lockouts = 0; private set
        var lastBadAt = 0L; private set
        var lockedUntil = 0L; private set

        fun locked(now: Long) = now < lockedUntil

        /** A wrong code at [now]; true if the code on screen should be thrown away. */
        fun wrong(now: Long): Boolean {
            bad = decayed(bad, lastBadAt, now) + 1
            lockouts = decayed(lockouts, lastBadAt, now)
            lastBadAt = now
            if (bad >= 10) {
                lockedUntil = now + minOf(10 * 60_000L shl lockouts, 24 * 3600_000L)
                lockouts = minOf(lockouts + 1, 8); bad = 0
                return true
            }
            return bad % 5 == 0
        }

        fun success() { bad = 0; lockouts = 0 }
    }

    // ------------------------------------------------------------------ crash-loop guard

    /** This many real crashes this close together mean a crash loop. */
    const val LOOP_WINDOW_MS = 10 * 60_000L
    const val LOOP_CRASHES = 3
    /** Safe mode ends by itself once this long has passed without a crash. */
    const val SAFE_QUIET_MS = 30 * 60_000L

    /**
     * From the times of real crashes (wall clock, this version only): the ones still worth
     * keeping, whether the app should be in safe mode now, and when safe mode would end by
     * itself (0 if not in it). Normal restarts (alarms, Android freeing memory, adb) aren't
     * crashes and never count.
     */
    data class Guard(val keep: List<Long>, val safe: Boolean, val safeUntil: Long)

    fun crashGuard(crashes: List<Long>, now: Long): Guard {
        val keep = crashes.filter { now - it in 0 until LOOP_WINDOW_MS + SAFE_QUIET_MS }.sorted()
        val loop = keep.indices.any { i -> i + LOOP_CRASHES - 1 < keep.size && keep[i + LOOP_CRASHES - 1] - keep[i] < LOOP_WINDOW_MS }
        val until = (keep.lastOrNull() ?: 0L) + SAFE_QUIET_MS
        val safe = loop && now < until
        return Guard(keep, safe, if (safe) until else 0L)
    }

    // ------------------------------------------------------------------ updates

    /** Should version [remote] from the feed be downloaded? */
    fun wantUpdate(remote: Int, local: Long, apk: String, alreadyHave: Boolean, fails: Int) =
        remote > local && apk.startsWith("https://") && !alreadyHave && fails < 3

    /** Per-version bookkeeping keys (fails_57, asks_57, strikeAt_57) for versions older than [local]: safe to drop. */
    fun oldVersionKeys(keys: Collection<String>, local: Long) = keys.filter { k ->
        listOf("fails_", "asks_", "strikeAt_").any { k.startsWith(it) } &&
            (k.substringAfter('_').toLongOrNull()?.let { it < local } ?: false)
    }

    /**
     * Should the weather service's saved forecast address be looked up again? Yes when it says
     * the address is wrong (an HTTP 4xx like 404 or 410, but not 429 "slow down"), or after
     * [failuresInARow] failures of any kind (3 or more).
     */
    fun forgetForecastUrl(httpCode: Int?, failuresInARow: Int) =
        (httpCode != null && httpCode in 400..499 && httpCode != 429) || failuresInARow >= 3

    /** True if something recorded at [at] (epoch ms) is older than [days]. */
    fun expired(at: Long, now: Long, days: Int = 30) = now - at > days * 24 * 3600_000L
}
