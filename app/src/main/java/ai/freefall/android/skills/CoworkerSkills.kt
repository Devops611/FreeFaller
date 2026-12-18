package ai.freefall.android.skills

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class CoworkerRole(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val personaInstruction: String,
    val strictConfirm: Boolean = false,
    val isCustom: Boolean = false
)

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
    val text: String = "",
    val viewId: String = ""
) {
    fun describe(): String {
        val idHint = if (viewId.isNotBlank()) " [id=$viewId]" else ""
        return when (action) {
            "open" -> "Open app '$packageName'"
            "type" -> "Type into '$label' (${role})$idHint in $packageName"
            "scroll" -> "Scroll in $packageName"
            else -> if (label.isNotBlank()) "Tap '$label' ($role)$idHint in $packageName" else "Tap $role$idHint in $packageName"
        }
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
        isPassword: Boolean = false,
        viewId: String = ""
    ) {
        if (!isRecording || packageName.isBlank()) return
        if (packageName == "com.moboperator.android") return

        val safeLabel = if (isPassword) "[password]" else label.trim().take(60)
        val safeText = if (isPassword) "" else text.trim().take(80)
        val safeViewId = viewId.substringAfterLast(":id/", viewId).substringAfterLast('/', viewId).trim().take(48)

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
                text = safeText,
                viewId = safeViewId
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

    fun getCustomRoles(): List<CoworkerRole> = emptyList()
    fun saveCustomRole(role: CoworkerRole) {}
    fun deleteCustomRole(id: String) {}
    fun getActiveRoleId(): String = BuiltInRoles.GENERAL.id
    fun setActiveRoleId(id: String) {}

    fun allRoles(): List<CoworkerRole> = BuiltInRoles.defaults + getCustomRoles()

    fun activeRole(): CoworkerRole {
        val id = getActiveRoleId()
        return allRoles().firstOrNull { it.id == id } ?: BuiltInRoles.GENERAL
    }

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

    override fun getCustomRoles(): List<CoworkerRole> {
        val raw = prefs.getString(KEY_ROLES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<CoworkerRole>>(raw) }.getOrDefault(emptyList())
    }

    override fun saveCustomRole(role: CoworkerRole) {
        val list = getCustomRoles().toMutableList()
        val idx = list.indexOfFirst { it.id == role.id }
        if (idx >= 0) list[idx] = role else list.add(0, role)
        prefs.edit().putString(KEY_ROLES, json.encodeToString(list)).apply()
    }

    override fun deleteCustomRole(id: String) {
        val filtered = getCustomRoles().filterNot { it.id == id }
        prefs.edit().putString(KEY_ROLES, json.encodeToString(filtered)).apply()
        if (getActiveRoleId() == id) setActiveRoleId(BuiltInRoles.GENERAL.id)
    }

    override fun getActiveRoleId(): String =
        prefs.getString(KEY_ACTIVE_ROLE, null)?.takeIf { it.isNotBlank() } ?: BuiltInRoles.GENERAL.id

    override fun setActiveRoleId(id: String) {
        prefs.edit().putString(KEY_ACTIVE_ROLE, id).apply()
    }

    companion object {
        private const val PREFS_NAME = "moboperator_skills"
        private const val KEY_SKILLS = "custom_skills_v1"
        private const val KEY_ROLES = "custom_roles_v1"
        private const val KEY_ACTIVE_ROLE = "active_role_id"
    }
}

class InMemorySkillStorage : SkillStorage {
    private val list = mutableListOf<CoworkerSkill>()
    private val roles = mutableListOf<CoworkerRole>()
    private var activeRole: String = BuiltInRoles.GENERAL.id
    override fun getCustomSkills(): List<CoworkerSkill> = list.toList()
    override fun saveCustomSkill(skill: CoworkerSkill) {
        val idx = list.indexOfFirst { it.id == skill.id }
        if (idx >= 0) list[idx] = skill else list.add(0, skill)
    }
    override fun deleteCustomSkill(id: String) {
        list.removeAll { it.id == id }
    }
    override fun getCustomRoles(): List<CoworkerRole> = roles.toList()
    override fun saveCustomRole(role: CoworkerRole) {
        val idx = roles.indexOfFirst { it.id == role.id }
        if (idx >= 0) roles[idx] = role else roles.add(0, role)
    }
    override fun deleteCustomRole(id: String) {
        roles.removeAll { it.id == id }
    }
    override fun getActiveRoleId(): String = activeRole
    override fun setActiveRoleId(id: String) {
        activeRole = id
    }
}

object BuiltInRoles {
    val GENERAL = CoworkerRole(
        id = "role_general",
        title = "General Coworker",
        personaInstruction = "Operate Android apps accurately and efficiently on the user's behalf."
    )
    val defaults: List<CoworkerRole> = listOf(
        GENERAL,
        CoworkerRole(
            id = "role_content_creator",
            title = "Content Creator",
            personaInstruction = "Act as an expert Content Creator coworker (YouTube Studio, Reels, CapCut, Canva, captions, thumbnails). Never publish publicly without confirmation.",
            strictConfirm = true
        ),
        CoworkerRole(
            id = "role_social_media",
            title = "Social Media Expert",
            personaInstruction = "Act as a Social Media Expert coworker (Instagram, X, Facebook, LinkedIn analytics, post drafts, DMs). Never post or send DMs without confirmation.",
            strictConfirm = true
        ),
        CoworkerRole(
            id = "role_marketing",
            title = "Marketing Expert",
            personaInstruction = "Act as a Marketing Expert coworker (campaigns, ad metrics, CRM, copywriting). Never approve ad spend or send blasts without confirmation.",
            strictConfirm = true
        ),
        CoworkerRole(
            id = "role_developer",
            title = "Developer",
            personaInstruction = "Act as a software Developer coworker (GitHub, Termux, API clients, bug triage, logs)."
        ),
        CoworkerRole(
            id = "role_senior_swe",
            title = "Senior Software Engineer",
            personaInstruction = "Act as a Senior Software Engineer coworker: verify system architecture, edge cases, tests, and PR diffs carefully before acting."
        ),
        CoworkerRole(
            id = "role_senior_dev",
            title = "Senior Software Developer",
            personaInstruction = "Act as a Senior Software Developer coworker: prioritize clean builds, regression checks, and precise technical summaries."
        ),
        CoworkerRole(
            id = "role_devops",
            title = "DevOps",
            personaInstruction = "Act as a DevOps coworker (GitHub Actions, CI/CD pipelines, server/cloud consoles, logs). Confirm before restarts or production changes.",
            strictConfirm = true
        ),
        CoworkerRole(
            id = "role_networking",
            title = "Networking Expert",
            personaInstruction = "Act as a Networking Expert coworker (Wi-Fi, DNS, VPN, IP diagnostics, router/network settings)."
        ),
        CoworkerRole(
            id = "role_security",
            title = "Security Expert",
            personaInstruction = "Act as a Security Expert coworker: audit app permissions, 2FA, and privacy settings with zero unsafe shortcuts; always confirm before changing security settings.",
            strictConfirm = true
        )
    )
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
        ),
        CoworkerSkill(
            id = "builtin_launcher_finder",
            name = "Launcher Smart Finder",
            categoryName = SkillCategory.PRODUCTIVITY.name,
            description = "Find & open any app without blind drawer scrolling",
            promptGuide = "Use open \"App Name\" directly first; if needed, use the launcher search bar instead of repeatedly dragging the app drawer."
        ),
        CoworkerSkill(
            id = "builtin_wifi_troubleshoot",
            name = "Wi-Fi Troubleshooter",
            categoryName = SkillCategory.PRODUCTIVITY.name,
            description = "Jump directly to Wi-Fi settings & report connection",
            promptGuide = "Use open_settings wifi, inspect the active network state and signal/errors, summarize via say, and finish with done."
        ),
        CoworkerSkill(
            id = "builtin_social_drafter",
            name = "Social Post Drafter",
            categoryName = SkillCategory.COMMUNICATION.name,
            description = "Draft post/caption & pause before publishing",
            promptGuide = "Open the target social app, fill the caption/post field using #N element commands, then STOP and ask for user confirmation before tapping Post or Publish."
        ),
        CoworkerSkill(
            id = "builtin_screen_reader",
            name = "Screen Summarizer",
            categoryName = SkillCategory.PRODUCTIVITY.name,
            description = "Read and summarize the current screen without tapping",
            promptGuide = "Read the current screen elements and screenshot carefully without clicking anything; answer concisely via say and finish immediately with done."
        ),
        CoworkerSkill(
            id = "builtin_form_filler",
            name = "Smart Form Filler",
            categoryName = SkillCategory.PRODUCTIVITY.name,
            description = "Fill visible form fields and stop before Submit",
            promptGuide = "Fill each visible #N editable field accurately with type #N, then stop before clicking Submit/Confirm/Pay and tell the user via say."
        ),
        CoworkerSkill(
            id = "builtin_notification_triage",
            name = "Notification Triage",
            categoryName = SkillCategory.COMMUNICATION.name,
            description = "Open notification shade and summarize recent alerts",
            promptGuide = "Run press notifications, inspect the top notifications, summarize what matters via say, and finish with done."
        )
    )
}
