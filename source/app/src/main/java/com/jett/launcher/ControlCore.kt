package com.jett.launcher

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The parts of the phone control app that don't touch Android (so they're unit-tested on a
 * computer): settings merging, the wake-up plan, the sports-bar time windows, and a small
 * HTTP/1.1 reader/writer for the box's local web server.
 */
object ControlCore {

    // ------------------------------------------------------------------ settings

    /** [patch] merged into a copy of [base]: objects merge key by key, anything else replaces. */
    fun merge(base: JSONObject, patch: JSONObject): JSONObject {
        val out = JSONObject(base.toString())
        for (k in patch.keys()) {
            val pv = patch.get(k)
            val bv = out.opt(k)
            if (pv == JSONObject.NULL) out.remove(k)
            else if (pv is JSONObject && bv is JSONObject) out.put(k, merge(bv, pv))
            else out.put(k, pv)
        }
        return out
    }

    // ------------------------------------------------------------------ wake-ups

    /** One morning: turn on with [content] at [volume]; maybe switch later; maybe turn off. */
    data class Morning(
        val on: Boolean,
        val time: LocalTime,
        val content: String,          // "CNBC", or "youtube:<video id>", or "home"
        val volume: Int,              // -1 = leave as is
        val switchAt: LocalTime?, val switchTo: String, val switchVolume: Int,
        val off: LocalTime?,
    )

    private fun time(s: String?): LocalTime? = try { s?.takeIf { it.isNotBlank() }?.let { LocalTime.parse(it) } } catch (e: Exception) { null }

    fun morning(o: JSONObject?): Morning? {
        o ?: return null
        val on = o.optBoolean("on", false)
        val t = time(o.optString("time")) ?: return if (on) null else Morning(false, LocalTime.of(8, 0), "", -1, null, "", -1, null)
        // A switch or turn-off set earlier than the turn-on is ignored (it would fire before it).
        val sw = time(o.optString("switchAt")).takeIf { o.optString("switchTo").isNotBlank() && it?.isAfter(t) == true }
        return Morning(
            on = on, time = t, content = o.optString("content").ifBlank { "home" },
            volume = o.optInt("volume", -1),
            switchAt = sw, switchTo = if (sw != null) o.optString("switchTo") else "",
            switchVolume = if (sw != null) o.optInt("switchVolume", -1) else -1,
            off = time(o.optString("off"))?.takeIf { it.isAfter(t) },
        )
    }

    /**
     * What a given date looks like: a one-off for that date ("custom day" / "skip") wins over
     * that weekday's usual plan. Null = nothing that day.
     */
    fun planFor(wake: JSONObject, date: LocalDate): Morning? {
        if (!wake.optBoolean("enabled", true)) return null
        val one = wake.optJSONObject("overrides")?.optJSONObject(date.toString())
        val m = if (one != null) morning(one) else morning(wake.optJSONObject("week")?.optJSONObject(date.dayOfWeek.value.toString()))
        return m?.takeIf { it.on }
    }

    enum class Step { ON, SWITCH, OFF }
    data class Event(val step: Step, val at: ZonedDateTime, val date: LocalDate, val m: Morning)

    /**
     * The next ON, SWITCH and OFF moments after [now] (each may be null). [after] is how far
     * past [now] to look from: 0 normally; a minute when re-planning from an alarm that just
     * fired, so it isn't armed again. Looks a whole year ahead, so even a long run of skipped
     * days (a holiday) still finds the next morning.
     */
    fun nextEvents(wake: JSONObject, now: ZonedDateTime, zone: ZoneId, afterSeconds: Long = 0): Map<Step, Event> {
        val out = HashMap<Step, Event>()
        if (!wake.optBoolean("enabled", true)) return out
        for (i in 0..LOOKAHEAD_DAYS) {
            val d = now.toLocalDate().plusDays(i.toLong())
            val m = planFor(wake, d) ?: continue
            fun at(t: LocalTime) = d.atTime(t).atZone(zone)
            val cand = listOfNotNull(
                Event(Step.ON, at(m.time), d, m),
                m.switchAt?.let { Event(Step.SWITCH, at(it), d, m) },
                m.off?.let { Event(Step.OFF, at(it), d, m) },
            )
            for (e in cand) if (e.at.isAfter(now.plusSeconds(afterSeconds)) && out[e.step] == null) out[e.step] = e
            if (out.size == 3) break
        }
        return out
    }

    const val LOOKAHEAD_DAYS = 400

    /**
     * Bedtime: the next moment the TV should turn itself off. Days are evenings ("5" = Friday
     * night): a time before noon falls the next morning (Friday 00:30 means Saturday 00:30).
     */
    fun nextNightly(night: JSONObject?, now: ZonedDateTime, zone: ZoneId, afterSeconds: Long = 0): ZonedDateTime? {
        if (night == null || !night.optBoolean("on", false)) return null
        val t = time(night.optString("time")) ?: return null
        val d = days(night.optString("days", "1-7"))
        for (i in -1..8) {
            val evening = now.toLocalDate().plusDays(i.toLong())
            if (evening.dayOfWeek !in d) continue
            val at = (if (t.hour < 12) evening.plusDays(1) else evening).atTime(t).atZone(zone)
            if (at.isAfter(now.plusSeconds(afterSeconds))) return at
        }
        return null
    }

    /**
     * The nature video for [date] from [pool]: a different one each day, the same one all day
     * (so the phone's calendar can show it ahead). A pool sized a multiple of 7 drops its last
     * video, so weekday-only mornings still cycle through all of the rest.
     */
    fun rotationPick(pool: List<String>, date: LocalDate): String {
        require(pool.isNotEmpty())
        val n = if (pool.size % 7 == 0 && pool.size > 1) pool.size - 1 else pool.size
        return pool[Math.floorMod(date.toEpochDay(), n.toLong()).toInt()]
    }

    /** Drops one-off days that are already over (so the list doesn't grow forever). */
    fun pruneOverrides(wake: JSONObject, today: LocalDate): JSONObject {
        val ov = wake.optJSONObject("overrides") ?: return wake
        val keep = JSONObject()
        for (k in ov.keys()) {
            val d = try { LocalDate.parse(k) } catch (e: Exception) { null } ?: continue
            if (!d.isBefore(today)) keep.put(k, ov.get(k))
        }
        return JSONObject(wake.toString()).put("overrides", keep)
    }

    // ------------------------------------------------------------------ sports bar windows

    /**
     * Days spec "1-5", "6,7", "1-7" (1 = Monday). A part outside 1–7 is ignored before it's
     * expanded (so "1-2000000000" can't build a two-billion-long list).
     */
    fun days(spec: String): Set<DayOfWeek> = spec.take(64).split(',').flatMap { part ->
        val p = part.trim()
        try {
            if ('-' in p) {
                val (a, b) = p.split('-').map { it.trim().toInt() }
                if (a in 1..7 && b in 1..7 && a <= b) (a..b).toList() else emptyList()
            } else listOf(p.toInt())
        } catch (e: Exception) { emptyList() }
    }.filter { it in 1..7 }.map { DayOfWeek.of(it) }.toSet()

    private val DAYS_SPEC = Regex("\\s*[1-7](\\s*-\\s*[1-7])?(\\s*,\\s*[1-7](\\s*-\\s*[1-7])?)*\\s*")
    private val TIME = Regex("([01]\\d|2[0-3]):[0-5]\\d(:[0-5]\\d)?")
    private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

    // ------------------------------------------------------------------ settings check

    /**
     * Why a settings change from the phone can't be saved, or null if it's fine. Checks the
     * shape and the values (times "HH:MM", volume 0–100 or -1, day lists, sensible numbers),
     * so a bad save is turned away instead of quietly breaking the mornings. Null always means
     * "back to the default" (a whole section too) and is allowed; unknown keys are left alone.
     */
    fun settingsError(patch: JSONObject): String? {
        for (k in patch.keys()) if (k in SECTIONS && !patch.isNull(k) && patch.get(k) !is JSONObject) return "bad $k"
        patch.optJSONObject("wake")?.let { w ->
            bool(w, "enabled")?.let { return "wake.$it" }
            obj(w, "week")?.let { return "wake.$it" }
            w.optJSONObject("week")?.let { week ->
                for (d in week.keys()) {
                    if (d !in setOf("1", "2", "3", "4", "5", "6", "7")) return "wake.week.$d"
                    planError(week, d)?.let { return "wake.week.$d.$it" }
                }
            }
            obj(w, "overrides")?.let { return "wake.$it" }
            w.optJSONObject("overrides")?.let { ov ->
                for (d in ov.keys()) {
                    if (!d.matches(DATE) || (try { LocalDate.parse(d) } catch (e: Exception) { null }) == null) return "wake.overrides.$d"
                    planError(ov, d)?.let { return "wake.overrides.$d.$it" }
                }
            }
        }
        patch.optJSONObject("night")?.let { n ->
            bool(n, "on")?.let { return "night.$it" }
            time(n, "time", allowEmpty = false)?.let { return "night.$it" }
            days(n, "days")?.let { return "night.$it" }
        }
        patch.optJSONObject("bar")?.let { b ->
            int(b, "minutesBefore", 0..1440)?.let { return "bar.$it" }
            int(b, "cfbTopN", 1..25)?.let { return "bar.$it" }
            for (k in listOf("bigTen", "morningShows")) bool(b, k)?.let { return "bar.$it" }
            strings(b, "idleChannels")?.let { return "bar.$it" }
            obj(b, "leagues")?.let { return "bar.$it" }
            obj(b, "teams")?.let { return "bar.$it" }
            b.optJSONObject("teams")?.let { t -> for (k in t.keys()) strings(t, k)?.let { return "bar.teams.$it" } }
            val wins = b.opt("windows")
            if (wins != null && wins != JSONObject.NULL) {
                if (wins !is JSONArray || wins.length() > 50) return "bar.windows"
                for (i in 0 until wins.length()) {
                    val w = wins.opt(i) as? JSONObject ?: return "bar.windows.$i"
                    time(w, "start", allowEmpty = false)?.let { return "bar.windows.$i.$it" }
                    time(w, "end", allowEmpty = false)?.let { return "bar.windows.$i.$it" }
                    days(w, "days")?.let { return "bar.windows.$i.$it" }
                    strings(w, "channels")?.let { return "bar.windows.$i.$it" }
                    for (k in listOf("on", "games")) bool(w, k)?.let { return "bar.windows.$i.$it" }
                }
            }
        }
        patch.optJSONObject("alerts")?.let { a ->
            bool(a, "on")?.let { return "alerts.$it" }
            int(a, "topRank", 1..25)?.let { return "alerts.$it" }
            int(a, "footballMargin", 0..50)?.let { return "alerts.$it" }
            int(a, "hockeyMargin", 0..10)?.let { return "alerts.$it" }
        }
        patch.optJSONObject("auto")?.let { a -> for (k in a.keys()) bool(a, k)?.let { return "auto.$it" } }
        patch.optJSONObject("backdrop")?.let { b ->
            int(b, "rotateMin", 1..120)?.let { return "backdrop.$it" }
            int(b, "idleSec", 15..86_400)?.let { return "backdrop.$it" }
            int(b, "shade", 0..100)?.let { return "backdrop.$it" }
            for (k in listOf("captions", "matchTime", "favoritesOnly")) bool(b, k)?.let { return "backdrop.$it" }
            for (k in listOf("places", "hidden", "favorites")) strings(b, k, max = 5000)?.let { return "backdrop.$it" }
        }
        patch.optJSONObject("home")?.let { h ->
            bool(h, "weather")?.let { return "home.$it" }
            int(h, "sleepFrom", 0..23)?.let { return "home.$it" }
            for (k in listOf("appOrder", "hiddenApps")) strings(h, k)?.let { return "home.$it" }
        }
        return null
    }

    /** One morning plan (a weekday or a one-off date). */
    private fun planError(parent: JSONObject, key: String): String? {
        val v = parent.opt(key)
        if (v == null || v == JSONObject.NULL) return null
        val p = v as? JSONObject ?: return "plan"
        bool(p, "on")?.let { return it }
        // A morning that's on needs its turn-on time.
        if (p.optBoolean("on", false) && (absent(p, "time") || time(p, "time", allowEmpty = false) != null)) return "time"
        for (k in listOf("time", "switchAt", "off")) time(p, k, allowEmpty = true)?.let { return it }
        for (k in listOf("volume", "switchVolume")) volume(p, k)?.let { return it }
        for (k in listOf("content", "switchTo")) {
            val s = p.opt(k)
            if (s != null && s != JSONObject.NULL && (s !is String || s.length > 200)) return k
        }
        return null
    }

    private fun absent(o: JSONObject, k: String) = !o.has(k) || o.isNull(k)
    private fun bool(o: JSONObject, k: String) = if (absent(o, k) || o.get(k) is Boolean) null else k
    private fun obj(o: JSONObject, k: String) = if (absent(o, k) || o.get(k) is JSONObject) null else k
    private fun whole(o: JSONObject, k: String): Long? {
        val n = o.get(k) as? Number ?: return null
        val d = n.toDouble()
        return if (d == Math.floor(d) && !d.isInfinite()) d.toLong() else null
    }
    private fun int(o: JSONObject, k: String, range: IntRange) =
        if (absent(o, k) || whole(o, k)?.let { it in range.first..range.last } == true) null else k
    private fun volume(o: JSONObject, k: String) =
        if (absent(o, k) || whole(o, k)?.let { it == -1L || it in 0..100 } == true) null else k
    private fun time(o: JSONObject, k: String, allowEmpty: Boolean): String? {
        if (absent(o, k)) return null
        val s = o.get(k) as? String ?: return k
        return if ((allowEmpty && s.isEmpty()) || s.matches(TIME)) null else k
    }
    private fun days(o: JSONObject, k: String): String? {
        if (absent(o, k)) return null
        val s = o.get(k) as? String ?: return k
        return if (daysSpecOk(s)) null else k
    }

    /** A valid days spec: "1-5", "6,7", "1,3-4"; each range low to high ("7-1" isn't one). */
    fun daysSpecOk(s: String) = s.length <= 64 && s.matches(DAYS_SPEC) && s.split(',').all { part ->
        val ends = part.split('-').map { it.trim().toInt() }
        ends.size == 1 || ends[0] <= ends[1]
    }
    private fun strings(o: JSONObject, k: String, max: Int = 200): String? {
        if (absent(o, k)) return null
        val a = o.get(k) as? JSONArray ?: return k
        if (a.length() > max) return k
        for (i in 0 until a.length()) { val s = a.opt(i); if (s !is String || s.length > 200) return k }
        return null
    }

    // ------------------------------------------------------------------ settings change times

    /**
     * The settings a change touches, as paths: "bar.cfbTopN", "wake.week.3", "wake.overrides.2026-12-01",
     * or a whole section ("night") when it's reset. Mornings are tracked per day, everything else
     * per setting, so a change from away to Tuesday's morning doesn't clash with one made at
     * home to Friday's.
     */
    fun settingPaths(patch: JSONObject): List<String> {
        val out = ArrayList<String>()
        for (s in patch.keys()) {
            val v = patch.opt(s)
            if (v !is JSONObject) { out += s; continue }
            for (k in v.keys()) {
                val sub = v.opt(k)
                if (s == "wake" && (k == "week" || k == "overrides") && sub is JSONObject) for (d in sub.keys()) out += "$s.$k.$d"
                else out += "$s.$k"
            }
        }
        return out
    }

    private fun overlaps(a: String, b: String) = a == b || a.startsWith("$b.") || b.startsWith("$a.")

    /**
     * Splits a change made at [at] (epoch ms) into what can be applied and the paths that were
     * changed on the box more recently ([changed]: path → when), which are left out.
     */
    fun splitStale(patch: JSONObject, changed: Map<String, Long>, at: Long): Pair<JSONObject, List<String>> {
        val stale = settingPaths(patch).filter { p -> changed.any { (q, t) -> t > at && overlaps(p, q) } }
        if (stale.isEmpty()) return patch to stale
        val out = JSONObject(patch.toString())
        for (p in stale) {
            val parts = p.split('.', limit = 3)
            var o: JSONObject = out
            for (i in 0 until parts.size - 1) o = o.optJSONObject(parts[i]) ?: break
            o.remove(parts.last())
        }
        // Drop what's left empty, so nothing is "changed" by an empty object.
        fun prune(o: JSONObject) {
            for (k in o.keys().asSequence().toList()) (o.opt(k) as? JSONObject)?.let { prune(it); if (it.length() == 0) o.remove(k) }
        }
        prune(out)
        return out to stale
    }

    /**
     * Records that [paths] changed at [at]: each keeps its newest time, never later than [now]
     * (a phone clock running fast mustn't block the box's own changes). Times older than
     * [keepMs] are forgotten (relayed changes older than 12 hours are refused anyway).
     */
    fun recordChanges(changed: MutableMap<String, Long>, paths: List<String>, at: Long, now: Long, keepMs: Long = 13 * 3600_000L) {
        val t = minOf(at, now)
        for (p in paths) changed[p] = maxOf(changed[p] ?: 0L, t)
        changed.entries.removeAll { now - it.value > keepMs }
    }

    // ------------------------------------------------------------------ server gates

    /** Pairing must be sent as JSON: a web page elsewhere can't do that without asking first (CORS). */
    fun pairingAllowed(contentType: String?) = contentType?.substringBefore(';')?.trim()?.equals("application/json", true) == true

    /** Paths that take the token as ?k= (images: an <img> can't send headers). */
    val IMAGE_PATHS = setOf("/api/photo", "/api/now.jpg", "/api/appicon")

    /** The token a request carries: its header, or ?k= for images only. */
    fun token(path: String, header: String?, queryK: String?) = header ?: queryK?.takeIf { path in IMAGE_PATHS }

    /** The settings sections (each must stay an object). */
    val SECTIONS = setOf("wake", "bar", "alerts", "auto", "backdrop", "night", "home")

    /** Channels for the first custom bar window covering [now], or null if none does. */
    fun barWindow(bar: JSONObject, now: ZonedDateTime): JSONObject? {
        val arr = bar.optJSONArray("windows") ?: return null
        val t = now.toLocalTime()
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i) ?: continue
            if (!w.optBoolean("on", true)) continue
            val s = time(w.optString("start")) ?: continue
            val e = time(w.optString("end")) ?: continue
            val d = days(w.optString("days", "1-7"))
            val inside = if (s < e) now.dayOfWeek in d && !t.isBefore(s) && t.isBefore(e)
                // Overnight (22:00–02:00): the evening part counts for that day, the after-midnight
                // part for the day before (Friday's slot still runs at 1am Saturday).
                else (now.dayOfWeek in d && !t.isBefore(s)) || (now.minusDays(1).dayOfWeek in d && t.isBefore(e))
            if (inside) return w
        }
        return null
    }

    fun strings(a: JSONArray?): List<String> = a?.let { (0 until it.length()).mapNotNull { i -> it.optString(i).takeIf { s -> s.isNotBlank() } } }.orEmpty()

    // ------------------------------------------------------------------ HTTP

    /** True if JSON text nests deeper than [max] (refused before parsing: deep nesting can crash a parser). */
    fun tooDeep(json: String, max: Int = 32): Boolean {
        var depth = 0; var inStr = false; var esc = false
        for (c in json) {
            if (inStr) { if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false; continue }
            when (c) { '"' -> inStr = true; '{', '[' -> if (++depth > max) return true; '}', ']' -> depth-- }
        }
        return false
    }

    /** Is this Host header one the box should answer (its own IP, localhost, a .local name)? Blocks DNS-rebinding pages. */
    fun hostOk(host: String?): Boolean {
        host ?: return true   // old clients send none
        if (host.startsWith("[")) return true   // an IPv6 address literal
        val h = host.substringBefore(':').lowercase()
        return h == "localhost" || h.endsWith(".local") || h.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))
    }

    class Request(val method: String, val path: String, val query: Map<String, String>,
                  val headers: Map<String, String>, val body: ByteArray) {
        fun bodyText() = String(body, Charsets.UTF_8)
        fun header(name: String) = headers[name.lowercase()]
    }

    class Response(val status: Int, val type: String, val body: ByteArray, val extra: Map<String, String> = emptyMap()) {
        companion object {
            fun json(o: Any, status: Int = 200) = Response(status, "application/json; charset=utf-8", o.toString().toByteArray())
            fun text(s: String, status: Int = 200) = Response(status, "text/plain; charset=utf-8", s.toByteArray())
        }
    }

    private const val MAX_BODY = 256 * 1024

    private fun readLine(inp: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) return b.toString("ISO-8859-1").trimEnd('\r')
            b.write(c)
            if (b.size() > 8192) throw IllegalArgumentException("line too long")
        }
    }

    private fun decode(s: String) = java.net.URLDecoder.decode(s, "UTF-8")

    /** Reads one request, or null if the connection closed first. Throws on malformed input. */
    fun readRequest(inp: InputStream): Request? {
        val first = readLine(inp) ?: return null
        val parts = first.split(' ')
        require(parts.size >= 2) { "bad request line" }
        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = HashMap<String, String>()
        var lines = 0
        while (true) {
            val l = readLine(inp) ?: break
            if (l.isEmpty()) break
            require(++lines <= 100) { "too many headers" }
            val i = l.indexOf(':'); if (i <= 0) continue
            headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        require(len in 0..MAX_BODY) { "body too large" }
        val body = ByteArray(len); var off = 0
        while (off < len) { val n = inp.read(body, off, len - off); if (n < 0) break; off += n }
        val path = decode(target.substringBefore('?'))
        val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
        }
        return Request(method, path, query, headers, body)
    }

    private val REASON = mapOf(200 to "OK", 204 to "No Content", 304 to "Not Modified", 400 to "Bad Request",
        202 to "Accepted", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 410 to "Gone", 415 to "Unsupported Media Type",
        429 to "Too Many Requests", 500 to "Internal Server Error")

    fun writeResponse(out: OutputStream, r: Response) {
        val head = StringBuilder("HTTP/1.1 ${r.status} ${REASON[r.status] ?: "OK"}\r\n")
            .append("Content-Type: ${r.type}\r\n")
            .append("Content-Length: ${r.body.size}\r\n")
            .append("Connection: close\r\n")
            .append("X-Content-Type-Options: nosniff\r\n")
        for ((k, v) in r.extra) head.append("$k: $v\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1)); out.write(r.body); out.flush()
    }
}
