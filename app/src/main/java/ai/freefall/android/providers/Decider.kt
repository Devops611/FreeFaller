package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import java.text.Normalizer
import kotlin.math.max

/**
 * Bounded, typed judgment contract (`src/freefall/decide/base.py`).
 * Used for `stepDone`, `needsReplan`, and `risk` scoring.
 */
interface Decider {
    val name: String

    suspend fun stepDone(
        task: String,
        expectedEffect: String,
        frame: ScreenFrame?
    ): Double

    suspend fun needsReplan(
        task: String,
        planSoFar: String,
        frame: ScreenFrame?
    ): Double

    suspend fun risk(
        actionText: String,
        levels: Int = 5
    ): Double
}

/**
 * Offline heuristic decider (`src/freefall/decide/local.py`).
 * Zero network calls, instant, and deliberately conservative on risk keywords.
 */
class LocalDecider : Decider {
    override val name: String = "local"

    override suspend fun stepDone(
        task: String,
        expectedEffect: String,
        frame: ScreenFrame?
    ): Double = 0.5

    override suspend fun needsReplan(
        task: String,
        planSoFar: String,
        frame: ScreenFrame?
    ): Double = 0.1

    override suspend fun risk(actionText: String, levels: Int): Double {
        val trimmed = actionText.trim().lowercase()
        if (trimmed.startsWith("el_scroll ") || trimmed.startsWith("scroll ")) {
            return 0.0
        }
        val top = (levels - 1).coerceAtLeast(1)
        if (isRisky(actionText)) return top.toDouble()
        val normalized = normalize(actionText).replace('_', ' ')
        if (MILD_RX.containsMatchIn(normalized)) return max(1, top / 2).toDouble()
        return 0.0
    }

    companion object {
        private val INVISIBLE_RX = Regex(
            "[\u00ad\u034f\u061c\u115f\u1160\u17b4\u17b5\u180b-\u180f\u200b-\u200f\u202a-\u202e" +
                "\u2060-\u206f\u3164\ufe00-\ufe0f\ufeff\uffa0]"
        )
        private val COMBINING_MARK_RX = Regex("\\p{Mn}+")
        private val MARKED_SAFE_RX = Regex("""\bpagó\b""")

        private val RISKY_RX = Regex(
            """\b(send(?:s|ing)?|sent|submit(?:s|ting)?|submissions?|repl(?:y|ies|ying)|forward(?:s|ing)?|""" +
                """publish(?:es|ing)?|post(?:s|ing)?|tweet(?:s|ing)?|delet(?:e|es|ing|ions?)|remov(?:e|es|ing|al)|""" +
                """eras(?:e|es|ing|ure)|trash(?:es|ing)?|empty(?:ing)?\s+(?:the\s+)?trash|permanently|""" +
                """uninstall(?:s|ing)?|format|rm\s+-rf|drop\s+table|buy(?:s|ing)?|purchas(?:e|es|ing)|pay(?:s|ing)?|""" +
                """payments?|checkout|plac(?:e|es|ing)\s+(?:an?\s+|the\s+|your\s+)?orders?|order\s+now|transfer(?:s|ring)?|""" +
                """wires?|passwords?|passcodes?|passphrases?|credentials?|(?:api|secret|private)\s+keys?|""" +
                """unsubscrib(?:e|es|ing)|sign(?:s|ing)?[\s-]*in|log(?:s|ging)?[\s-]*in|logins?|resend(?:s|ing)?|""" +
                """cancel(?:s|ing|ling)?\s+(?:my\s+|the\s+|your\s+)?(?:subscriptions?|membership|plan|account|order))\b""",
            RegexOption.IGNORE_CASE
        )

        private val RISKY_I18N_PLAIN_RX = Regex(
            "发送|删除|购买|付款|支付|发布|转账|提交|登录|登入|密码|退订|取消订阅|下单|移除|" +
                "送信|送って|削除|購入|支払|投稿|送金|提出|ログイン|パスワード|" +
                "보내|전송|삭제|구매|결제|게시|송금|제출|로그인|비밀번호"
        )

        private val MILD_RX = Regex(
            """\b(save|download|install|accept|allow|share|invite|reply|forward|close|quit)\b""",
            RegexOption.IGNORE_CASE
        )

        private val LOOKALIKES: Map<Char, Char> = mapOf(
            'а' to 'a', 'в' to 'b', 'е' to 'e', 'ё' to 'e', 'з' to '3', 'і' to 'i',
            'ї' to 'i', 'ј' to 'j', 'к' to 'k', 'м' to 'm', 'н' to 'h', 'о' to 'o',
            'р' to 'p', 'с' to 'c', 'т' to 't', 'у' to 'y', 'х' to 'x', 'ѕ' to 's',
            'ԁ' to 'd', 'ԛ' to 'q', 'ԝ' to 'w', 'һ' to 'h', 'ӏ' to 'l',
            'α' to 'a', 'β' to 'b', 'ε' to 'e', 'η' to 'n', 'ι' to 'i', 'κ' to 'k',
            'ν' to 'v', 'ο' to 'o', 'ρ' to 'p', 'τ' to 't', 'υ' to 'u', 'χ' to 'x',
            'ϲ' to 'c', 'ϳ' to 'j'
        )

        fun normalize(text: String): String {
            val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC)
            return INVISIBLE_RX.replace(nfkc, "").lowercase()
        }

        private fun stripMarks(text: String): String {
            val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
            return Normalizer.normalize(COMBINING_MARK_RX.replace(nfd, ""), Normalizer.Form.NFC)
        }

        private fun translateLookalikes(text: String): String = buildString(text.length) {
            for (ch in text) {
                append(LOOKALIKES[ch] ?: ch)
            }
        }

        private fun matchesRisky(text: String): Boolean =
            RISKY_RX.containsMatchIn(text) || RISKY_I18N_PLAIN_RX.containsMatchIn(text)

        fun isRisky(text: String): Boolean {
            val n = normalize(text).replace('_', ' ')
            val stripped = stripMarks(MARKED_SAFE_RX.replace(n, " "))
            return matchesRisky(n) ||
                matchesRisky(translateLookalikes(n)) ||
                matchesRisky(stripped) ||
                matchesRisky(translateLookalikes(stripped))
        }
    }
}
