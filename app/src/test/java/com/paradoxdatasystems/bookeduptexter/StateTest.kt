package com.paradoxdatasystems.bookeduptexter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentIdGuardTest {
    private val day = 24L * 60 * 60 * 1000

    @Test fun remembersIdsForTwoDays() {
        val g = SentIdGuard()
        g.add(1, 1_000)
        assertTrue(g.contains(1, 1_000 + day))
        assertTrue(g.contains(1, 1_000 + 2 * day))
        assertFalse(g.contains(1, 1_000 + 2 * day + 1))
        assertFalse(g.contains(2, 1_000))
    }

    @Test fun survivesJsonRoundTrip() {
        val g = SentIdGuard()
        g.add(10, 5_000); g.add(11, 6_000)
        val back = SentIdGuard.fromJson(g.toJson())
        assertTrue(back.contains(10, 7_000))
        assertTrue(back.contains(11, 7_000))
        assertEquals(2, back.size)
    }

    @Test fun addingTwiceKeepsFirstTime() {
        val g = SentIdGuard()
        g.add(1, 0)
        g.add(1, day)
        assertFalse(g.contains(1, 2 * day + 1)) // expiry counts from the first send
    }

    @Test fun capsSize() {
        val g = SentIdGuard(maxSize = 3)
        for (i in 1L..5L) g.add(i, i)
        assertEquals(3, g.size)
        assertFalse(g.contains(1, 10))
        assertTrue(g.contains(5, 10))
    }

    @Test fun garbageJsonIsEmpty() {
        assertEquals(0, SentIdGuard.fromJson("not json").size)
        assertEquals(0, SentIdGuard.fromJson(null).size)
    }
}

class ReportQueueTest {
    @Test fun queuesInOrderAndReplacesSameId() {
        val q = ReportQueue()
        q.add(ReportQueue.Item(1, true, null))
        q.add(ReportQueue.Item(2, false, "No cell service"))
        q.add(ReportQueue.Item(1, false, "later result"))
        assertEquals(listOf(2L, 1L), q.peek().map { it.id })
        assertEquals("later result", q.peek()[1].error)
    }

    @Test fun peekLimitsBatch() {
        val q = ReportQueue()
        for (i in 1L..250L) q.add(ReportQueue.Item(i, true, null))
        assertEquals(100, q.peek().size)
        assertEquals(1L, q.peek().first().id)
    }

    @Test fun removeOnlyWhatWasSent() {
        val q = ReportQueue()
        q.add(ReportQueue.Item(1, true, null))
        q.add(ReportQueue.Item(2, true, null))
        val batch = q.peek()
        q.add(ReportQueue.Item(2, false, "changed while sending"))
        q.add(ReportQueue.Item(3, true, null))
        q.remove(batch)
        assertEquals(listOf(2L, 3L), q.peek().map { it.id })
        assertFalse(q.peek()[0].ok)
    }

    @Test fun survivesJsonRoundTrip() {
        val q = ReportQueue()
        q.add(ReportQueue.Item(5, true, null))
        q.add(ReportQueue.Item(6, false, "Carrier said no"))
        val back = ReportQueue.fromJson(q.toJson())
        assertEquals(q.peek(), back.peek())
        assertTrue(ReportQueue.fromJson("").isEmpty())
    }
}

class PendingSendsTest {
    @Test fun multipartOkOnlyWhenEveryPartOk() {
        val p = PendingSends()
        p.start(9, 3, 0, "0199", "Hi")
        assertNull(p.record(9, 0, SmsErrors.RESULT_OK, 1))
        assertNull(p.record(9, 2, SmsErrors.RESULT_OK, 2))
        val c = p.record(9, 1, SmsErrors.RESULT_OK, 3)
        assertNotNull(c)
        assertTrue(c!!.ok)
        assertNull(c.error)
        assertEquals("0199", c.last4)
        assertFalse(p.contains(9))
    }

    @Test fun anyFailedPartFailsTheText() {
        val p = PendingSends()
        p.start(9, 2, 0, "0199", "Hi")
        val c = p.record(9, 1, 4, 1)
        assertNotNull(c)
        assertFalse(c!!.ok)
        assertTrue(c.error!!.startsWith("No cell service"))
        assertNull(p.record(9, 0, SmsErrors.RESULT_OK, 2)) // late part is ignored
    }

    @Test fun ignoresUnknownIdsAndParts() {
        val p = PendingSends()
        p.start(1, 1, 0, "", "")
        assertNull(p.record(2, 0, SmsErrors.RESULT_OK, 1))
        assertNull(p.record(1, 5, SmsErrors.RESULT_OK, 1))
        assertTrue(p.contains(1))
    }

    @Test fun expiresStaleSends() {
        val p = PendingSends()
        p.start(1, 1, 0, "", "")
        p.start(2, 1, 50_000, "", "")
        val gone = p.expire(60_000, 60_000)
        assertEquals(listOf(1L), gone.map { it.id })
        assertEquals(SmsErrors.NO_CONFIRMATION, gone[0].error)
        assertTrue(p.contains(2))
    }

    @Test fun survivesJsonRoundTripMidSend() {
        val p = PendingSends()
        p.start(7, 2, 100, "4321", "Long text")
        p.record(7, 0, SmsErrors.RESULT_OK, 101)
        val back = PendingSends.fromJson(p.toJson())
        val c = back.record(7, 1, SmsErrors.RESULT_OK, 102)
        assertTrue(c!!.ok)
        assertEquals("Long text", c.preview)
    }
}

class SmsErrorsTest {
    @Test fun mapsCodesToPlainEnglish() {
        assertEquals("Sent", SmsErrors.describe(SmsErrors.RESULT_OK))
        assertEquals("The phone couldn't send this text (code 1)", SmsErrors.describe(1))
        assertTrue(SmsErrors.describe(2).contains("airplane mode"))
        assertTrue(SmsErrors.describe(4).startsWith("No cell service"))
        assertTrue(SmsErrors.describe(5).contains("Allow"))
        assertTrue(SmsErrors.describe(120).startsWith("No SIM card"))
    }

    @Test fun unknownCodesStillReadable() {
        assertEquals("The phone couldn't send this text (code 999)", SmsErrors.describe(999))
    }

    @Test fun everyErrorNamesItsCode() {
        for (code in (1..40) + (100..130)) assertTrue(SmsErrors.describe(code).endsWith("(code $code)"))
    }
}

class HistoryTest {
    private fun c(id: Long, ok: Boolean, at: Long = id) =
        Completion(id, ok, if (ok) null else "oops", "0199", "text $id", at)

    @Test fun keepsLatestTwentyNewestFirst() {
        val h = History()
        for (i in 1L..25L) h.add(c(i, true), "2026-11-03")
        assertEquals(20, h.entries.size)
        assertEquals("text 25", h.entries.first().preview)
        assertEquals("text 6", h.entries.last().preview)
    }

    @Test fun countsSentTodayAndResetsNextDay() {
        val h = History()
        h.add(c(1, true), "2026-11-03")
        h.add(c(2, false), "2026-11-03")
        h.add(c(3, true), "2026-11-03")
        assertEquals(2, h.sentToday("2026-11-03"))
        assertEquals(0, h.sentToday("2026-11-04"))
        h.add(c(4, true), "2026-11-04")
        assertEquals(1, h.sentToday("2026-11-04"))
    }

    @Test fun survivesJsonRoundTrip() {
        val h = History()
        h.add(c(1, true), "d"); h.add(c(2, false), "d")
        val back = History.fromJson(h.toJson())
        assertEquals(h.entries, back.entries)
        assertEquals(1, back.sentToday("d"))
    }

    @Test fun masksPhoneAndTrimsPreview() {
        assertEquals("0199", History.last4("+1 (940) 555-0199"))
        assertEquals("12", History.last4("12"))
        assertEquals("Hi there", History.preview("  Hi\n  there "))
        val long = "Hi Ana! This is a reminder of your appointment tomorrow at 2:00 PM."
        val p = History.preview(long)
        assertTrue(p.endsWith("…"))
        assertTrue(p.length <= 41)
    }
}
