package ai.freefall.android

import ai.freefall.android.safety.PowerGuard
import ai.freefall.android.safety.PowerMode
import ai.freefall.android.safety.PowerSnapshot
import ai.freefall.android.safety.ThermalState
import ai.freefall.android.skills.BuiltInRoles
import ai.freefall.android.skills.CoworkerRole
import ai.freefall.android.skills.CoworkerSkill
import ai.freefall.android.skills.FlowRecorder
import ai.freefall.android.skills.InMemorySkillStorage
import ai.freefall.android.skills.RecordedStep
import ai.freefall.android.skills.SkillCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillFlowTest {

    @Test
    fun flowRecorderCapturesSemanticStepsAndRedactsPasswords() {
        val recorder = FlowRecorder()
        recorder.start()
        assertTrue(recorder.isRecording)

        recorder.recordEvent("click", "com.android.settings", "android.widget.TextView", "Network & internet")
        recorder.recordEvent("type", "com.example.app", "android.widget.EditText", "Password", text = "secret123", isPassword = true)
        recorder.recordEvent("type", "com.example.app", "android.widget.EditText", "Search", text = "w")
        recorder.recordEvent("type", "com.example.app", "android.widget.EditText", "Search", text = "wifi")

        val steps = recorder.stop()
        assertFalse(recorder.isRecording)
        assertTrue(steps.any { it.action == "open" && it.packageName == "com.android.settings" })
        assertTrue(steps.any { it.action == "click" && it.label == "Network & internet" })

        val pwStep = steps.first { it.label == "[password]" }
        assertEquals("", pwStep.text)

        val searchSteps = steps.filter { it.label == "Search" }
        assertEquals(1, searchSteps.size)
        assertEquals("wifi", searchSteps.first().text)
    }

    @Test
    fun skillStoreFiltersByCategoryAndBuildsPrompt() {
        val store = InMemorySkillStorage()
        val custom = CoworkerSkill(
            id = "custom_1",
            name = "Morning Flow",
            categoryName = SkillCategory.CUSTOM_FLOW.name,
            description = "Demo flow",
            promptGuide = "Run demo flow",
            recordedSteps = listOf(
                RecordedStep("open", "com.android.settings", "App", "com.android.settings"),
                RecordedStep("click", "com.android.settings", "TextView", "Battery")
            ),
            isCustom = true
        )
        store.saveCustomSkill(custom)

        val customOnly = store.allSkills(SkillCategory.CUSTOM_FLOW)
        assertEquals(1, customOnly.size)
        assertEquals("Morning Flow", customOnly.first().name)

        val prompt = custom.buildTaskPrompt("check percentage")
        assertTrue(prompt.contains("1. Open app 'com.android.settings'"))
        assertTrue(prompt.contains("2. Tap 'Battery' (TextView)"))
        assertTrue(prompt.contains("User note: check percentage"))
    }

    @Test
    fun powerGuardAdaptsToThermalAndBatteryState() {
        val idleBalanced = PowerGuard.effectiveConfig(PowerSnapshot(mode = PowerMode.BALANCED), taskActive = false)
        val activeBalanced = PowerGuard.effectiveConfig(PowerSnapshot(mode = PowerMode.BALANCED), taskActive = true)
        assertEquals(2000L, idleBalanced.captureIntervalMs)
        assertEquals(500L, activeBalanced.captureIntervalMs)
        assertFalse(activeBalanced.pausedForHeat)

        val warm = PowerGuard.effectiveConfig(
            PowerSnapshot(mode = PowerMode.FAST, thermal = ThermalState.WARM),
            taskActive = true
        )
        assertEquals(850L, warm.captureIntervalMs)
        assertEquals(768, warm.maxEdge)

        val lowBat = PowerGuard.effectiveConfig(
            PowerSnapshot(mode = PowerMode.FAST, batteryPct = 15),
            taskActive = true
        )
        assertEquals(850L, lowBat.captureIntervalMs)
        assertEquals(67, PowerGuard.computeBatteryPct(67, 100))
        assertEquals(50, PowerGuard.computeBatteryPct(5, 10))
        assertEquals(null, PowerGuard.computeBatteryPct(-1, 100))

        val hot = PowerGuard.effectiveConfig(
            PowerSnapshot(mode = PowerMode.FAST, thermal = ThermalState.HOT),
            taskActive = true
        )
        assertTrue(hot.pausedForHeat)
        assertEquals(3000L, hot.captureIntervalMs)
    }

    @Test
    fun skillStoreSupportsBuiltInAndCustomRoles() {
        val store = InMemorySkillStorage()
        assertEquals(10, BuiltInRoles.defaults.size)
        assertTrue(store.allRoles().any { it.title == "DevOps" })
        assertTrue(store.allRoles().any { it.title == "Security Expert" })
        assertTrue(store.allRoles().any { it.title == "Senior Software Engineer" })

        val customRole = CoworkerRole(
            id = "role_custom_qa",
            title = "QA Lead",
            personaInstruction = "Verify every screen state and check for regressions.",
            strictConfirm = true,
            isCustom = true
        )
        store.saveCustomRole(customRole)
        store.setActiveRoleId(customRole.id)

        assertEquals("QA Lead", store.activeRole().title)
        assertTrue(store.activeRole().strictConfirm)

        store.deleteCustomRole(customRole.id)
        assertEquals("General Coworker", store.activeRole().title)
        assertTrue(ai.freefall.android.skills.BuiltInSkills.defaults.size >= 10)
        assertTrue(ai.freefall.android.skills.BuiltInSkills.defaults.any { it.id == "builtin_launcher_finder" })
    }
}
