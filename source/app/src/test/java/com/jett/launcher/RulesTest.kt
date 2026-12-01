package com.jett.launcher

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

/** The NFL auto-switch, with made-up schedules (no network: games are passed in). */
class RulesTest {
    private val ny = Config.ZONE
    private val nfl = Config.LEAGUES.first { it.key == "nfl" }

    private fun at(date: String, h: Int, m: Int = 0) = ZonedDateTime.of(LocalDate.parse(date).atTime(h, m), ny)

    private fun game(id: String, start: ZonedDateTime, state: String, nets: List<String> = listOf("CBS"),
                     seasonType: Int = 2, away: String = "AAA", home: String = "BBB") = Game(
        nfl, id, away, home, "0", "0", null, null, null, null, state, "", start.toInstant(),
        nets, emptyList(), pinned = away == "MIA" || home == "MIA", seasonType = seasonType)

    // 2026-11-29 is a Sunday, 11-26 a Thursday, 11-30 a Monday; 2027-01-16 a Saturday.
    private val sun = "2026-11-29"

    @Test fun redZoneOnSundayAfternoon() {
        val games = listOf(game("e1", at(sun, 13), "in"), game("l1", at(sun, 16, 25), "pre"),
            game("snf", at(sun, 20, 20), "pre", listOf("NBC")))
        assertEquals("redzone", Rules.nflTarget(at(sun, 13, 30), games)!!.id)
        // Before 1pm: nothing yet
        assertNull(Rules.nflTarget(at(sun, 12, 30), games.map { it.copy(state = "pre") }))
    }

    @Test fun londonGameFinishesFirst() {
        val games = listOf(game("lon", at(sun, 9, 30), "in"), game("e1", at(sun, 13), "in"))
        assertNull(Rules.nflTarget(at(sun, 13, 10), games))
    }

    @Test fun sundayNightAfterRedZone() {
        val games = listOf(game("e1", at(sun, 13), "post"), game("l1", at(sun, 16, 25), "post"),
            game("snf", at(sun, 20, 20), "pre", listOf("NBC")))
        val t = Rules.nflTarget(at(sun, 19, 40), games)!!
        assertEquals("night_snf", t.id); assertEquals("NBC", t.channel)
    }

    @Test fun thursdayNightJustBeforeKickoff() {
        val tnf = game("tnf", at("2026-11-26", 20, 15), "pre", listOf("Prime Video"))
        assertNull(Rules.nflTarget(at("2026-11-26", 19, 0), listOf(tnf)))
        val t = Rules.nflTarget(at("2026-11-26", 20, 5), listOf(tnf))!!
        assertEquals("night_tnf", t.id); assertEquals("Prime Video", t.channel)
    }

    @Test fun mondayDoubleheaderKeepsTheLiveGame() {
        val mon = "2026-11-30"
        val games = listOf(game("m1", at(mon, 19, 15), "in", listOf("ESPN")), game("m2", at(mon, 20, 15), "pre", listOf("ABC")))
        assertEquals("night_m1", Rules.nflTarget(at(mon, 20, 10), games)!!.id)
        assertEquals("night_m2", Rules.nflTarget(at(mon, 20, 10), listOf(games[0].copy(state = "post"), games[1]))!!.id)
    }

    @Test fun mondayGamePastMidnightStillTheTarget() {
        // Tuesday 00:30: last night's game (Monday 20:15) is still in overtime.
        val mnf = game("mnf", at("2026-11-30", 20, 15), "in", listOf("ESPN"))
        val t = Rules.nflTarget(at("2026-12-01", 0, 30), listOf(mnf))!!
        assertEquals("night_mnf", t.id); assertEquals("ESPN", t.channel)
        // Yesterday's game still going after midnight counts as a night game by the time given,
        // not the computer's clock (a weather-delayed 4:25 game at 00:30).
        val late = game("late", at("2026-11-30", 16, 25), "in", listOf("FOX"))
        assertEquals("night_late", Rules.nflTarget(at("2026-12-01", 0, 30), listOf(late))!!.id)
        assertNull(Rules.nflTarget(at("2026-11-30", 23, 30), listOf(late)))   // same day: an afternoon game, left alone
    }

    @Test fun playoffsFollowEachGame() {
        val sat = "2027-01-16"
        val g1 = game("p1", at(sat, 16, 30), "pre", listOf("NBC"), seasonType = 3)
        val g2 = game("p2", at(sat, 20, 15), "pre", listOf("FOX"), seasonType = 3)
        assertNull(Rules.nflTarget(at(sat, 15, 30), listOf(g1, g2)))
        assertEquals("playoff_p1", Rules.nflTarget(at(sat, 16, 5), listOf(g1, g2))!!.id)
        // first game live while the second nears kickoff: stays on the first
        assertEquals("playoff_p1", Rules.nflTarget(at(sat, 20, 0), listOf(g1.copy(state = "in"), g2))!!.id)
        assertEquals("playoff_p2", Rules.nflTarget(at(sat, 20, 0), listOf(g1.copy(state = "post"), g2))!!.id)
    }

    @Test fun dolphinsFirstAmongGamesAboutToStart() {
        val sat = "2027-01-16"
        val a = game("a", at(sat, 16, 30), "pre", seasonType = 3)
        val b = game("b", at(sat, 16, 35), "pre", seasonType = 3, home = "MIA")
        assertEquals("playoff_b", Rules.nflTarget(at(sat, 16, 20), listOf(a, b))!!.id)
    }

    @Test fun watchedUsesTheGivenTime() {
        val mnf = game("mnf", at("2026-11-30", 20, 15), "in")
        val early = game("e", at("2026-11-30", 13, 0), "post")
        assertEquals(listOf(mnf), Rules.watched(listOf(mnf, early), at("2026-11-30", 21, 0)))
    }
}
