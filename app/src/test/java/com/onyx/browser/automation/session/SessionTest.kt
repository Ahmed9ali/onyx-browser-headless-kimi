package com.onyx.browser.automation.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    private fun mgr(mem: Long = 4000, low: Boolean = false, cores: Int = 8, limit: Int = 2) =
        AutomationConcurrencyManager({ AutomationConcurrencyManager.Resources(mem, low, false, cores) }, limit)

    @Test fun `third script is queued and started when one ends`() {
        val m = mgr()
        assertEquals(AutomationConcurrencyManager.Admission.Start, m.request("a"))
        assertEquals(AutomationConcurrencyManager.Admission.Start, m.request("b"))
        assertEquals(AutomationConcurrencyManager.Admission.Queued(1), m.request("c"))
        assertEquals("c", m.release("a"))
        assertEquals(2, m.runningCount())
    }
    @Test fun `low memory allows one`() {
        val m = mgr(low = true)
        assertEquals(AutomationConcurrencyManager.Admission.Start, m.request("a"))
        assertTrue(m.request("b") is AutomationConcurrencyManager.Admission.Queued)
    }
    @Test fun `stopping a queued session does not start anything`() {
        val m = mgr(limit = 1)
        m.request("a"); m.request("b")
        assertNull(m.release("b"))
        assertEquals(1, m.runningCount())
    }
    @Test fun `logger hides secrets`() {
        val l = AutomationSessionLogger()
        l.log("Authorization: Bearer abcdefghijklmnop and password=hunter2")
        val line = l.snapshot().single()
        assertFalse(line.contains("abcdefghijklmnop")); assertFalse(line.contains("hunter2"))
    }
    @Test fun `sessions keep separate state`() {
        val r = AutomationSessionRegistry()
        r.add(AutomationSessionState("s1", "x", "A", false)); r.add(AutomationSessionState("s2", "y", "B", true))
        r.update("s1") { it.copy(status = SessionStatus.COMPLETED, totalSteps = 4, completedSteps = 4) }
        val s = r.sessions.value
        assertEquals(SessionStatus.COMPLETED, s.first { it.sessionId == "s1" }.status)
        assertEquals(SessionStatus.QUEUED, s.first { it.sessionId == "s2" }.status)
        assertTrue(r.remove("s1")); assertFalse(r.remove("s2"))
    }
}
