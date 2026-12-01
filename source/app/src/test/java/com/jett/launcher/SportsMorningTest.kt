package com.jett.launcher

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

class SportsMorningTest {
    private fun league(key: String) = Config.LEAGUES.first { it.key == key }

    // A trimmed ESPN scoreboard: one live game, one malformed event (skipped), one upcoming.
    private val nflBoard = """
    {"events":[
      {"id":"401","date":"2026-11-29T18:00Z","season":{"type":2},
       "status":{"period":2,"type":{"state":"in","shortDetail":"5:12 - 2nd"}},
       "competitions":[{"competitors":[
          {"homeAway":"home","score":"14","team":{"abbreviation":"MIA","shortDisplayName":"Dolphins","logo":"https://x/mia.png"}},
          {"homeAway":"away","score":"7","team":{"abbreviation":"NYJ","shortDisplayName":"Jets"}}],
        "broadcasts":[{"market":"national","names":["CBS"]},{"market":"home","names":["WFOR"]}]}]},
      {"id":"bad","date":"2026-11-29T18:00Z","status":{"type":{"state":"pre"}}},
      {"id":"402","date":"2026-11-30T01:20:00Z","season":{"type":2},
       "status":{"period":0,"type":{"state":"pre","shortDetail":"8:20 PM"}},
       "competitions":[{"competitors":[
          {"homeAway":"home","score":"0","team":{"abbreviation":"GB","shortDisplayName":"Packers"}},
          {"homeAway":"away","score":"0","team":{"abbreviation":"CHI","shortDisplayName":"Bears"}}],
        "broadcasts":[{"market":"national","names":["NBC","Peacock"]}]}]}
    ]}"""

    @Test fun parsesEspnScoreboard() {
        val games = Sports.parse(league("nfl"), JSONObject(nflBoard), setOf("MIA"), 25, true)
        assertEquals(listOf("401", "402"), games.map { it.id })
        val g = games[0]
        assertEquals("NYJ", g.awayAbbr); assertEquals("MIA", g.homeAbbr)
        assertEquals("7", g.awayScore); assertEquals("14", g.homeScore)
        assertTrue(g.isLive); assertTrue(g.pinned); assertEquals(2, g.period)
        assertEquals(java.time.Instant.parse("2026-11-29T18:00:00Z"), g.start)
        assertEquals(listOf("CBS"), g.nationalNetworks); assertEquals(listOf("WFOR"), g.localNetworks)
        assertEquals("Dolphins", g.homeName)
        assertEquals(listOf("NBC", "Peacock"), games[1].nationalNetworks)
        assertFalse(games[1].pinned)
    }

    @Test fun collegeFilterAndPlayoffsOnly() {
        fun ev(id: String, home: String, homeRank: Int?, conf: String) = """
          {"id":"$id","date":"2026-11-28T17:00Z","status":{"type":{"state":"pre"}},
           "competitions":[{"competitors":[
             {"homeAway":"home","team":{"abbreviation":"$home","conferenceId":"$conf"}${homeRank?.let { ",\"curatedRank\":{\"current\":$it}" } ?: ""}},
             {"homeAway":"away","team":{"abbreviation":"OPP","conferenceId":"99"},"curatedRank":{"current":99}}]}]}"""
        val board = JSONObject("""{"events":[${ev("1", "OSU", 2, "5")},${ev("2", "UGA", 12, "8")},${ev("3", "XYZ", null, "8")},${ev("4", "TEX", null, "8")}]}""")
        val all = Sports.parse(league("cfb"), board, setOf("TEX"), 25, true).map { it.id }
        assertEquals(listOf("1", "2", "4"), all)                   // unranked non-Big Ten dropped; pinned kept
        assertEquals(listOf("1", "4"), Sports.parse(league("cfb"), board, setOf("TEX"), 10, false).map { it.id })
        // NBA shows only in the playoffs
        assertTrue(Sports.parse(league("nba"), JSONObject("""{"season":{"type":2},"events":[]}"""), emptySet(), 25, true).isEmpty())
    }

    @Test fun unreadableScoreboardNoticed() {
        val board = JSONObject(nflBoard)
        val ok = Sports.parseAll(league("nfl"), board, emptySet(), 25, true)
        assertEquals(3, ok.events); assertEquals(1, ok.failed); assertFalse(ok.unreadable)   // one bad event is normal
        val broken = JSONObject().put("events", org.json.JSONArray().put(JSONObject().put("id", "1")).put(JSONObject().put("id", "2")))
        assertTrue(Sports.parseAll(league("nfl"), broken, emptySet(), 25, true).unreadable)
        // An event with only one team listed can't be read as a game either.
        val oneSided = JSONObject("{\"events\":[{\"id\":\"5\",\"date\":\"2026-11-29T18:00Z\",\"status\":{\"type\":{\"state\":\"pre\"}}," +
            "\"competitions\":[{\"competitors\":[{\"homeAway\":\"home\",\"team\":{\"abbreviation\":\"MIA\"}}]}]}]}")
        val p1 = Sports.parseAll(league("nfl"), oneSided, emptySet(), 25, true)
        assertEquals(1, p1.failed); assertTrue(p1.unreadable)
        // Filters dropping every game (unranked college games) isn't a failure.
        val cfb = JSONObject("{\"events\":[{\"id\":\"9\",\"date\":\"2026-11-28T17:00Z\",\"status\":{\"type\":{\"state\":\"pre\"}},\"competitions\":[{\"competitors\":[" +
            "{\"homeAway\":\"home\",\"team\":{\"abbreviation\":\"XYZ\",\"conferenceId\":\"8\"}},{\"homeAway\":\"away\",\"team\":{\"abbreviation\":\"ABC\",\"conferenceId\":\"8\"}}]}]}]}")
        val p = Sports.parseAll(league("cfb"), cfb, emptySet(), 25, true)
        assertTrue(p.games.isEmpty()); assertFalse(p.unreadable)
        assertFalse(Sports.parseAll(league("nfl"), JSONObject().put("events", org.json.JSONArray()), emptySet(), 25, true).unreadable)
    }

    // 2026-11-30 is a Monday (weekday mornings need no network).
    private fun mon(h: Int, m: Int = 0) = ZonedDateTime.of(LocalDate.of(2026, 11, 30).atTime(h, m), Config.ZONE)

    @Test fun weekdayMorningPicks() {
        assertEquals(listOf("CNBC", "ABC", "ESPN"), Morning.picks(mon(7, 30)).map { it.channel })
        assertEquals(listOf("Squawk on the Street", "TODAY", "First Take"), Morning.picks(mon(10, 30)).map { it.title })
        assertTrue(Morning.picks(mon(5, 30)).isEmpty())
        assertTrue(Morning.picks(mon(11, 30)).isEmpty())
        // A channel busy with a live game is left out (and not replaced by one already shown).
        assertEquals(listOf("CNBC", "ESPN"), Morning.picks(mon(7, 30), skipChannels = setOf("abc")).map { it.channel })
        assertEquals(2, Morning.picks(mon(7, 30), maxCards = 2).size)
    }
}
