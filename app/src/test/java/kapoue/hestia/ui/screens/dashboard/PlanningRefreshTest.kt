package kapoue.hestia.ui.screens.dashboard

import kapoue.hestia.data.local.entity.Device
import kapoue.hestia.domain.model.DeviceType
import kapoue.hestia.domain.model.Planning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class PlanningRefreshTest {
    private fun device(id: Long, ip: String, channel: Int = 0) =
        Device(id = id, name = "d$id", ipAddress = ip, switchId = channel, type = DeviceType.PLUG)

    private val strip = listOf(device(1, "192.168.1.97", 0), device(2, "192.168.1.97", 1))
    private val plug = device(3, "192.168.1.96")
    private val all = strip + plug

    @Test fun `first poll reads everything, channels of one device grouped together`() {
        val groups = planningReadGroups(all, emptyMap(), 1_000) { true }
        assertEquals(listOf(strip, listOf(plug)), groups)
    }

    @Test fun `a channel read less than 30 seconds ago is not read again`() {
        val loadedAt = mapOf(1L to 10_000L, 2L to 10_000L, 3L to 10_000L)
        assertTrue(planningReadGroups(all, loadedAt, 10_000 + PLANNINGS_RELOAD_MS - 1) { true }.isEmpty())
        assertEquals(2, planningReadGroups(all, loadedAt, 10_000 + PLANNINGS_RELOAD_MS) { true }.size)
    }

    @Test fun `only the channels that are due are read`() {
        val loadedAt = mapOf(1L to 50_000L, 3L to 50_000L)
        assertEquals(listOf(listOf(strip[1])), planningReadGroups(all, loadedAt, 55_000) { true })
    }

    @Test fun `a channel that does not answer locally is skipped`() {
        val groups = planningReadGroups(all, emptyMap(), 1_000) { it.id != 3L }
        assertEquals(listOf(strip), groups)
    }

    @Test fun `the running presence is found in the list already read`() {
        val days = (0..6).toSet()
        val precise = Planning(8, 0, 23, 0, days, onJobId = 1)
        val presence = Planning(18, 0, 22, 0, days, marginMinutes = 10)
        val evening = LocalDateTime.of(2026, 12, 22, 20, 0)
        assertEquals(PresenceInfo(18, 0, 22, 0), activePresence(listOf(precise, presence), evening))
        assertNull(activePresence(listOf(precise, presence), LocalDateTime.of(2026, 12, 22, 12, 0)))
        assertNull(activePresence(listOf(precise), evening))
    }
}
