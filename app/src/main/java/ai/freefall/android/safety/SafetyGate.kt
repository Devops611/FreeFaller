package ai.freefall.android.safety

import ai.freefall.android.brain.Command

enum class VerdictAction { ALLOW, CONFIRM, DENY }

data class Verdict(
    val action: VerdictAction,
    val reason: String = "",
    val fastPath: Boolean = false
)

/**
 * 4-tier SafetyGate (`src/freefall/safety/gate.py`):
 * 1. Hard deny rules (dangerous shell text)
 * 2. Always-confirm rules (newlines in typed text, risky target element names)
 * 3. Fast path for safe plain-text typing/focus on non-password named fields
 * 4. Risk floor / Decider scoring
 */
class SafetyGate(
    private val confirmationsEnabled: Boolean = true,
    private val strictConfirm: Boolean = false
) {
    private val riskyWords = setOf(
        "send", "submit", "pay", "purchase", "buy", "checkout", "confirm order",
        "delete", "remove", "erase", "transfer", "wire", "unsubscribe", "sign out"
    )
    private val dangerousShell = Regex("""(curl|wget)\b.*\|\s*(sh|bash|zsh)\b""", RegexOption.IGNORE_CASE)

    fun assess(
        cmd: Command,
        targetLabel: String = "",
        isPasswordField: Boolean = false,
        targetPackage: String = ""
    ): Verdict {
        if (!cmd.isMutating) return Verdict(VerdictAction.ALLOW, "non-mutating")

        if (cmd is Command.OpenSettings) {
            return Verdict(VerdictAction.ALLOW, "safe settings navigation", fastPath = true)
        }

        if (cmd is Command.Scroll || cmd is Command.ElScroll) {
            if (!SensitiveApps.isSensitivePackage(targetPackage)) {
                return Verdict(VerdictAction.ALLOW, "safe scroll", fastPath = true)
            }
        }

        if (cmd is Command.Press && cmd.keys.singleOrNull() in setOf("back", "home", "recents")) {
            return Verdict(VerdictAction.ALLOW, "safe system navigation", fastPath = true)
        }

        if (cmd is Command.Open && !SensitiveApps.isSensitivePackage(cmd.target)) {
            return Verdict(VerdictAction.ALLOW, "safe app launch", fastPath = true)
        }

        if (cmd is Command.OpenUri) {
            val scheme = cmd.uri.trim().substringBefore(':', "").lowercase()
            if (scheme in setOf("javascript", "file", "content")) {
                return Verdict(VerdictAction.DENY, "blocked unsafe URI scheme '$scheme:'")
            }
            if (scheme in setOf("tel", "sms", "smsto", "upi", "pay", "intent")) {
                return maybeConfirm("URI scheme '$scheme:' may trigger a call, message, or payment")
            }
            return Verdict(VerdictAction.ALLOW, "deep-link navigation")
        }

        if (cmd is Command.Type || cmd is Command.ElType) {
            val text = if (cmd is Command.Type) cmd.text else (cmd as Command.ElType).text
            if (dangerousShell.containsMatchIn(text)) {
                return Verdict(VerdictAction.DENY, "dangerous piped shell command")
            }
            if (text.contains('\n') || text.contains('\r')) {
                return maybeConfirm("typed text contains a line break that may submit/send")
            }
        }

        val normLabel = targetLabel.lowercase()
        if (isPasswordField) {
            return maybeConfirm("target is a password field")
        }
        if (SensitiveApps.isSensitivePackage(targetPackage)) {
            return maybeConfirm("mutating action inside sensitive app '$targetPackage'")
        }
        if (riskyWords.any { it in normLabel }) {
            return maybeConfirm("target element '$targetLabel' looks irreversible")
        }

        if (strictConfirm && (cmd is Command.Click || cmd is Command.LongClick || cmd is Command.Type || cmd is Command.ElType || cmd is Command.OpenUri)) {
            return maybeConfirm("strict role requires confirmation before ${cmd::class.simpleName}")
        }

        if (cmd is Command.ElPress || cmd is Command.ElLongPress || cmd is Command.ElType) {
            if (normLabel.isNotBlank()) {
                return Verdict(VerdictAction.ALLOW, "fast path on '$targetLabel'", fastPath = true)
            }
        }

        return Verdict(VerdictAction.ALLOW, "low risk")
    }

    private fun maybeConfirm(why: String): Verdict =
        if (confirmationsEnabled) Verdict(VerdictAction.CONFIRM, why)
        else Verdict(VerdictAction.ALLOW, "$why (confirmations off)")
}
