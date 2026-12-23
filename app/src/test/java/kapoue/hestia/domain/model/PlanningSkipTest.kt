package kapoue.hestia.domain.model

import kapoue.hestia.data.repository.attachSkips
import kapoue.hestia.data.repository.resumeCalls
import kapoue.hestia.data.rpc.ScheduleCodec
import kapoue.hestia.data.rpc.model.ScheduleCall
import kapoue.hestia.data.rpc.model.ScheduleJob
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class PlanningSkipTest {
    // 2026-12-22 est un mardi (jour cron 2).
    private val tuesdayNine = LocalDateTime.of(2026, 12, 22, 9, 0)
    private val allDays = (0..6).toSet()

    private fun planning(start: Int, end: Int, days: Set<Int> = allDays, enabled: Boolean = true) =
        Planning(start, 0, end, 0, days, onJobId = 1, offJobId = 2, enabled = enabled)

    @Test fun `the next slot is later today when it has not started`() {
        val slot = planning(18, 20).nextSlot(tuesdayNine)!!
        assertEquals(LocalDateTime.of(2026, 12, 22, 18, 0), slot.start)
        assertEquals(LocalDateTime.of(2026, 12, 22, 20, 0), slot.end)
    }

    @Test fun `a slot already started is not the next one`() {
        assertEquals(LocalDateTime.of(2026, 12, 23, 8, 0), planning(8, 10).nextSlot(tuesdayNine)!!.start)
        // À l'heure pile du début, le créneau a commencé.
        assertEquals(LocalDateTime.of(2026, 12, 23, 9, 0), planning(9, 10).nextSlot(tuesdayNine)!!.start)
    }

    @Test fun `the next slot follows the planning's days and ends the next day overnight`() {
        val fridayNight = planning(22, 1, days = setOf(5)).nextSlot(tuesdayNine)!!
        assertEquals(LocalDateTime.of(2026, 12, 25, 22, 0), fridayNight.start)
        assertEquals(LocalDateTime.of(2026, 12, 26, 1, 0), fridayNight.end)
        assertEquals(LocalDateTime.of(2026, 12, 26, 1, 1), resumeInstant(fridayNight))
    }

    @Test fun `a weekly planning whose slot started today comes back next week`() =
        assertEquals(LocalDateTime.of(2026, 12, 29, 8, 0), planning(8, 10, days = setOf(2)).nextSlot(tuesdayNine)!!.start)

    @Test fun `one-time plannings and presence have no next slot`() {
        assertNull(Planning(18, 0, 20, 0, emptySet(), date = tuesdayNine.toLocalDate()).nextSlot(tuesdayNine))
        assertNull(Planning(18, 0, 20, 0, allDays, marginMinutes = 10).nextSlot(tuesdayNine))
    }

    @Test fun `skipping is offered only for an idle, enabled, recurring planning`() {
        assertTrue(planning(18, 20).canSkipNext(tuesdayNine))
        // En cours : son extinction serait désactivée avec le reste.
        assertFalse(planning(8, 10).canSkipNext(tuesdayNine))
        assertFalse(planning(18, 20, enabled = false).canSkipNext(tuesdayNine))
        assertFalse(planning(18, 20).copy(skip = PlanningSkip(9, tuesdayNine)).canSkipNext(tuesdayNine))
        assertFalse(planning(18, 20).copy(onJobId = null).canSkipNext(tuesdayNine))
    }

    private fun job(id: Int, timespec: String, calls: List<ScheduleCall>) = ScheduleJob(id = id, timespec = timespec, calls = calls)

    private val resumeAt = LocalDateTime.of(2026, 12, 22, 20, 1)
    private val resumeSpec = ScheduleCodec.timespecOnce(20, 1, resumeAt.toLocalDate())

    @Test fun `resume calls re-enable both programs then delete the resume program`() {
        val calls = resumeCalls(listOf(2, 1), selfId = 9)
        assertEquals(listOf("Schedule.Update", "Schedule.Update", "Schedule.Delete"), calls.map { it.method })
        assertEquals(listOf("""{"id":2,"enable":true}""", """{"id":1,"enable":true}""", """{"id":9}"""), calls.map { it.params.toString() })
        assertEquals(2, resumeCalls(listOf(2, 1), selfId = null).size)
    }

    @Test fun `a resume program is attached to the planning it re-enables`() {
        val skipped = planning(18, 20, enabled = false)
        val other = planning(6, 7).copy(onJobId = 3, offJobId = 4)
        val result = attachSkips(listOf(skipped, other), listOf(job(9, resumeSpec, resumeCalls(listOf(2, 1), 9))))
        assertEquals(PlanningSkip(9, resumeAt), result[0].skip)
        assertNull(result[1].skip)
    }

    @Test fun `programs that are not resume programs are ignored`() {
        val p = planning(18, 20, enabled = false)
        val switchCall = ScheduleCall("Switch.Set", buildJsonObject { put("id", 0); put("on", false) })
        val selfCleaningOff = job(2, resumeSpec, listOf(switchCall) + resumeCalls(listOf(1), 2))
        val notSelfDeleting = job(9, resumeSpec, resumeCalls(listOf(2, 1), selfId = null))
        val notDated = job(9, "0 1 20 * * *", resumeCalls(listOf(2, 1), 9))
        val disabling = job(9, resumeSpec, listOf(ScheduleCall("Schedule.Update", buildJsonObject { put("id", 1); put("enable", false) })) + resumeCalls(emptyList(), 9))
        for (j in listOf(selfCleaningOff, notSelfDeleting, notDated, disabling)) {
            assertNull(j.toString(), attachSkips(listOf(p), listOf(j)).single().skip)
        }
    }
}
