package ai.freefall.android.providers

import ai.freefall.android.capture.ScreenFrame
import kotlinx.coroutines.flow.Flow

/**
 * Streaming VLM planner interface (`src/freefall/providers/base.py`).
 * Concrete OkHttp SSE adapters (OpenAI, Anthropic, Gemini, OpenRouter) implement this.
 */
interface LlmProvider {
    val name: String
    fun stream(systemPrompt: String, userContext: String, frames: List<ScreenFrame>): Flow<String>
}
