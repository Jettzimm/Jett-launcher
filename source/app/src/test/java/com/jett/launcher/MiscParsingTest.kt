package com.jett.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime

/** Close-game alerts, UFC and weather parsing, and the sun's time of day across clock changes. */
class MiscParsingTest {
    private fun lg(key: String) = Config.LEAGUES.first { it.key == key }

    private fun game(league: String, state: String, away: String, home: String, period: Int,
                     awayRank: Int? = null, homeRank: Int? = null, pinned: Boolean = false) = Game(
        lg(league), "g", "AAA", "BBB", away, home, null, null, awayRank, homeRank, state, "", Instant.EPOCH,
        emptyList(), emptyList(), pinned, period = period)

    @Test fun closeGames() {
        assertTrue(Alerts.isClose(game("nfl", "in", "20", "14", 4)))        // within 8 in the 4th
        assertFalse(Alerts.isClose(game("nfl", "in", "24", "14", 4)))       // 10 points
        assertFalse(Alerts.isClose(game("nfl", "in", "20", "14", 3)))       // only the 3rd
        assertTrue(Alerts.isClose(game("nfl", "in", "20", "20", 5)))        // overtime
        assertFalse(Alerts.isClose(game("nfl", "post", "20", "14", 4)))     // over
        assertTrue(Alerts.isClose(game("nhl", "in", "2", "1", 3)))
        assertFalse(Alerts.isClose(game("nhl", "in", "3", "1", 3)))
        assertFalse(Alerts.isClose(game("nhl", "in", "", "1", 3)))          // no score yet
    }

    @Test fun alertCandidates() {
        assertTrue(Alerts.candidate(game("nfl", "in", "0", "0", 1, pinned = true)))
        assertFalse(Alerts.candidate(game("nfl", "in", "0", "0", 1)))
        assertTrue(Alerts.candidate(game("cfb", "in", "0", "0", 1, homeRank = 4)))    // top 10
        assertFalse(Alerts.candidate(game("cfb", "in", "0", "0", 1, homeRank = 14)))
        assertFalse(Alerts.candidate(game("nhl", "in", "0", "0", 1, homeRank = 1)))   // ranks are college only
    }

    private val ufcBoard = """
    {"events":[
      {"shortName":"UFC Fight Night","name":"UFC Fight Night: A vs. B","date":"2026-12-05T23:00Z","status":{"type":{"state":"in"}}},
      {"shortName":"UFC 333","name":"UFC 333: Volkanovski vs. Evloev","date":"2026-12-05T23:00Z","status":{"type":{"state":"in"}},
       "competitions":[
         {"broadcast":"Paramount+","startDate":"2026-12-06T01:00Z","status":{"type":{"state":"post"}}},
         {"startDate":"2026-12-06T03:00Z","status":{"type":{"state":"in"}},
          "competitors":[{"athlete":{"shortName":"A. Volkanovski"}},{"athlete":{"shortName":"M. Evloev"}}]}]}
    ]}"""

    @Test fun ufcCardParsing() {
        val now = Instant.parse("2026-12-06T03:20:00Z")
        val f = Ufc.parse(JSONObject(ufcBoard), now, 15)!!
        assertEquals("UFC 333", f.title); assertEquals("Volkanovski vs. Evloev", f.headline)
        assertTrue(f.isLive); assertEquals("Paramount+", f.network)
        assertEquals("Volkanovski vs. Evloev", f.nowFighting)
        assertEquals(Instant.parse("2026-12-06T03:00:00Z"), f.start)   // main card ≈ last bout
        // A numbered card more than 15 minutes away isn't shown yet; one that's over never is.
        val pre = ufcBoard.replace("\"state\":\"in\"}},\n       \"competitions\"", "\"state\":\"pre\"}},\n       \"competitions\"")
        assertNull(Ufc.parse(JSONObject(pre), Instant.parse("2026-12-05T20:00:00Z"), 15))
        assertNull(Ufc.parse(JSONObject("""{"events":[]}"""), now, 15))
    }

    @Test fun weatherParsing() {
        fun p(t: Int, fc: String, day: Boolean, start: String, rain: Int) = JSONObject().put("temperature", t).put("shortForecast", fc)
            .put("isDaytime", day).put("startTime", start).put("probabilityOfPrecipitation", JSONObject().put("value", rain))
        val periods = JSONArray().put(p(41, "Mostly Cloudy", true, "2026-12-01T13:00:00-05:00", 10))
            .put(p(42, "Cloudy", true, "2026-12-01T14:00:00-05:00", 30))
            .put(p(40, "Light Rain", true, "2026-12-01T15:00:00-05:00", 70))
        val w = Weather.parse(periods)
        assertEquals(41, w.tempF); assertEquals("cloud", w.icon); assertEquals("Rain around 3pm", w.heads)
        val night = Weather.parse(JSONArray().put(p(28, "Clear", false, "2026-12-01T23:00:00-05:00", 0)))
        assertEquals("moon", night.icon); assertNull(night.heads)
        assertEquals("snow", Weather.parse(JSONArray().put(p(30, "Snow Showers", true, "2026-12-01T10:00:00-05:00", 80))).icon)
    }

    @Test fun sunAcrossDaylightSaving() {
        val ny = Config.ZONE
        fun at(d: String, h: Int) = ZonedDateTime.of(LocalDate.parse(d).atTime(h, 0), ny)
        // The clocks jump an hour, so sunrise by the clock jumps about an hour too.
        val r7 = SunClock.sunTimes(LocalDate.parse("2026-03-07"), ny, Config.LAT, Config.LON).first
        val r8 = SunClock.sunTimes(LocalDate.parse("2026-03-08"), ny, Config.LAT, Config.LON).first
        assertTrue(r8 - r7 in 55..62)
        assertEquals(Phase.DAWN, SunClock.phase(at("2026-03-07", 6)))    // 6am EST: first light
        assertEquals(Phase.NIGHT, SunClock.phase(at("2026-03-08", 6)))   // 6am EDT: still dark
        assertEquals(Phase.NIGHT, SunClock.phase(at("2026-10-31", 6)))
        assertEquals(Phase.DAWN, SunClock.phase(at("2026-11-01", 6)))
        assertEquals(Phase.NIGHT, SunClock.phase(at("2026-11-01", 18)))  // sunset ~4:54pm EST
    }
}
