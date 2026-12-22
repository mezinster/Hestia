package kapoue.hestia.data.repository

import kapoue.hestia.data.rpc.model.WebhookEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmokeWebhookSyncTest {
    private val name = "hestia_smoke"
    private val events = listOf("smoke.alarm", "smoke.alarm_off", "smoke.alarm_test")

    private fun urls(event: String) = listOf("http://192.168.1.50/rpc/Script.Eval?id=3&code=$event")

    private fun hook(id: Int, event: String, urls: List<String> = urls(event), enable: Boolean = true, name: String? = this.name) =
        WebhookEntry(id = id, cid = 0, enable = enable, event = event, name = name, urls = urls)

    private fun plan(existing: List<WebhookEntry>, urlsFor: (String) -> List<String> = ::urls) =
        planWebhookSync(existing, name, events, urlsFor)

    @Test fun `empty detector gets one webhook per event and no deletion`() {
        val p = plan(emptyList())
        assertEquals(events.map { WebhookToCreate(it, urls(it)) }, p.create)
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test fun `webhooks already in place are left alone`() {
        val p = plan(events.mapIndexed { i, e -> hook(i + 1, e) })
        assertTrue(p.isNoOp)
    }

    @Test fun `changed urls create the replacement and delete the old one`() {
        val old = events.mapIndexed { i, e -> hook(i + 1, e, listOf("http://192.168.1.60/old")) }
        val p = plan(old)
        assertEquals(events, p.create.map { it.event })
        assertEquals(listOf(1, 2, 3), p.deleteIds)
    }

    @Test fun `only the missing event is created`() {
        val p = plan(listOf(hook(1, "smoke.alarm"), hook(2, "smoke.alarm_off")))
        assertEquals(listOf(WebhookToCreate("smoke.alarm_test", urls("smoke.alarm_test"))), p.create)
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test fun `a duplicate is kept once and deleted once`() {
        val p = plan(events.mapIndexed { i, e -> hook(i + 1, e) } + hook(9, "smoke.alarm_test"))
        assertTrue(p.create.isEmpty())
        assertEquals(listOf(9), p.deleteIds)
    }

    @Test fun `a disabled webhook does not count as in place`() {
        val p = plan(listOf(hook(1, "smoke.alarm", enable = false), hook(2, "smoke.alarm_off"), hook(3, "smoke.alarm_test")))
        assertEquals(listOf("smoke.alarm"), p.create.map { it.event })
        assertEquals(listOf(1), p.deleteIds)
    }

    @Test fun `url order matters`() {
        val two = listOf("http://a/x", "http://b/x")
        val p = planWebhookSync(listOf(hook(1, "smoke.alarm", two.reversed())), name, listOf("smoke.alarm")) { two }
        assertEquals(listOf(WebhookToCreate("smoke.alarm", two)), p.create)
        assertEquals(listOf(1), p.deleteIds)
    }

    @Test fun `no wanted url removes every webhook of that name`() {
        val p = plan(events.mapIndexed { i, e -> hook(i + 1, e) }) { emptyList() }
        assertTrue(p.create.isEmpty())
        assertEquals(listOf(1, 2, 3), p.deleteIds)
    }

    @Test fun `webhooks of another name are never touched`() {
        val foreign = listOf(hook(7, "smoke.alarm", name = "hestia_smoke_cutoff"), hook(8, "smoke.alarm", name = null))
        val p = plan(foreign) { emptyList() }
        assertTrue(p.isNoOp)
    }

    @Test fun `an event no longer wanted is deleted`() {
        val p = planWebhookSync(listOf(hook(1, "smoke.alarm"), hook(2, "smoke.gone")), name, listOf("smoke.alarm"), ::urls)
        assertTrue(p.create.isEmpty())
        assertEquals(listOf(2), p.deleteIds)
    }

    @Test fun `webhooks stay untouched only when nothing is ready and a candidate failed`() {
        val ready = RelayDeploy.Ready("192.168.1.50", 3)
        assertTrue(keepWebhooksUntouched(listOf(RelayDeploy.Failed)))
        assertTrue(keepWebhooksUntouched(listOf(RelayDeploy.NoRoom, RelayDeploy.Failed)))
        assertFalse(keepWebhooksUntouched(listOf(ready, RelayDeploy.Failed)))
        assertFalse(keepWebhooksUntouched(listOf(RelayDeploy.NoRoom)))
        assertFalse(keepWebhooksUntouched(emptyList()))
    }
}
