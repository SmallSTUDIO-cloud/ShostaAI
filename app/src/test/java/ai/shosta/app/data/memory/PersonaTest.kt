package ai.shosta.app.data.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonaTest {

    @Test
    fun exactlyFourResponseStyles() {
        assertEquals(4, ResponseStyle.entries.size)
        assertEquals(
            setOf("GENERAL", "PROFESSIONAL", "FRIENDLY", "GEN_Z"),
            ResponseStyle.entries.map { it.name }.toSet(),
        )
    }

    @Test
    fun exactlySixTaskModes() {
        assertEquals(6, TaskMode.entries.size)
        assertEquals(
            setOf("GENERAL_CHAT", "TEACHER", "CODER", "HEALTH", "PLAN", "WRITING"),
            TaskMode.entries.map { it.name }.toSet(),
        )
    }

    @Test
    fun defaultsProduceNoDirective() {
        assertEquals("", Persona.directive(ResponseStyle.GENERAL, TaskMode.GENERAL_CHAT))
    }

    @Test
    fun everyNonDefaultCombinationProducesFencedDirective() {
        val styles = ResponseStyle.entries
        val modes = TaskMode.entries
        for (st in styles) for (m in modes) {
            val d = Persona.directive(st, m)
            if (st == ResponseStyle.GENERAL && m == TaskMode.GENERAL_CHAT) {
                assertEquals("defaults must be free", "", d)
            } else {
                assertTrue("style=$st mode=$m", d.startsWith(Persona.FENCE_OPEN))
                assertTrue("style=$st mode=$m", d.trimEnd().endsWith(Persona.FENCE_CLOSE))
            }
        }
    }

    @Test
    fun everyNonDefaultStyleAndModeHasNonBlankDirective() {
        for (st in ResponseStyle.entries) {
            if (st != ResponseStyle.GENERAL) assertTrue(st.name, st.directive.isNotBlank())
        }
        for (m in TaskMode.entries) {
            if (m != TaskMode.GENERAL_CHAT) assertTrue(m.name, m.directive.isNotBlank())
        }
    }

    @Test
    fun fencedDirectiveRoundTripsThroughPrefKeys() {
        for (st in ResponseStyle.entries) {
            assertEquals(st, Persona.styleFromPref(st.name))
        }
        for (m in TaskMode.entries) {
            assertEquals(m, Persona.modeFromPref(m.name))
        }
        // unknown / corrupt values fall back to defaults safely
        assertEquals(ResponseStyle.GENERAL, Persona.styleFromPref("NOPE"))
        assertEquals(ResponseStyle.GENERAL, Persona.styleFromPref(null))
        assertEquals(TaskMode.GENERAL_CHAT, Persona.modeFromPref("NOPE"))
        assertEquals(TaskMode.GENERAL_CHAT, Persona.modeFromPref(null))
    }

    @Test
    fun healthModeIncludesMedicalSafetyFraming() {
        assertTrue(TaskMode.HEALTH.directive.contains("emergency", ignoreCase = true))
        assertTrue(TaskMode.HEALTH.directive.contains("never diagnose", ignoreCase = true))
    }

    @Test
    fun genZStaysHonest() {
        assertTrue(ResponseStyle.GEN_Z.directive.contains("honest", ignoreCase = true))
    }

    @Test
    fun labelsCompose() {
        assertEquals("Teacher · Friendly", Persona.label(ResponseStyle.FRIENDLY, TaskMode.TEACHER))
    }
}
