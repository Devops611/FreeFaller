package ai.freefall.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class AppLanguage(
    val label: String,
    val bcp47: String,
    val promptInstruction: String,
    val liveGreeting: String,
    val workingReply: String,
    val doneReply: String
) {
    AUTO(
        "Auto",
        "",
        "the exact same language the user used (Bangla, Hindi, or English)",
        "MobOperator live. What should I do?",
        "Got it, working on it.",
        "Done."
    ),
    ENGLISH(
        "English",
        "en-US",
        "English",
        "MobOperator live. What should I do?",
        "Got it, working on it.",
        "Done."
    ),
    BANGLA(
        "বাংলা",
        "bn-BD",
        "Bangla (বাংলা)",
        "মব-অপারেটর লাইভ। বলুন, আমি কী করব?",
        "ঠিক আছে, কাজ করছি।",
        "কাজ হয়ে গেছে।"
    ),
    HINDI(
        "हिन्दी",
        "hi-IN",
        "Hindi (हिन्दी)",
        "मोबऑपरेटर लाइव है। बताइए, मैं क्या करूँ?",
        "ठीक है, काम कर रहा हूँ।",
        "काम हो गया।"
    )
}

/**
 * Voice Coworker STT (`SpeechRecognizer`) + TTS (`TextToSpeech`) controller.
 * Supports non-blocking `speak()` for live updates and `speakAndAwait()` for
 * turn-taking in Live Call mode so the mic does not capture MobOperator's own voice.
 */
class VoiceController(private val context: Context) {
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady: Boolean = false
    @Volatile
    var currentLanguage: AppLanguage = AppLanguage.AUTO
        private set
    private var recognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingUtterances = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    @Volatile
    var isSpeaking: Boolean = false
        private set

    fun setLanguage(lang: AppLanguage) {
        currentLanguage = lang
        if (!ttsReady) return
        val locale = if (lang.bcp47.isBlank()) Locale.getDefault() else Locale.forLanguageTag(lang.bcp47)
        var res = tts?.setLanguage(locale)
        if ((res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) && lang == AppLanguage.BANGLA) {
            res = tts?.setLanguage(Locale.forLanguageTag("bn-IN"))
        }
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts?.language = Locale.US
        }
    }

    fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                setLanguage(currentLanguage)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                    }

                    override fun onDone(utteranceId: String?) {
                        isSpeaking = pendingUtterances.size > 1
                        utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                        if (pendingUtterances.isEmpty()) isSpeaking = false
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                        if (pendingUtterances.isEmpty()) isSpeaking = false
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        utteranceId?.let { pendingUtterances.remove(it)?.complete(Unit) }
                        if (pendingUtterances.isEmpty()) isSpeaking = false
                    }
                })
                ttsReady = true
            }
        }
    }

    fun speak(text: String, flush: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty() || !ttsReady) return
        val id = "ff-${UUID.randomUUID()}"
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        isSpeaking = true
        tts?.speak(clean, queueMode, null, id)
    }

    suspend fun speakAndAwait(text: String, flush: Boolean = false, timeoutMs: Long = 15_000L) {
        val clean = text.trim()
        if (clean.isEmpty() || !ttsReady) return
        val id = "ff-${UUID.randomUUID()}"
        val deferred = CompletableDeferred<Unit>()
        pendingUtterances[id] = deferred
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        withContext(Dispatchers.Main.immediate) {
            isSpeaking = true
            val res = tts?.speak(clean, queueMode, null, id)
            if (res != TextToSpeech.SUCCESS) {
                pendingUtterances.remove(id)
                isSpeaking = false
                deferred.complete(Unit)
            }
        }
        withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
        pendingUtterances.remove(id)
        if (pendingUtterances.isEmpty()) isSpeaking = false
    }

    fun stopSpeaking() {
        pendingUtterances.values.forEach { it.complete(Unit) }
        pendingUtterances.clear()
        isSpeaking = false
        tts?.stop()
    }

    fun startListening(
        onResult: (String) -> Unit,
        onError: (Int) -> Unit,
        onPartial: ((String) -> Unit)? = null
    ) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError(-1)
                return@post
            }
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) = onError(error)
                    override fun onResults(results: Bundle?) {
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                            .trim()
                        if (text.isNotEmpty()) {
                            onResult(text)
                        } else {
                            onError(SpeechRecognizer.ERROR_NO_MATCH)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                            .trim()
                        if (partial.isNotEmpty()) onPartial?.invoke(partial)
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (currentLanguage.bcp47.isNotBlank()) {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, currentLanguage.bcp47)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, currentLanguage.bcp47)
                    }
                }
                startListening(intent)
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    fun release() {
        stopSpeaking()
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.shutdown() }
            tts = null
            ttsReady = false
        }
    }
}
