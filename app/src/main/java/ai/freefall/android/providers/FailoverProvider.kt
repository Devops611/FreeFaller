package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Multi-provider automatic failover wrapper.
 * Tries [candidates] in order starting from the currently healthy index; if a provider
 * fails before emitting tokens (e.g. HTTP 429 rate limit, 402 quota exhausted, 5xx,
 * or network error), seamlessly switches to the next saved provider/model profile.
 */
class FailoverProvider(
    private val candidates: List<LlmProvider>,
    private val onFallback: ((from: String, to: String, reason: String) -> Unit)? = null
) : LlmProvider {

    init {
        require(candidates.isNotEmpty()) { "FailoverProvider requires at least one candidate" }
    }

    @Volatile
    private var activeIndex: Int = 0

    override val name: String
        get() = candidates.getOrElse(activeIndex) { candidates.first() }.name

    override fun stream(
        systemPrompt: String,
        userContext: String,
        frames: List<ScreenFrame>
    ): Flow<String> = flow {
        val total = candidates.size
        var lastError: Throwable? = null
        val startIdx = activeIndex.coerceIn(0, total - 1)

        for (offset in 0 until total) {
            val idx = (startIdx + offset) % total
            val current = candidates[idx]
            var yielded = false
            try {
                current.stream(systemPrompt, userContext, frames).collect { chunk ->
                    if (chunk.isNotEmpty()) yielded = true
                    emit(chunk)
                }
                activeIndex = idx
                return@flow
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (yielded || offset == total - 1) {
                    throw t
                }
                lastError = t
                val nextIdx = (startIdx + offset + 1) % total
                val next = candidates[nextIdx]
                onFallback?.invoke(current.name, next.name, t.message ?: t::class.java.simpleName)
            }
        }
        throw lastError ?: ProviderException("All providers failed")
    }
}
