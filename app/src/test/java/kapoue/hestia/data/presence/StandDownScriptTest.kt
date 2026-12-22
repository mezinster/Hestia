package kapoue.hestia.data.presence

import kapoue.hestia.domain.model.PresenceWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Les scripts tournent sur l'appareil : seuls leur texte et leur relecture sont vérifiables ici. */
class StandDownScriptTest {
    private val utcDay = "Math.floor(sys.unixtime / 86400)"
    private val window = PresenceWindow(22, 0, 1, 30, 10, setOf(1, 2, 3))

    private fun supervisor() = PresenceScriptGenerator.generateSupervisor(
        listOf(PresenceScriptGenerator.ChannelConfig(0, "Lamp", listOf(window))),
    )

    @Test fun `the presence tick plans and stands down on local time, never on a UTC day`() {
        val code = supervisor()
        assertFalse(code.contains(utcDay))
        assertTrue(code.contains("let day = ${PresenceScriptGenerator.LOCAL_DAY_JS};"))
        assertTrue(code.contains("if (s.stoodDownUntil && sys.unixtime < s.stoodDownUntil) continue;"))
        assertTrue(code.contains("stoodDownUntil: null"))
    }

    @Test fun `stop for today writes the deadline and keeps the old marker for older scripts`() {
        val eval = PresenceScriptGenerator.evalStopToday(2)
        assertTrue(eval.contains("STATE[i].stoodDownUntil = (function (ws, offs, u)"))
        assertTrue(eval.contains("(CFG[i].windows, STATE[i].off, sys.unixtime)"))
        assertTrue(eval.contains("STATE[i].stoodDownDay = $utcDay;"))
    }

    @Test fun `the deadline expression is self-contained and on one line`() {
        val js = PresenceScriptGenerator.standDownEndJs("W", "O")
        assertFalse(js.contains("\n"))
        assertTrue(js.startsWith("(function (ws, offs, u) {"))
        assertTrue(js.endsWith("})(W, O, sys.unixtime)"))
        // Seule une plage qui passe minuit et s'applique aujourd'hui repousse l'échéance.
        assertTrue(js.contains("if (w[0] <= w[1] || w[3].indexOf(today) < 0) continue;"))
    }

    @Test fun `the button timer ignores its block until the deadline, not for a UTC day`() {
        val code = ButtonTimerScriptGenerator.generate(listOf(ButtonTimerScriptGenerator.ChannelConfig(0, 3600, null, "Plug")), null, "", "")
        assertTrue(code.contains("if (cfg.blockedOffUntil && sys.unixtime < cfg.blockedOffUntil) return false;"))
        assertFalse(code.contains("blockedOffToday"))
    }

    @Test fun `unblocking the button for today uses the same deadline as the presence`() {
        val eval = ButtonTimerScriptGenerator.evalSetBlockedOffToday(1)
        assertTrue(eval.contains("CFG[i].blockedOffUntil = (function (ws, offs, u)"))
        assertTrue(eval.contains("((CFG[i].blocked || []), null, sys.unixtime)"))
        assertTrue(eval.contains("CFG[i].blockedOffToday = $utcDay;"))
    }

    @Test fun `a live snapshot carries the deadline through a rewrite and drops the old UTC day`() {
        val json = """{"cfg":[{"switchId":0,"durationSec":60,"thresholdW":null,"name":"A","blocked":[],"blockedOffUntil":1798000000,"blockedOffToday":20800},""" +
            """{"switchId":1,"durationSec":60,"thresholdW":null,"name":"B","blocked":[],"blockedOffToday":20800}],"state":[{},{}]}"""
        val (configs, _) = ButtonTimerScriptGenerator.parseLiveSnapshot(json)!!
        assertEquals(1798000000L, configs[0].blockedOffUntil)
        assertNull(configs[1].blockedOffUntil)
    }

    @Test fun `only a real smoke alarm is sent with urgent priority`() {
        val code = SmokeRelayScriptGenerator.generate(
            "topic", listOf(SmokeRelayScriptGenerator.DeviceName("AABBCCDDEEFF", "Hall")),
            SmokeRelayScriptGenerator.Bodies("alarm", "off", "test"),
        )
        assertTrue(code.contains("""(event === "smoke.alarm")
            ? { Title: name, Priority: "urgent", Tags: "rotating_light" }
            : { Title: name };""".replace("\n            ", "\n    ")))
        // Identifiant commun à tous les relais : rang du détecteur, événement, minute — jamais sa MAC.
        assertTrue(code.contains("""headers["X-Sequence-ID"] = "hsmk" + JSON.stringify(rank) + code + JSON.stringify(Math.floor(sys.unixtime / 60));"""))
        assertFalse(code.contains(""""hsmk" + mac"""))
    }
}
