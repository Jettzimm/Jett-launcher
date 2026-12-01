package com.jett.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class ControlCoreTest {
    private val ny = ZoneId.of("America/New_York")

    private fun day(on: Boolean, time: String = "08:00") = JSONObject().put("on", on).put("time", time)
        .put("content", "youtube:FxAgAyZYXJ8").put("volume", 15)
        .put("switchAt", "09:00").put("switchTo", "CNBC").put("switchVolume", 10).put("off", "11:00")

    private fun wake(overrides: JSONObject = JSONObject()) = JSONObject().put("enabled", true)
        .put("week", JSONObject().apply { for (d in 1..7) put(d.toString(), day(d <= 5)) })
        .put("overrides", overrides)

    // 2026-11-05 is a Thursday.
    private val thu = LocalDate.of(2026, 11, 5)

    @Test fun mergeObjectsDeepAndReplacesLists() {
        val base = JSONObject().put("a", JSONObject().put("x", 1).put("y", 2)).put("l", JSONArray(listOf(1, 2)))
        val m = ControlCore.merge(base, JSONObject().put("a", JSONObject().put("y", 3)).put("l", JSONArray(listOf(9))))
        assertEquals(1, m.getJSONObject("a").getInt("x"))
        assertEquals(3, m.getJSONObject("a").getInt("y"))
        assertEquals(1, m.getJSONArray("l").length())
        assertEquals(2, base.getJSONObject("a").getInt("y"))   // base untouched
    }

    @Test fun mergeNullRemovesKey() {
        val m = ControlCore.merge(JSONObject().put("o", JSONObject().put("k", 1)),
            JSONObject().put("o", JSONObject().put("k", JSONObject.NULL)))
        assertFalse(m.getJSONObject("o").has("k"))
    }

    @Test fun weekdayPlanAndWeekendOff() {
        val w = wake()
        val m = ControlCore.planFor(w, thu)!!
        assertEquals(LocalTime.of(8, 0), m.time)
        assertEquals("youtube:FxAgAyZYXJ8", m.content)
        assertEquals(15, m.volume); assertEquals("CNBC", m.switchTo); assertEquals(10, m.switchVolume)
        assertNull(ControlCore.planFor(w, thu.plusDays(2)))   // Saturday off
    }

    @Test fun customDayAndSkipOverrideTheWeek() {
        val ov = JSONObject().put(thu.plusDays(1).toString(), day(true, "06:30"))
            .put(thu.plusDays(4).toString(), JSONObject().put("on", false))   // skip Monday
        val w = wake(ov)
        assertEquals(LocalTime.of(6, 30), ControlCore.planFor(w, thu.plusDays(1))!!.time)
        assertNull(ControlCore.planFor(w, thu.plusDays(4)))
        assertNotNull(ControlCore.planFor(w, thu.plusDays(5)))
    }

    @Test fun disabledMeansNothing() {
        assertNull(ControlCore.planFor(wake().put("enabled", false), thu))
    }

    @Test fun nextEventsFromThursdayNight() {
        val now = ZonedDateTime.of(thu.atTime(23, 0), ny)
        val e = ControlCore.nextEvents(wake(), now, ny)
        assertEquals(ZonedDateTime.of(thu.plusDays(1).atTime(8, 0), ny), e[ControlCore.Step.ON]!!.at)
        assertEquals(ZonedDateTime.of(thu.plusDays(1).atTime(9, 0), ny), e[ControlCore.Step.SWITCH]!!.at)
        assertEquals(ZonedDateTime.of(thu.plusDays(1).atTime(11, 0), ny), e[ControlCore.Step.OFF]!!.at)
    }

    @Test fun nextEventsMidMorningSkipsPastSteps() {
        val now = ZonedDateTime.of(thu.atTime(8, 30), ny)
        val e = ControlCore.nextEvents(wake(), now, ny)
        assertEquals(thu.plusDays(1), e[ControlCore.Step.ON]!!.date)     // today's 8:00 has passed
        assertEquals(thu, e[ControlCore.Step.SWITCH]!!.date)             // 9:00 today still ahead
        assertEquals(thu, e[ControlCore.Step.OFF]!!.date)
    }

    @Test fun skippingFridayJumpsToMonday() {
        val w = wake(JSONObject().put(thu.plusDays(1).toString(), JSONObject().put("on", false)))
        val e = ControlCore.nextEvents(w, ZonedDateTime.of(thu.atTime(23, 0), ny), ny)
        assertEquals(thu.plusDays(4), e[ControlCore.Step.ON]!!.date)
    }

    @Test fun noSwitchWhenNoChannel() {
        val d = day(true).put("switchTo", "")
        val m = ControlCore.morning(d)!!
        assertNull(m.switchAt)
    }

    @Test fun pruneDropsPastDays() {
        val w = wake(JSONObject().put("2026-11-01", JSONObject().put("on", false)).put("2026-11-09", JSONObject().put("on", false)))
        val p = ControlCore.pruneOverrides(w, thu)
        assertFalse(p.getJSONObject("overrides").has("2026-11-01"))
        assertTrue(p.getJSONObject("overrides").has("2026-11-09"))
    }

    @Test fun barWindowsIncludingOvernight() {
        val bar = JSONObject().put("windows", JSONArray()
            .put(JSONObject().put("name", "Morning news").put("days", "1-5").put("start", "06:00").put("end", "09:00")
                .put("channels", JSONArray(listOf("CNBC", "CNN"))))
            .put(JSONObject().put("name", "Late").put("days", "1-7").put("start", "23:00").put("end", "02:00")
                .put("channels", JSONArray(listOf("ESPN")))))
        assertEquals("Morning news", ControlCore.barWindow(bar, ZonedDateTime.of(thu.atTime(7, 0), ny))!!.getString("name"))
        assertNull(ControlCore.barWindow(bar, ZonedDateTime.of(thu.atTime(9, 0), ny)))
        assertNull(ControlCore.barWindow(bar, ZonedDateTime.of(thu.plusDays(2).atTime(7, 0), ny)))   // Saturday
        assertEquals("Late", ControlCore.barWindow(bar, ZonedDateTime.of(thu.atTime(1, 30), ny))!!.getString("name"))
        assertEquals("Late", ControlCore.barWindow(bar, ZonedDateTime.of(thu.atTime(23, 30), ny))!!.getString("name"))
    }

    @Test fun overnightWindowBelongsToTheEvening() {
        val bar = JSONObject().put("windows", JSONArray().put(JSONObject().put("name", "Fri late").put("days", "5")
            .put("start", "22:00").put("end", "02:00").put("channels", JSONArray(listOf("ESPN")))))
        val fri = thu.plusDays(1)
        assertNotNull(ControlCore.barWindow(bar, ZonedDateTime.of(fri.atTime(23, 0), ny)))
        assertNotNull(ControlCore.barWindow(bar, ZonedDateTime.of(fri.plusDays(1).atTime(1, 0), ny)))   // Sat 1am
        assertNull(ControlCore.barWindow(bar, ZonedDateTime.of(fri.atTime(1, 0), ny)))                  // Fri 1am = Thursday night
    }

    @Test fun switchOrOffBeforeTurnOnIgnored() {
        val m = ControlCore.morning(day(true, "10:00"))!!   // switch 9:00, off 11:00
        assertNull(m.switchAt); assertEquals(LocalTime.of(11, 0), m.off)
    }

    @Test fun refreshRightBeforeWakeKeepsIt() {
        val now = ZonedDateTime.of(thu.atTime(7, 59, 50), ny)
        assertEquals(thu, ControlCore.nextEvents(wake(), now, ny)[ControlCore.Step.ON]!!.date)
        assertEquals(thu.plusDays(1), ControlCore.nextEvents(wake(), ZonedDateTime.of(thu.atTime(8, 0, 1), ny), ny, 60)[ControlCore.Step.ON]!!.date)
    }

    @Test fun bedtimeAfterMidnightIsNextMorning() {
        val night = JSONObject().put("on", true).put("time", "00:30").put("days", "5")   // Friday night
        val at = ControlCore.nextNightly(night, ZonedDateTime.of(thu.atTime(12, 0), ny), ny)!!
        assertEquals(ZonedDateTime.of(thu.plusDays(2).atTime(0, 30), ny), at)               // Sat 00:30
        val late = JSONObject().put("on", true).put("time", "23:00").put("days", "1-7")
        assertEquals(ZonedDateTime.of(thu.atTime(23, 0), ny), ControlCore.nextNightly(late, ZonedDateTime.of(thu.atTime(12, 0), ny), ny))
        assertNull(ControlCore.nextNightly(JSONObject().put("on", false), ZonedDateTime.of(thu.atTime(12, 0), ny), ny))
    }

    @Test fun jsonDepth() {
        assertTrue(ControlCore.tooDeep("{\"a\":".repeat(40) + "1" + "}".repeat(40)))
        assertFalse(ControlCore.tooDeep("""{"a":{"b":[1,2,{"c":"{{{{"}]}}"""))
    }

    @Test fun hosts() {
        assertTrue(ControlCore.hostOk("192.168.1.250:8765")); assertTrue(ControlCore.hostOk("jett.local"))
        assertFalse(ControlCore.hostOk("evil.example.com:8765"))
    }

    @Test fun rotationDiffersDailyAndWeekdaysReachAll() {
        val pool = (1..13).map { "v$it" }
        val mon = LocalDate.of(2026, 11, 16)
        val days = (0 until 13 * 7).map { mon.plusDays(it.toLong()) }
        assertTrue(days.zipWithNext().all { (a, b) -> ControlCore.rotationPick(pool, a) != ControlCore.rotationPick(pool, b) })
        val weekdays = days.filter { it.dayOfWeek.value <= 5 }.map { ControlCore.rotationPick(pool, it) }.toSet()
        assertEquals(pool.toSet(), weekdays)
        // a pool that's a multiple of 7 drops its last one so weekdays still cycle
        val p14 = (1..14).map { "v$it" }
        assertEquals(13, days.filter { it.dayOfWeek.value <= 5 }.map { ControlCore.rotationPick(p14, it) }.toSet().size)
    }

    @Test fun daysSpec() {
        assertEquals(5, ControlCore.days("1-5").size)
        assertEquals(2, ControlCore.days("6,7").size)
        assertEquals(0, ControlCore.days("x").size)
    }

    @Test fun longSkipStillFindsTheNextMorning() {
        // Two weeks off (holiday): every weekday skipped from Friday for 14 days.
        val ov = JSONObject()
        for (i in 1..14) ov.put(thu.plusDays(i.toLong()).toString(), JSONObject().put("on", false))
        val e = ControlCore.nextEvents(wake(ov), ZonedDateTime.of(thu.atTime(23, 0), ny), ny)
        assertEquals(thu.plusDays(15), e[ControlCore.Step.ON]!!.date)   // Friday two weeks on
        assertEquals(ZonedDateTime.of(thu.plusDays(15).atTime(11, 0), ny), e[ControlCore.Step.OFF]!!.at)
        // A one-off morning months ahead, with every weekday off, is still found.
        val week = JSONObject().apply { for (d in 1..7) put(d.toString(), JSONObject().put("on", false)) }
        val far = thu.plusDays(200)
        val w = JSONObject().put("enabled", true).put("week", week).put("overrides", JSONObject().put(far.toString(), day(true)))
        assertEquals(far, ControlCore.nextEvents(w, ZonedDateTime.of(thu.atTime(9, 0), ny), ny)[ControlCore.Step.ON]!!.date)
        assertTrue(ControlCore.nextEvents(w.put("enabled", false), ZonedDateTime.of(thu.atTime(9, 0), ny), ny).isEmpty())
    }

    @Test fun daysRangesAreClamped() {
        val t = System.nanoTime()
        assertEquals(0, ControlCore.days("1-2000000000").size)   // refused, not expanded
        assertTrue(System.nanoTime() - t < 1_000_000_000L)
        assertEquals(0, ControlCore.days("0-3").size)
        assertEquals(4, ControlCore.days("3-5, 7").size)
        assertEquals(0, ControlCore.days("5-2").size)
        assertEquals(7, ControlCore.days("1-7").size)
    }

    @Test fun settingsValidation() {
        assertNull(ControlCore.settingsError(AppSettings.defaults()))
        // What the phone app actually sends
        val plan = JSONObject().put("on", true).put("time", "08:00").put("content", "youtube:rotate").put("volume", 15)
            .put("switchAt", "").put("switchTo", "").put("switchVolume", -1).put("off", "")
        assertNull(ControlCore.settingsError(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("1", plan))
            .put("overrides", JSONObject().put("2026-12-01", JSONObject().put("on", false)).put("2026-12-02", JSONObject.NULL)))))
        assertNull(ControlCore.settingsError(JSONObject().put("backdrop", JSONObject().put("shade", 40).put("idleSec", 120))))
        assertNull(ControlCore.settingsError(JSONObject().put("night", JSONObject().put("days", "1-5,7").put("time", "00:30"))))
        assertNull(ControlCore.settingsError(JSONObject().put("home", JSONObject().put("sleepFrom", JSONObject.NULL))))   // back to default
        fun bad(p: JSONObject) = assertNotNull(p.toString(), ControlCore.settingsError(p))
        bad(JSONObject().put("wake", "off"))
        assertNull(ControlCore.settingsError(JSONObject().put("night", JSONObject.NULL)))   // a whole section back to default
        bad(JSONObject().put("night", JSONObject().put("days", "7-1")))                    // backwards range
        bad(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("2", JSONObject().put("on", true)))))   // on, but no time
        bad(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("2", JSONObject().put("on", true).put("time", "")))))
        assertNull(ControlCore.settingsError(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("2", JSONObject().put("on", false))))))
        bad(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("1", JSONObject(plan.toString()).put("volume", 101)))))
        bad(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("1", JSONObject(plan.toString()).put("time", "25:00")))))
        bad(JSONObject().put("wake", JSONObject().put("week", JSONObject().put("8", plan))))
        bad(JSONObject().put("wake", JSONObject().put("overrides", JSONObject().put("tomorrow", plan))))
        bad(JSONObject().put("wake", JSONObject().put("overrides", JSONObject().put("2026-02-30", plan))))
        bad(JSONObject().put("wake", JSONObject().put("enabled", "yes")))
        bad(JSONObject().put("night", JSONObject().put("days", "1-2000000000")))
        bad(JSONObject().put("night", JSONObject().put("time", "")))
        bad(JSONObject().put("backdrop", JSONObject().put("shade", "40")))
        bad(JSONObject().put("backdrop", JSONObject().put("rotateMin", 0)))
        bad(JSONObject().put("home", JSONObject().put("sleepFrom", 24)))
        bad(JSONObject().put("alerts", JSONObject().put("footballMargin", 7.5)))
        bad(JSONObject().put("bar", JSONObject().put("windows", JSONArray().put(JSONObject().put("start", "8am").put("end", "09:00")))))
        bad(JSONObject().put("bar", JSONObject().put("idleChannels", JSONArray().put(5))))
    }

    @Test fun perSettingStaleness() {
        val now = 1_000_000_000_000L
        val changed = HashMap<String, Long>()
        // At home, at `now`: Friday's morning and the bar's minutes changed.
        ControlCore.recordChanges(changed, ControlCore.settingPaths(JSONObject()
            .put("wake", JSONObject().put("week", JSONObject().put("5", day(true))))
            .put("bar", JSONObject().put("minutesBefore", 30))), now, now)
        assertEquals(setOf("wake.week.5", "bar.minutesBefore"), changed.keys)
        // From away, sent 10 minutes earlier: Tuesday's and Friday's mornings, and the bar's minutes and leagues.
        val patch = JSONObject()
            .put("wake", JSONObject().put("week", JSONObject().put("2", day(true)).put("5", day(false))))
            .put("bar", JSONObject().put("minutesBefore", 10).put("cfbTopN", 10))
        val (apply, stale) = ControlCore.splitStale(patch, changed, now - 10 * 60_000L)
        assertEquals(setOf("wake.week.5", "bar.minutesBefore"), stale.toSet())
        assertTrue(apply.getJSONObject("wake").getJSONObject("week").has("2"))
        assertFalse(apply.getJSONObject("wake").getJSONObject("week").has("5"))
        assertEquals(10, apply.getJSONObject("bar").getInt("cfbTopN")); assertFalse(apply.getJSONObject("bar").has("minutesBefore"))
        // Sent after the change at home: all of it applies.
        assertTrue(ControlCore.splitStale(patch, changed, now + 1).second.isEmpty())
        // A whole section reset at home blocks older changes to anything in it, and the other way round.
        val reset = HashMap<String, Long>().apply { put("bar", now) }
        assertEquals(listOf("bar.cfbTopN"), ControlCore.splitStale(JSONObject().put("bar", JSONObject().put("cfbTopN", 5)), reset, now - 1).second)
        assertEquals(listOf("bar"), ControlCore.splitStale(JSONObject().put("bar", JSONObject.NULL), changed, now - 1).second)
        // Nothing left: an empty change.
        assertEquals(0, ControlCore.splitStale(JSONObject().put("bar", JSONObject().put("minutesBefore", 5)), changed, now - 1).first.length())
    }

    @Test fun clockSkewCantBlockOrJumpAhead() {
        val now = 1_000_000_000_000L
        val changed = HashMap<String, Long>()
        // A relayed change whose phone clock runs an hour fast is recorded at the box's now, not in the future...
        ControlCore.recordChanges(changed, listOf("bar.cfbTopN"), now + 3600_000L, now)
        assertEquals(now, changed["bar.cfbTopN"])
        // ...so a change made at home a minute later still counts as newer.
        ControlCore.recordChanges(changed, listOf("bar.cfbTopN"), now + 60_000L, now + 60_000L)
        assertEquals(now + 60_000L, changed["bar.cfbTopN"])
        // A change from away ordered by the relay's own clock (5 min ago) loses to that home change,
        // even though the phone claims it was sent in the future.
        val at = Logic.relayTime(now - 5 * 60_000L, now + 3600_000L, now + 2 * 60_000L)
        assertEquals(listOf("bar.cfbTopN"), ControlCore.splitStale(JSONObject().put("bar", JSONObject().put("cfbTopN", 5)), changed, at).second)
        // Entries older than 13 hours are forgotten.
        ControlCore.recordChanges(changed, listOf("home.weather"), now + 14 * 3600_000L, now + 14 * 3600_000L)
        assertEquals(setOf("home.weather"), changed.keys)
    }

    @Test fun nextEventsAcrossDaylightSaving() {
        // Every day on at 08:00, from Saturday Mar 7, 2026 (clocks go forward early Sunday Mar 8).
        val all = JSONObject().put("enabled", true).put("week", JSONObject().apply { for (d in 1..7) put(d.toString(), day(true)) })
        val sat = ZonedDateTime.of(LocalDate.of(2026, 3, 7).atTime(9, 0), ny)
        val on = ControlCore.nextEvents(all, sat, ny)[ControlCore.Step.ON]!!.at
        assertEquals(ZonedDateTime.of(LocalDate.of(2026, 3, 8).atTime(8, 0), ny), on)
        assertEquals(-4 * 3600, on.offset.totalSeconds)                                 // EDT
        assertEquals(23 * 3600L, java.time.Duration.between(sat.withHour(8), on).seconds)   // a 23-hour day
        // Nov 1, 2026: clocks go back; 08:00 is still 08:00 (EST).
        val oct31 = ZonedDateTime.of(LocalDate.of(2026, 10, 31).atTime(9, 0), ny)
        val on2 = ControlCore.nextEvents(all, oct31, ny)[ControlCore.Step.ON]!!.at
        assertEquals(LocalTime.of(8, 0), on2.toLocalTime()); assertEquals(-5 * 3600, on2.offset.totalSeconds)
    }

    @Test fun bedtimeAcrossDaylightSaving() {
        // 02:30 doesn't exist on Mar 8, 2026: it becomes 03:30 (EDT), once.
        val n = JSONObject().put("on", true).put("time", "02:30").put("days", "1-7")
        val at = ControlCore.nextNightly(n, ZonedDateTime.of(LocalDate.of(2026, 3, 7).atTime(22, 0), ny), ny)!!
        assertEquals(ZonedDateTime.of(LocalDate.of(2026, 3, 8).atTime(3, 30), ny), at)
        // 01:30 happens twice on Nov 1, 2026: it fires the first time only.
        val b = JSONObject().put("on", true).put("time", "01:30").put("days", "1-7")
        val first = ControlCore.nextNightly(b, ZonedDateTime.of(LocalDate.of(2026, 10, 31).atTime(22, 0), ny), ny)!!
        assertEquals(-4 * 3600, first.offset.totalSeconds)
        // 01:15 EST (after the clocks went back, i.e. after the first 01:30): next is the night after.
        val afterFallBack = ZonedDateTime.ofStrict(LocalDate.of(2026, 11, 1).atTime(1, 15), java.time.ZoneOffset.ofHours(-5), ny)
        assertEquals(LocalDate.of(2026, 11, 2), ControlCore.nextNightly(b, afterFallBack, ny, 60)!!.toLocalDate())
    }

    @Test fun serverGates() {
        assertTrue(ControlCore.pairingAllowed("application/json")); assertTrue(ControlCore.pairingAllowed("Application/JSON; charset=utf-8"))
        assertFalse(ControlCore.pairingAllowed("text/plain")); assertFalse(ControlCore.pairingAllowed(null))
        assertFalse(ControlCore.pairingAllowed("application/x-www-form-urlencoded"))
        assertEquals("t", ControlCore.token("/api/photo", null, "t"))
        assertEquals("t", ControlCore.token("/api/now.jpg", null, "t"))
        assertNull(ControlCore.token("/api/settings", null, "t"))     // ?k= is for images only
        assertEquals("h", ControlCore.token("/api/settings", "h", "t"))
    }

    @Test fun httpRequestParsing() {
        val body = """{"do":"volume","level":12}"""
        val raw = "POST /api/action?x=a%20b&y=1 HTTP/1.1\r\nHost: box\r\nX-Jett-Token: abc\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val r = ControlCore.readRequest(ByteArrayInputStream(raw.toByteArray()))!!
        assertEquals("POST", r.method); assertEquals("/api/action", r.path)
        assertEquals("a b", r.query["x"]); assertEquals("abc", r.header("X-Jett-Token"))
        assertEquals(12, JSONObject(r.bodyText()).getInt("level"))
    }

    @Test(expected = IllegalArgumentException::class) fun hugeBodyRejected() {
        ControlCore.readRequest(ByteArrayInputStream("POST / HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n".toByteArray()))
    }

    @Test fun emptyConnection() {
        assertNull(ControlCore.readRequest(ByteArrayInputStream(ByteArray(0))))
    }

    @Test fun httpResponseWriting() {
        val out = ByteArrayOutputStream()
        ControlCore.writeResponse(out, ControlCore.Response.json(JSONObject().put("ok", true)))
        val s = out.toString("UTF-8")
        assertTrue(s.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(s.contains("Content-Length: 11\r\n"))
        assertTrue(s.endsWith("{\"ok\":true}"))
    }
}
