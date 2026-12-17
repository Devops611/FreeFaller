package ai.freefall.android.skills

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

enum class SkillCategory(val label: String) {
    ALL("All"),
    COMMUNICATION("Messaging"),
    PRODUCTIVITY("Productivity"),
    BROWSER("Browser & Media"),
    CUSTOM_FLOW("Recorded Flows")
}

@Serializable
data class RecordedStep(
    val action: String, // "click" | "type" | "open" | "scroll"
    val packageName: String,
    val role: String,
    val label: String,
    val text: String = ""
) {
    fun describe(): String = when (action) {
        "open" -> "Open app '$packageName'"
        "type" -> "Type into '$label' (${role}) in $packageName"
        "scroll" -> "Scroll in $packageName"
        else -> if (label.isNotBlank()) "Tap '$label' ($role) in $packageName" else "Tap $role in $packageName"
    }
}

@Serializable
data class CoworkerSkill(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val categoryName: String,
    val description: String,
    val promptGuide: String,
    val recordedSteps: List<RecordedStep> = emptyList(),
    val isCustom: Boolean = false
) {
    val category: SkillCategory
        get() = SkillCategory.entries.firstOrNull { it.name == categoryName } ?: SkillCategory.PRODUCTIVITY

    fun buildTaskPrompt(extraInstruction: String = ""): String = buildString {
        append(promptGuide)
        if (recordedSteps.isNotEmpty()) {
            appendLine()
            appendLine("Follow this demonstrated user workflow step by step (match by element label #N):")
            recordedSteps.forEachIndexed { idx, step ->
                appendLine("${idx + 1}. ${step.describe()}")
            }
        }
        if (extraInstruction.isNotBlank()) {
            appendLine()
            append("User note: $extraInstruction")
        }
    }.trim()
}

/**
 * Privacy-safe flow recorder that captures semantic UI steps (never raw password text)
 * while the user demonstrates a workflow on their phone.
 */
class FlowRecorder {
    private val steps = mutableListOf<RecordedStep>()
    private var lastApp: String? = null

    @Volatile
    var isRecording: Boolean = false
        private set

    fun start() {
        synchronized(steps) {
            steps.clear()
            lastApp = null
        }
        isRecording = true
    }

    fun stop(): List<RecordedStep> {
        isRecording = false
        return synchronized(steps) { steps.toList() }
    }

    fun currentCount(): Int = synchronized(steps) { steps.size }

    fun recordEvent(
        action: String,
        packageName: String,
        role: String,
        label: String,
        text: String = "",
        isPassword: Boolean = false
    ) {
        if (!isRecording || packageName.isBlank()) return
        if (packageName == "com.moboperator.android") return

        val safeLabel = if (isPassword) "[password]" else label.trim().take(60)
        val safeText = if (isPassword) "" else text.trim().take(80)

        synchronized(steps) {
            if (packageName != lastApp && action != "open") {
                lastApp = packageName
                steps.add(RecordedStep(action = "open", packageName = packageName, role = "App", label = packageName))
            }
            val candidate = RecordedStep(
                action = action,
                packageName = packageName,
                role = role.substringAfterLast('.').ifBlank { "View" },
                label = safeLabel,
                text = safeText
            )
            // Coalesce consecutive typing/scroll events on the same target
            val prev = steps.lastOrNull()
            if (prev != null && prev.action == candidate.action && prev.packageName == candidate.packageName &&
                prev.label == candidate.label && (candidate.action == "type" || candidate.action == "scroll")
            ) {
                steps[steps.lastIndex] = candidate
            } else if (steps.size < MAX_STEPS) {
                steps.add(candidate)
            }
        }
    }

    companion object {
        const val MAX_STEPS = 40
    }
}

interface SkillStorage {
    fun getCustomSkills(): List<CoworkerSkill>
    fun saveCustomSkill(skill: CoworkerSkill)
    fun deleteCustomSkill(id: String)

    fun allSkills(category: SkillCategory = SkillCategory.ALL): List<CoworkerSkill> {
        val combined = BuiltInSkills.defaults + getCustomSkills()
        return if (category == SkillCategory.ALL) combined else combined.filter { it.category == category }
    }
}

class SkillStore(context: Context) : SkillStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override fun getCustomSkills(): List<CoworkerSkill> {
        val raw = prefs.getString(KEY_SKILLS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<CoworkerSkill>>(raw) }.getOrDefault(emptyList())
    }

    override fun saveCustomSkill(skill: CoworkerSkill) {
        val list = getCustomSkills().toMutableList()
        val idx = list.indexOfFirst { it.id == skill.id }
        if (idx >= 0) list[idx] = skill else list.add(0, skill)
        prefs.edit().putString(KEY_SKILLS, json.encodeToString(list)).apply()
    }

    override fun deleteCustomSkill(id: String) {
        val filtered = getCustomSkills().filterNot { it.id == id }
        prefs.edit().putString(KEY_SKILLS, json.encodeToString(filtered)).apply()
    }

    companion object {
        private const val PREFS_NAME = "moboperator_skills"
        private const val KEY_SKILLS = "custom_skills_v1"
    }
}

class InMemorySkillStorage : SkillStorage {
    private val list = mutableListOf<CoworkerSkill>()
    override fun getCustomSkills(): List<CoworkerSkill> = list.toList()
    override fun saveCustomSkill(skill: CoworkerSkill) {
        val idx = list.indexOfFirst { it.id == skill.id }
        if (idx >= 0) list[idx] = skill else list.add(0, skill)
    }
    override fun deleteCustomSkill(id: String) {
        list.removeAll { it.id == id }
    }
}

object BuiltInSkills {
    val defaults: List<CoworkerSkill> = listOf(
        CoworkerSkill(
            id = "builtin_wifi",
            name = "Wi-Fi Settings",
            categoryName = SkillCategory.PRODUCTIVITY.name,
            description = "Open Settings and navigate to Wi-Fi / Network",
            promptGuide = "Open Settings, find Network & internet or Wi-Fi, open it, then report current Wi-Fi state and stop."
        ),
        CoworkerSkill(
            id = "builtin_whatsapp_check",
            name = "Check Messages",
            categoryName = SkillCategory.COMMUNICATION.name,
            description = "Open WhatsApp / Messages and summarize unread chats",
            promptGuide = "Open WhatsApp or Messages, check the top unread conversations without sending anything, summarize briefly via say, and stop."
        ),
        CoworkerSkill(
            id = "builtin_youtube_search",
            name = "YouTube Search",
            categoryName = SkillCategory.BROWSER.name,
            description = "Open YouTube and search for a topic",
            promptGuide = "Open YouTube, tap the Search icon, type the requested topic, press Search, and stop."
        ),
        CoworkerSkill(
            id = "builtin_battery",
            name = "Battery Status",
            categoryName = SkillCategory.PRODUCTIVITY.name,
            description = "Check phone battery usage in Settings",
            promptGuide = "Open Settings, open Battery, read the battery percentage and status via say, and stop."
        )
    )
}
