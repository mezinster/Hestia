package kapoue.hestia.domain.model

import kapoue.hestia.data.rpc.WeekCodec
import kapoue.hestia.data.rpc.WeekPlan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class PlanningWeekTest {
    private val days = (0..6).toSet()
    private val nine = LocalDateTime.of(2026, 12, 22, 9, 0)

    private fun planning(week: PlanningWeek?, enabled: Boolean = true, start: Int = 8, end: Int = 10) =
        Planning(start, 0, end, 0, days, onJobId = 1, offJobId = 2, enabled = enabled, week = week)

    @Test fun `only an A and a B planning may overlap`() {
        assertTrue(neverSameWeek(PlanningWeek.A, PlanningWeek.B))
        assertFalse(neverSameWeek(PlanningWeek.A, PlanningWeek.A))
        assertFalse(neverSameWeek(null, PlanningWeek.B))
        assertFalse(neverSameWeek(null, null))
    }

    @Test fun `off week means a week planning that is not the current one`() {
        assertTrue(planning(PlanningWeek.B).isOffWeek(PlanningWeek.A))
        assertFalse(planning(PlanningWeek.A).isOffWeek(PlanningWeek.A))
        assertFalse(planning(null).isOffWeek(PlanningWeek.A))
        assertFalse(planning(PlanningWeek.B).isOffWeek(null))
    }

    @Test fun `a new planning is enabled unless it belongs to the other week`() {
        assertTrue(jobsEnabledAfterWrite(null, null, null))
        assertTrue(jobsEnabledAfterWrite(PlanningWeek.A, null, null))
        assertTrue(jobsEnabledAfterWrite(PlanningWeek.A, PlanningWeek.A, null))
        assertFalse(jobsEnabledAfterWrite(PlanningWeek.B, PlanningWeek.A, null))
    }

    @Test fun `a rewritten planning keeps a manual disable only while its week is unchanged`() {
        val offByHand = planning(null, enabled = false)
        assertFalse(jobsEnabledAfterWrite(null, PlanningWeek.A, offByHand))
        assertTrue(jobsEnabledAfterWrite(PlanningWeek.A, PlanningWeek.A, offByHand))
        // Passe de la semaine B (désactivée) à la semaine en cours : il doit tourner.
        assertTrue(jobsEnabledAfterWrite(PlanningWeek.A, PlanningWeek.A, planning(PlanningWeek.B, enabled = false)))
        assertFalse(jobsEnabledAfterWrite(PlanningWeek.B, PlanningWeek.A, planning(PlanningWeek.A)))
    }

    @Test fun `switching reports the planning it stops and the one it starts`() {
        val runningA = planning(PlanningWeek.A)
        val idleB = planning(PlanningWeek.B, enabled = false, start = 8, end = 12)
        val laterB = planning(PlanningWeek.B, enabled = false, start = 18, end = 20)
        val effects = weekSwitchEffects(listOf(runningA, laterB, idleB), PlanningWeek.B, nine)
        assertEquals(runningA, effects.stops)
        assertEquals(idleB, effects.starts)
        assertTrue(effects.changesOutput)
    }

    @Test fun `switching outside every window changes nothing on the outlet`() {
        val effects = weekSwitchEffects(listOf(planning(PlanningWeek.A, start = 18, end = 20)), PlanningWeek.B, nine)
        assertNull(effects.stops)
        assertNull(effects.starts)
        assertFalse(effects.changesOutput)
    }

    @Test fun `a device with one free program is full for a planning`() {
        assertTrue(PlanningState(emptyList(), freeJobs = 1).deviceFull)
        assertFalse(PlanningState(emptyList(), freeJobs = 2).deviceFull)
    }

    @Test fun `the week key round-trips in the shared on-device format`() {
        val plan = WeekPlan(PlanningWeek.B, jobsA = setOf(4, 1), jobsB = setOf(7, 9))
        val json = WeekCodec.encode(plan)
        assertEquals("""{"cur":"b","a":[1,4],"b":[7,9]}""", json.toString())
        assertEquals(plan, WeekCodec.decode(json))
        assertEquals(plan, WeekCodec.decode(JsonPrimitive(json.toString())))
        assertEquals("hestia_wk_2", WeekCodec.key(2))
    }

    @Test fun `an unreadable week key means no weeks`() {
        assertNull(WeekCodec.decode(null))
        assertNull(WeekCodec.decode(JsonPrimitive("nope")))
        assertNull(WeekCodec.decode(Json.parseToJsonElement("""{"cur":"c","a":[1]}""")))
    }

    @Test fun `GetMany is read in both firmware shapes, other keys ignored`() {
        val array = Json.parseToJsonElement(
            """{"items":[{"key":"hestia_wk_0","etag":"x","value":{"cur":"a","a":[1,2],"b":[]}},{"key":"other","value":1},{"key":"hestia_wk_x","value":{"cur":"a"}}]}""",
        ) as JsonObject
        assertEquals(mapOf(0 to WeekPlan(PlanningWeek.A, setOf(1, 2))), WeekCodec.decodeMany(array))
        val keyed = Json.parseToJsonElement("""{"items":{"hestia_wk_3":{"etag":"x","value":{"cur":"b","a":[],"b":[5,6]}}}}""") as JsonObject
        assertEquals(mapOf(3 to WeekPlan(PlanningWeek.B, jobsB = setOf(5, 6))), WeekCodec.decodeMany(keyed))
    }

    @Test fun `a week plan forgets programs that left the device`() {
        val plan = WeekPlan(PlanningWeek.A, setOf(1, 2), setOf(3, 4))
        assertEquals(WeekPlan(PlanningWeek.A, setOf(1), setOf(4)), plan.retainOnly(setOf(1, 4, 9)))
        assertEquals(PlanningWeek.B, plan.weekOf(3))
        assertNull(plan.weekOf(9))
        assertTrue(plan.without(listOf(1, 2, 3, 4)).isEmpty)
        assertEquals(setOf(3, 4, 8), plan.with(PlanningWeek.B, listOf(8)).jobsB)
    }
}
