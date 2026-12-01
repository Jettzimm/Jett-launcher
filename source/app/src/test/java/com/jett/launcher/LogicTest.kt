package com.jett.launcher

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class LogicTest {
    private val min = 60_000L

    @Test fun staleAlarms() {
        val planned = 1_000_000_000_000L
        assertFalse(Logic.alarmStale(planned, planned))                 // on time
        assertFalse(Logic.alarmStale(planned, planned + 9 * min))       // a little late is fine
        assertTrue(Logic.alarmStale(planned, planned + 11 * min))       // 8:00 alarm at 8:11: skip
        assertTrue(Logic.alarmStale(planned, planned - 11 * min))       // clock jumped back
        assertTrue(Logic.alarmStale(planned, planned + 100 * min))
        assertFalse(Logic.alarmStale(0, planned))                       // no planned time recorded
    }

    private fun frame(vararg b: Int) = ByteArrayInputStream(b.map { it.toByte() }.toByteArray())

    @Test fun websocketFrames() {
        val f = Logic.readFrame(frame(0x81, 2, 'h'.code, 'i'.code))!!
        assertEquals(1, f.opcode); assertEquals("hi", String(f.data))
        // 16-bit length
        val long = ByteArray(300) { 'x'.code.toByte() }
        val f2 = Logic.readFrame(ByteArrayInputStream(byteArrayOf(0x81.toByte(), 126, 1, 44) + long))!!
        assertEquals(300, f2.data.size)
        // masked
        val m = intArrayOf(1, 2, 3, 4)
        val f3 = Logic.readFrame(frame(0x81, 0x80 or 2, *m, 'o'.code xor 1, 'k'.code xor 2))!!
        assertEquals("ok", String(f3.data))
        // cut short / empty
        assertNull(Logic.readFrame(frame(0x81, 5, 'a'.code)))
        assertNull(Logic.readFrame(frame()))
        // ping is returned with its opcode (the caller skips it)
        assertEquals(9, Logic.readFrame(frame(0x89, 0))!!.opcode)
    }

    @Test(expected = IOException::class) fun oversizedFrameRejected64() {
        // 64-bit length of 4 GB: refused before allocating anything
        Logic.readFrame(frame(0x82, 127, 0, 0, 0, 1, 0, 0, 0, 0))
    }

    @Test(expected = IOException::class) fun oversizedFrameRejectedOverMax() {
        Logic.readFrame(ByteArrayInputStream(byteArrayOf(0x81.toByte(), 126, 1, 44) + ByteArray(300)), max = 100)
    }

    @Test fun httpHeadCapped() {
        val ok = "HTTP/1.1 101 Switching\r\nUpgrade: websocket\r\n\r\n"
        assertEquals(ok, Logic.readHead(ByteArrayInputStream((ok + "rest").toByteArray())))
        assertNull(Logic.readHead(ByteArrayInputStream(("HTTP/1.1 200 OK\r\nX: " + "a".repeat(9000)).toByteArray())))
        assertNull(Logic.readHead(ByteArrayInputStream("HTTP/1.1 101".toByteArray())))   // closed early
    }

    @Test fun subnetFromTheBoxAddress() {
        fun ip(a: Int, b: Int, c: Int, d: Int) = byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        assertEquals("192.168.1" to "192.168.1.255", Logic.subnet(ip(192, 168, 1, 42), 24))
        assertEquals("10.0.5" to "10.0.255.255", Logic.subnet(ip(10, 0, 5, 9), 16))
        assertEquals("192.168.1" to "192.168.1.127", Logic.subnet(ip(192, 168, 1, 20), 25))
        assertEquals("192.168.0" to "192.168.0.255", Logic.subnet(ip(192, 168, 0, 250), 24))
    }

    @Test fun relayDecisions() {
        val now = 1_000_000_000_000L
        fun v(age: Long, write: Boolean = false, nr: Boolean = false, dup: Boolean = false, relayAt: Long = 0) =
            Logic.relayVerdict(now, now - age, relayAt, write, nr, dup)
        assertEquals(Logic.Verdict.RUN, v(30_000))
        assertEquals(Logic.Verdict.REJECT, v(5 * min))                      // a 5-minute-old "turn on": refused, phone told
        assertEquals(Logic.Verdict.REJECT_SILENT, v(5 * min, nr = true))    // phone wants no answer
        assertEquals(Logic.Verdict.REJECT_SILENT, v(3 * 3600_000L))        // hours late: nobody listening
        assertEquals(Logic.Verdict.REJECT, v(-20 * min))                    // from the future
        assertEquals(Logic.Verdict.RUN, v(6 * 3600_000L, write = true))     // settings: up to 12 h late
        assertEquals(Logic.Verdict.REJECT_SILENT, v(13 * 3600_000L, write = true))
        assertEquals(Logic.Verdict.DUPLICATE, v(10_000, dup = true))
        // The relay's (unsealed) time must agree with the sealed one within 10 minutes.
        assertEquals(Logic.Verdict.RUN, v(6 * 3600_000L, write = true, relayAt = now - 6 * 3600_000L + 5_000))
        // Relayed just now with a sealed time 6 h off: a wrong phone clock (or a re-post): never runs, phone told.
        assertEquals(Logic.Verdict.CLOCK, v(6 * 3600_000L, write = true, relayAt = now))
        // Relayed long ago with a sealed time far from it: a replay, ignored.
        assertEquals(Logic.Verdict.REPLAY, v(8 * 3600_000L, write = true, relayAt = now - 3 * 3600_000L))
    }

    @Test fun relayReplaysAndDuplicates() {
        val t0 = 1_000_000_000_000L
        val done = HashMap<String, Long>()
        // A settings change, delivered late (box asleep 5 hours), relay received it at once: runs, once.
        val p1 = Logic.relayPlan(t0 + 5 * 3600_000L, t0, t0 + 2_000, true, false, done, "abc123")
        assertEquals(Logic.Verdict.RUN, p1.verdict)
        assertFalse(p1.answerAfterRun)                                   // nobody's waiting after 5 h
        assertEquals(t0 + 2_000, p1.orderAt)
        // The same request again (re-posted, or fetched twice): refused as a duplicate.
        assertEquals(Logic.Verdict.DUPLICATE, Logic.relayPlan(t0 + 5 * 3600_000L + 1, t0, t0 + 2_000, true, false, done, "abc123").verdict)
        // A captured copy re-posted 13 hours later: too old by its sealed time, even once its id is forgotten.
        val later = t0 + 13 * 3600_000L
        Logic.firstRun(done, "other1", later, later)                      // (forgets ids past the window)
        assertFalse(done.containsKey("abc123"))
        val replay13h = Logic.relayPlan(later, t0, later, true, false, done, "abc123")
        assertNotEquals(Logic.Verdict.RUN, replay13h.verdict); assertFalse(done.containsKey("abc123"))
        assertEquals(Logic.Verdict.REJECT_SILENT, Logic.relayPlan(later, t0, 0, true, false, done, "abc123").verdict)   // no relay time: too old
        // Re-posted 1 hour later (still inside 12 h): the relay's time gives it away; it never runs.
        val done2 = HashMap<String, Long>()
        val replay1h = Logic.relayPlan(t0 + 3600_000L, t0, t0 + 3600_000L, true, false, done2, "zzz999")
        assertEquals(Logic.Verdict.CLOCK, replay1h.verdict)
        assertEquals(410, replay1h.refusalStatus); assertEquals("clock", replay1h.refusal)   // "check your phone's clock"
        assertNull(Logic.relayPlan(t0 + 3600_000L, t0, t0 + 3600_000L, true, true, HashMap(), "zz2").refusalStatus)   // no reply wanted
        assertTrue(done2.isEmpty())                                      // a refusal isn't remembered as run
        // Ids are kept for the whole window a request can be accepted in.
        assertTrue(Logic.RELAY_REMEMBER_MS > 12 * 3600_000L + 10 * min)
        // A quick action: runs and is answered; refused ones carry a status when the phone is listening.
        val quick = Logic.relayPlan(t0 + 5_000, t0, t0 + 1_000, false, false, HashMap(), "q1")
        assertTrue(quick.answerAfterRun)
        assertEquals(410, Logic.relayPlan(t0 + 5 * min, t0, t0 + 1_000, false, false, HashMap(), "q2").refusalStatus)
    }

    @Test fun relayTimePrefersTheRelayClockAndNeverTheFuture() {
        val now = 1_000_000_000_000L
        assertEquals(now - 5 * min, Logic.relayTime(now - 5 * min, now + 3600_000L, now))   // ntfy's time wins over a fast phone
        assertEquals(now - 2 * min, Logic.relayTime(0, now - 2 * min, now))                // no relay time: the phone's
        assertEquals(now, Logic.relayTime(0, now + 3600_000L, now))                         // phone clock ahead: capped at now
    }

    @Test fun powerGateWhilePressingKeys() {
        val s0 = Logic.PowerSeen()
        // A TV that's still starting up: "standby" means wait during the grace period, then stop.
        assertEquals(Logic.Gate.WAIT, Logic.powerGate("standby", s0, 1_000, 25_000).first)
        assertEquals(Logic.Gate.STOP, Logic.powerGate("standby", s0, 26_000, 25_000).first)
        // The phone slider's 3 s grace
        assertEquals(Logic.Gate.WAIT, Logic.powerGate("standby", s0, 0, 3_000).first)
        assertEquals(Logic.Gate.STOP, Logic.powerGate("standby", s0, 5_000, 3_000).first)
        // No answer: press nothing now, but never give up because of it.
        assertEquals(Logic.Gate.WAIT, Logic.powerGate(null, s0, 60_000, 0).first)
        assertEquals(Logic.Gate.WAIT, Logic.powerGate("weird", s0, 60_000, 0).first)
        // On: go. Then one "standby" isn't enough to stop; two in a row is. An unknown in between doesn't reset it.
        val (g1, on) = Logic.powerGate("on", s0, 0, 0)
        assertEquals(Logic.Gate.GO, g1)
        val (g2, one) = Logic.powerGate("standby", on, 99_000, 0)
        assertEquals(Logic.Gate.WAIT, g2)
        val (g3, still) = Logic.powerGate(null, one, 99_000, 0)
        assertEquals(Logic.Gate.WAIT, g3)
        assertEquals(Logic.Gate.STOP, Logic.powerGate("standby", still, 99_000, 0).first)
        // "on" again in between starts the count over
        val back = Logic.powerGate("on", one, 0, 0).second
        assertEquals(Logic.Gate.WAIT, Logic.powerGate("standby", back, 0, 0).first)
    }

    @Test fun lockoutDecays() {
        assertEquals(8, Logic.decayed(8, 0, 5 * 3600_000L))
        assertEquals(4, Logic.decayed(8, 0, 6 * 3600_000L))
        assertEquals(1, Logic.decayed(8, 0, 18 * 3600_000L))
        assertEquals(0, Logic.decayed(8, 0, 400 * 24 * 3600_000L))

        val h = 3600_000L
        val l = Logic.PairLock()
        var now = 1_000_000L
        repeat(9) { l.wrong(now); now += 1000 }
        assertFalse(l.locked(now))
        // A day later the 9 typos have faded (9 → 0 after four halvings): one more doesn't lock.
        now += 24 * h
        l.wrong(now)
        assertFalse(l.locked(now)); assertEquals(1, l.bad)

        val k = Logic.PairLock()
        now = 1_000_000L
        var burned = 0
        repeat(10) { if (k.wrong(now)) burned++; now += 1000 }
        assertTrue(k.locked(now)); assertEquals(2, burned)           // 5th burns the code, 10th locks
        assertTrue(k.locked(now + 9 * min)); assertFalse(k.locked(now + 11 * min))
        // second lockout in a row is longer (20 min)...
        now += 11 * min
        repeat(10) { k.wrong(now); now += 1000 }
        assertTrue(k.locked(now + 19 * min))
        // ...but after a quiet two days the escalation has faded too.
        now += 48 * h
        repeat(10) { k.wrong(now); now += 1000 }
        assertFalse(k.locked(now + 11 * min))
    }

    @Test fun crashGuardCountsCrashesNotStarts() {
        val now = 10_000_000_000L
        // No crashes at all (any number of cold starts from alarms, Android freeing memory, adb): never safe.
        assertFalse(Logic.crashGuard(emptyList(), now).safe)
        // Two crashes: not yet.
        assertFalse(Logic.crashGuard(listOf(now - 5 * min, now - 2 * min), now).safe)
        // Three within 10 minutes: safe mode, until 30 minutes after the last.
        val g = Logic.crashGuard(listOf(now - 6 * min, now - 4 * min, now - 1 * min), now)
        assertTrue(g.safe); assertEquals(now - 1 * min + 30 * min, g.safeUntil)
        // Three spread over an hour: not a loop.
        assertFalse(Logic.crashGuard(listOf(now - 35 * min, now - 20 * min, now - 1 * min), now).safe)
        // Auto-exit: the same three crashes, 31 quiet minutes later.
        val crashes = listOf(now - 6 * min, now - 4 * min, now - 1 * min)
        assertTrue(Logic.crashGuard(crashes, now + 28 * min).safe)
        assertFalse(Logic.crashGuard(crashes, now + 30 * min).safe)
        // Old crashes are dropped from what's kept.
        assertEquals(listOf(now - min), Logic.crashGuard(listOf(now - 3 * 3600_000L, now - min), now).keep)
    }

    @Test fun updateDecisions() {
        assertTrue(Logic.wantUpdate(59, 58, "https://x/a.apk", false, 0))
        assertFalse(Logic.wantUpdate(58, 58, "https://x/a.apk", false, 0))    // same version
        assertFalse(Logic.wantUpdate(59, 58, "http://x/a.apk", false, 0))     // not https
        assertFalse(Logic.wantUpdate(59, 58, "https://x/a.apk", true, 0))     // already downloaded
        assertFalse(Logic.wantUpdate(59, 58, "https://x/a.apk", false, 3))    // gave up on it
        assertEquals(setOf("fails_56", "asks_57", "strikeAt_40"),
            Logic.oldVersionKeys(listOf("fails_56", "asks_57", "strikeAt_40", "fails_58", "fails_59", "lastFeed", "fails_x"), 58).toSet())
    }

    @Test fun alarmSlackForInexactAlarms() {
        val planned = 1_000_000_000_000L
        assertTrue(Logic.alarmStale(planned, planned + 20 * min, Logic.ALARM_SLACK_MS))
        assertFalse(Logic.alarmStale(planned, planned + 20 * min, Logic.INEXACT_SLACK_MS))
        assertTrue(Logic.alarmStale(planned, planned + 31 * min, Logic.INEXACT_SLACK_MS))
    }

    @Test fun tvIdentity() {
        val ours = Logic.TvInfo("192.168.1.169", "28:AF:42:0D:7B:46", "uuid:1", "QN55Q7FAAFXZA Jett TV")
        val other = Logic.TvInfo("192.168.1.80", "AA:BB:CC:DD:EE:FF", "uuid:2", "UN43TU7000 Kitchen")
        // Identity known: only a match counts (address in either case or dash form, or the id).
        assertTrue(Logic.acceptTv(ours, "28:af:42:0d:7b:46", null))
        assertTrue(Logic.acceptTv(ours.copy(mac = "28-AF-42-0D-7B-46"), "28:AF:42:0D:7B:46", null))
        assertTrue(Logic.acceptTv(ours.copy(mac = null), "28:AF:42:0D:7B:46", "uuid:1"))
        assertFalse(Logic.acceptTv(other, "28:AF:42:0D:7B:46", "uuid:1"))
        assertFalse(Logic.acceptTv(other.copy(mac = null, id = null), "28:AF:42:0D:7B:46", null))
        assertEquals(ours, Logic.chooseTv(listOf(other, ours), "28:AF:42:0D:7B:46", null, "Q7F"))
        assertNull(Logic.chooseTv(listOf(other), "28:AF:42:0D:7B:46", null, "Q7F"))
        // Nothing known yet (first set-up): any Samsung answer, the matching model first.
        assertTrue(Logic.acceptTv(other, null, null))
        assertFalse(Logic.acceptTv(Logic.TvInfo("x", null, null, null), null, null))
        assertEquals(ours, Logic.chooseTv(listOf(other, ours), null, null, "Q7F"))
        assertEquals(other, Logic.chooseTv(listOf(other), null, null, "Q7F"))
    }

    @Test fun forecastAddressForgotten() {
        assertTrue(Logic.forgetForecastUrl(404, 1)); assertTrue(Logic.forgetForecastUrl(410, 1))
        assertFalse(Logic.forgetForecastUrl(429, 1))   // just "slow down"
        assertFalse(Logic.forgetForecastUrl(503, 1)); assertFalse(Logic.forgetForecastUrl(null, 2))   // a blip
        assertTrue(Logic.forgetForecastUrl(503, 3)); assertTrue(Logic.forgetForecastUrl(null, 3))    // 3 in a row
    }

    @Test fun whichRelayResultsAreKept() {
        val V = Logic.Verdict.RUN
        assertTrue(Logic.rememberRelay("POST", "/api/settings", null, V))
        assertTrue(Logic.rememberRelay("POST", "/api/action", "on", V))
        assertTrue(Logic.rememberRelay("POST", "/api/settings", null, Logic.Verdict.REJECT_SILENT))   // too old: "not applied"
        assertFalse(Logic.rememberRelay("GET", "/api/state", null, V))       // polls never
        assertFalse(Logic.rememberRelay("GET", "/api/bar", null, V))
        assertFalse(Logic.rememberRelay("GET", "/api/settings", null, V))
        assertFalse(Logic.rememberRelay("POST", "/api/action", "key", V))    // a remote key press isn't a change
        assertFalse(Logic.rememberRelay("POST", "/api/action", "getVolume", V))
        assertFalse(Logic.rememberRelay("POST", "/api/settings", null, Logic.Verdict.DUPLICATE))
        assertFalse(Logic.rememberRelay("POST", "/api/settings", null, Logic.Verdict.REPLAY))
        assertFalse(Logic.rememberRelay("POST", "/api/settings", null, Logic.Verdict.CLOCK))
    }

    @Test fun savedAddressIdentity() {
        val mac = "28:AF:42:0D:7B:46"
        val ours = Logic.TvInfo("192.168.1.169", mac, "uuid:1", "QN55Q7F")
        val other = Logic.TvInfo("192.168.1.169", "AA:BB:CC:DD:EE:FF", "uuid:2", "Soundbar")
        assertEquals(Logic.AtAddress.OURS, Logic.atAddress(ours.ip, ours, false, null, mac, null))
        assertEquals(Logic.AtAddress.OTHER, Logic.atAddress(other.ip, other, true, other.ip, mac, null))   // info page wins
        // No info page: the sound service only counts at the address our TV was confirmed at.
        assertEquals(Logic.AtAddress.OURS, Logic.atAddress("192.168.1.169", null, true, "192.168.1.169", mac, null))
        assertEquals(Logic.AtAddress.NONE, Logic.atAddress("192.168.1.50", null, true, "192.168.1.169", mac, null))
        assertEquals(Logic.AtAddress.NONE, Logic.atAddress("192.168.1.169", null, false, "192.168.1.169", mac, null))
        assertEquals(Logic.AtAddress.NONE, Logic.atAddress("192.168.1.169", null, true, null, mac, null))
        // After "Re-learn the TV" (nothing known): whatever Samsung answers there.
        assertEquals(Logic.AtAddress.OURS, Logic.atAddress(other.ip, other, false, null, null, null))
    }

    @Test fun tvMissingOnlyAfterADay() {
        val h = 3600_000L; val now = 100 * 24 * h
        assertFalse(Logic.tvMissing(now - 2 * h, 50, now))      // an evening unplugged
        assertFalse(Logic.tvMissing(now - 30 * h, 3, now))      // only a few tries
        assertTrue(Logic.tvMissing(now - 30 * h, 5, now))
        assertFalse(Logic.tvMissing(0, 9, now))
    }

    @Test fun searchAfterAMissedPowerCheck() {
        val saved = listOf("192.168.1.169", "192.168.1.20")
        assertEquals("192.168.1.77", Logic.askAfterMiss("192.168.1.77", saved))   // moved: ask the new address
        assertNull(Logic.askAfterMiss("192.168.1.169", saved))                     // already asked
        assertNull(Logic.askAfterMiss(null, saved))                                // search found nothing (or rate-limited)
    }

    @Test fun relearnPrefersTheTvThatsOn() {
        val off = Logic.TvInfo("192.168.1.10", "AA:AA:AA:AA:AA:AA", null, "QN55Q7F Bedroom", on = false)
        val on = Logic.TvInfo("192.168.1.11", "BB:BB:BB:BB:BB:BB", null, "UN43 Kitchen", on = true)
        assertEquals(on, Logic.chooseTv(listOf(off, on), null, null, "Q7F"))       // the one being looked at wins
        assertEquals(off, Logic.chooseTv(listOf(off, on.copy(on = false)), null, null, "Q7F"))   // else the model
        assertEquals(off, Logic.chooseTv(listOf(off, on), "AA:AA:AA:AA:AA:AA", null, "Q7F"))     // identity still rules
    }

    @Test fun clockRepliesAreRationed() {
        val l = Logic.ReplyLimiter()
        val t = 1_000_000L
        assertTrue(l.allow("a", t))
        assertFalse(l.allow("a", t + 5 * min))       // once per request
        assertFalse(l.allow("b", t + 30_000))        // once a minute overall
        assertTrue(l.allow("b", t + 61_000))
        assertFalse(l.allow("c", t + 90_000))
    }
}
