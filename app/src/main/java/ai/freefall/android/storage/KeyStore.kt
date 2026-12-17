package ai.freefall.android.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import ai.freefall.android.providers.AnthropicProvider
import ai.freefall.android.providers.GeminiProvider
import ai.freefall.android.providers.LlmProvider
import ai.freefall.android.providers.OpenAiCompatibleProvider
import ai.freefall.android.providers.OpenAiResponsesProvider
import ai.freefall.android.providers.OpenRouterProvider
import ai.freefall.android.voice.AppLanguage

enum class ProviderKind(
    val id: String,
    val displayName: String,
    val defaultModel: String,
    val defaultBaseUrl: String
) {
    OPENAI("openai", "OpenAI", OpenAiResponsesProvider.DEFAULT_MODEL, OpenAiResponsesProvider.DEFAULT_BASE_URL),
    ANTHROPIC("anthropic", "Anthropic", AnthropicProvider.DEFAULT_MODEL, AnthropicProvider.DEFAULT_BASE_URL),
    GEMINI("gemini", "Gemini", GeminiProvider.DEFAULT_MODEL, GeminiProvider.DEFAULT_BASE_URL),
    OPENROUTER("openrouter", "OpenRouter", OpenRouterProvider.DEFAULT_MODEL, OpenRouterProvider.DEFAULT_BASE_URL),
    CUSTOM("custom", "OpenCode / Kilo / Custom", OpenAiCompatibleProvider.DEFAULT_MODEL, OpenAiCompatibleProvider.DEFAULT_BASE_URL);

    companion object {
        fun fromId(id: String?): ProviderKind =
            entries.firstOrNull { it.id == id } ?: OPENAI
    }
}

/**
 * Contract for provider key/model persistence.
 * Implementations must never log or expose stored API keys in `toString()` or telemetry.
 */
interface KeyStorage {
    fun getApiKey(provider: ProviderKind): String?
    fun setApiKey(provider: ProviderKind, apiKey: String?)
    fun hasApiKey(provider: ProviderKind): Boolean = !getApiKey(provider).isNullOrBlank()

    fun getSelectedProvider(): ProviderKind
    fun setSelectedProvider(provider: ProviderKind)

    fun getModel(provider: ProviderKind): String
    fun setModel(provider: ProviderKind, model: String?)

    fun getBaseUrl(provider: ProviderKind): String? = null
    fun setBaseUrl(provider: ProviderKind, baseUrl: String?) {}

    fun getLanguage(): AppLanguage = AppLanguage.AUTO
    fun setLanguage(language: AppLanguage) {}

    fun createProvider(provider: ProviderKind = getSelectedProvider()): LlmProvider? {
        val key = getApiKey(provider)?.trim().orEmpty()
        val baseUrl = getBaseUrl(provider)?.trim()?.takeIf { it.isNotEmpty() } ?: provider.defaultBaseUrl
        if (key.isEmpty() && provider != ProviderKind.CUSTOM) return null
        if (provider == ProviderKind.CUSTOM && key.isEmpty() && getBaseUrl(provider).isNullOrBlank()) return null
        val model = getModel(provider)
        return when (provider) {
            ProviderKind.OPENAI -> OpenAiResponsesProvider(
                apiKey = key,
                model = model,
                baseUrl = baseUrl
            )
            ProviderKind.ANTHROPIC -> AnthropicProvider(
                apiKey = key,
                model = model,
                baseUrl = baseUrl
            )
            ProviderKind.GEMINI -> GeminiProvider(
                apiKey = key,
                model = model,
                baseUrl = baseUrl
            )
            ProviderKind.OPENROUTER -> OpenRouterProvider(
                apiKey = key,
                model = model,
                baseUrl = baseUrl
            )
            ProviderKind.CUSTOM -> OpenAiCompatibleProvider(
                apiKey = key,
                model = model,
                baseUrl = baseUrl,
                label = "custom"
            )
        }
    }
}

/**
 * Hardware-backed AES256-GCM EncryptedSharedPreferences store for API keys and provider settings.
 */
class KeyStore(context: Context) : KeyStorage {

    private val prefs: SharedPreferences by lazy {
        val appContext = context.applicationContext
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    override fun getApiKey(provider: ProviderKind): String? =
        prefs.getString(apiKeyPref(provider), null)?.takeIf { it.isNotBlank() }

    override fun setApiKey(provider: ProviderKind, apiKey: String?) {
        val trimmed = apiKey?.trim()
        prefs.edit().apply {
            if (trimmed.isNullOrEmpty()) remove(apiKeyPref(provider))
            else putString(apiKeyPref(provider), trimmed)
        }.apply()
    }

    override fun getSelectedProvider(): ProviderKind =
        ProviderKind.fromId(prefs.getString(KEY_SELECTED_PROVIDER, null))

    override fun setSelectedProvider(provider: ProviderKind) {
        prefs.edit().putString(KEY_SELECTED_PROVIDER, provider.id).apply()
    }

    override fun getModel(provider: ProviderKind): String =
        prefs.getString(modelPref(provider), null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: provider.defaultModel

    override fun setModel(provider: ProviderKind, model: String?) {
        val trimmed = model?.trim()
        prefs.edit().apply {
            if (trimmed.isNullOrEmpty()) remove(modelPref(provider))
            else putString(modelPref(provider), trimmed)
        }.apply()
    }

    override fun getBaseUrl(provider: ProviderKind): String? =
        prefs.getString(baseUrlPref(provider), null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun setBaseUrl(provider: ProviderKind, baseUrl: String?) {
        val trimmed = baseUrl?.trim()?.trimEnd('/')
        prefs.edit().apply {
            if (trimmed.isNullOrEmpty()) remove(baseUrlPref(provider))
            else putString(baseUrlPref(provider), trimmed)
        }.apply()
    }

    override fun getLanguage(): AppLanguage =
        AppLanguage.entries.firstOrNull { it.name == prefs.getString(KEY_LANGUAGE, null) } ?: AppLanguage.AUTO

    override fun setLanguage(language: AppLanguage) {
        prefs.edit().putString(KEY_LANGUAGE, language.name).apply()
    }

    override fun toString(): String {
        val configured = ProviderKind.entries.filter(::hasApiKey).joinToString(",") { it.id }
        return "KeyStore(selected=${getSelectedProvider().id}, configured=[$configured])"
    }

    companion object {
        private const val PREFS_NAME = "freefall_secure_keys"
        private const val KEY_SELECTED_PROVIDER = "selected_provider"
        private const val KEY_LANGUAGE = "selected_language"

        private fun apiKeyPref(provider: ProviderKind): String = "api_key_${provider.id}"
        private fun modelPref(provider: ProviderKind): String = "model_${provider.id}"
        private fun baseUrlPref(provider: ProviderKind): String = "base_url_${provider.id}"
    }
}

/**
 * Pure-Kotlin in-memory implementation of [KeyStorage] for unit tests.
 */
class InMemoryKeyStorage : KeyStorage {
    private val keys = mutableMapOf<ProviderKind, String>()
    private val models = mutableMapOf<ProviderKind, String>()
    private var selected: ProviderKind = ProviderKind.OPENAI

    override fun getApiKey(provider: ProviderKind): String? = keys[provider]

    override fun setApiKey(provider: ProviderKind, apiKey: String?) {
        val trimmed = apiKey?.trim()
        if (trimmed.isNullOrEmpty()) keys.remove(provider) else keys[provider] = trimmed
    }

    override fun getSelectedProvider(): ProviderKind = selected

    override fun setSelectedProvider(provider: ProviderKind) {
        selected = provider
    }

    override fun getModel(provider: ProviderKind): String =
        models[provider]?.takeIf { it.isNotBlank() } ?: provider.defaultModel

    override fun setModel(provider: ProviderKind, model: String?) {
        val trimmed = model?.trim()
        if (trimmed.isNullOrEmpty()) models.remove(provider) else models[provider] = trimmed
    }

    override fun toString(): String {
        val configured = ProviderKind.entries.filter(::hasApiKey).joinToString(",") { it.id }
        return "InMemoryKeyStorage(selected=${selected.id}, configured=[$configured])"
    }
}
