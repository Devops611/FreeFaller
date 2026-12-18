package ai.freefall.android.safety

/**
 * Pure-Kotlin sensitive package detector and PII scrubber.
 * Protects banking/payment/authenticator/password-manager apps and strips
 * card numbers, OTPs, and IDs from text before it leaves the device.
 */
object SensitiveApps {
    private val sensitivePackageMarkers = setOf(
        "authenticator",
        "authy",
        "1password",
        "bitwarden",
        "lastpass",
        "keepass",
        "dashlane",
        "keeper",
        "proton.pass",
        "keyguard",
        "bkash",
        "nagad",
        "rocket",
        "upay",
        "paypal",
        "venmo",
        "cashapp",
        "squareup.cash",
        "google.android.apps.walletnfcrel",
        "google.android.apps.nbu.paisa",
        "phonepe",
        "paytm",
        "revolut",
        "wise",
        "chase",
        "bankofamerica",
        "wellsfargo",
        "citibank",
        "hsbc",
        "banking",
        "mobilebank"
    )

    private val cardRx = Regex("""\b(?:\d[ -]*?){13,19}\b""")
    private val otpContextRx = Regex(
        """(?i)\b(otp|code|pin|passcode|verification|cvv|cvc)\b([^\d]{0,16})(\d{4,8})\b"""
    )
    private val ssnRx = Regex("""\b\d{3}-\d{2}-\d{4}\b""")

    fun isSensitivePackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase()
        if (pkg.isEmpty()) return false
        return sensitivePackageMarkers.any { marker -> marker in pkg }
    }

    fun scrubPii(text: String): String {
        if (text.isBlank()) return text
        var out = cardRx.replace(text, "[REDACTED-CARD]")
        out = otpContextRx.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}[REDACTED-OTP]"
        }
        out = ssnRx.replace(out, "[REDACTED-ID]")
        return out
    }
}
