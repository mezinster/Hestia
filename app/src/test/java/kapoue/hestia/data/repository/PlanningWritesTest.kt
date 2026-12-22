package kapoue.hestia.data.repository

import kapoue.hestia.data.rpc.model.ScheduleCall
import kapoue.hestia.data.rpc.model.ScheduleJob
import kapoue.hestia.data.rpc.model.ScriptEntry
import kapoue.hestia.domain.model.Planning
import kapoue.hestia.domain.model.isActiveAt
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class PlanningWritesTest {
    private fun script(id: Int, name: String? = "hestia_pcut_$id", running: Boolean = false) =
        ScriptEntry(id = id, name = name, enable = false, running = running)

    private fun job(id: Int, vararg calls: Pair<String, Int>) = ScheduleJob(
        id = id,
        timespec = "0 0 8 * * *",
        calls = calls.map { (method, scriptId) -> ScheduleCall(method, buildJsonObject { put("id", scriptId) }) },
    )

    @Test fun `a cut-off script no job calls is an orphan`() =
        assertEquals(listOf(5), orphanCutoffScriptIds(listOf(script(5)), emptyList()))

    @Test fun `a script started or evaluated by a job is kept`() {
        val jobs = listOf(job(1, "Switch.Set" to 0, "Script.Start" to 5), job(2, "Script.Eval" to 6))
        assertEquals(listOf(7), orphanCutoffScriptIds(listOf(script(5), script(6), script(7)), jobs))
    }

    @Test fun `a switch id never counts as a script call`() =
        assertEquals(listOf(0), orphanCutoffScriptIds(listOf(script(0)), listOf(job(1, "Switch.Set" to 0))))

    @Test fun `a running orphan is left alone`() =
        assertTrue(orphanCutoffScriptIds(listOf(script(5, running = true)), emptyList()).isEmpty())

    @Test fun `other scripts are never orphans`() {
        val others = listOf(script(1, "hestia_charge"), script(2, "hestia_smoke_relay"), script(3, "mine"), script(4, null))
        assertTrue(orphanCutoffScriptIds(others, emptyList()).isEmpty())
    }

    @Test fun `a job that deletes programs does not count as calling a script`() =
        assertEquals(listOf(5), orphanCutoffScriptIds(listOf(script(5)), listOf(job(1, "Schedule.Delete" to 5))))

    @Test fun `a one-time switch-off keeps its calls first, then deletes both programs`() {
        val off = job(8, "Switch.Set" to 0, "Script.Eval" to 4).calls
        val calls = onceSelfCleaningCalls(off, onJobId = 7, offJobId = 8)
        assertEquals(listOf("Switch.Set", "Script.Eval", "Schedule.Delete", "Schedule.Delete"), calls.map { it.method })
        assertEquals(off, calls.take(2))
        assertEquals(listOf("""{"id":7}""", """{"id":8}"""), calls.drop(2).map { it.params.toString() })
    }

    @Test fun `making a switch-off self-cleaning twice does not stack deletions`() {
        val once = onceSelfCleaningCalls(job(8, "Switch.Set" to 0).calls, 7, 8)
        assertEquals(once, onceSelfCleaningCalls(once, 7, 8))
    }

    @Test fun `threshold is unread only when a cut-off script exists without a value`() {
        val days = (0..6).toSet()
        assertTrue(Planning(8, 0, 10, 0, days, cutoffScriptId = 3).thresholdUnread)
        assertFalse(Planning(8, 0, 10, 0, days, cutoffScriptId = 3, cutoffThresholdW = 5).thresholdUnread)
        assertFalse(Planning(8, 0, 10, 0, days).thresholdUnread)
    }

    @Test fun `a planning disabled on the device is never active`() {
        val days = (0..6).toSet()
        val noon = LocalDateTime.of(2026, 12, 22, 9, 0)
        assertTrue(Planning(8, 0, 10, 0, days, onJobId = 1).isActiveAt(noon))
        assertFalse(Planning(8, 0, 10, 0, days, onJobId = 1, enabled = false).isActiveAt(noon))
    }

    @Test fun `a disabled threshold planning in its window is rewritten at once, not held back`() {
        val days = (0..6).toSet()
        val disabled = Planning(8, 0, 10, 0, days, onJobId = 1, cutoffScriptId = 3, cutoffThresholdW = 5, enabled = false)
        val split = splitThresholdInSlot(listOf(disabled), LocalDateTime.of(2026, 12, 22, 9, 0))
        assertEquals(listOf(disabled), split.rewriteNow)
    }

    @Test fun `a planning with an unread threshold is never rewritten by a resync`() {
        val days = (0..6).toSet()
        val unread = Planning(18, 0, 20, 0, days, onJobId = 1, cutoffScriptId = 3)
        val plain = Planning(8, 0, 10, 0, days, onJobId = 2)
        val split = splitThresholdInSlot(listOf(unread, plain), LocalDateTime.of(2026, 12, 22, 12, 0))
        assertEquals(listOf(unread), split.inSlot)
        assertEquals(listOf(plain), split.rewriteNow)
    }
}
