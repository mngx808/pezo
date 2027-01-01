package com.pezo.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import java.util.Locale

internal fun speechLanguageTag(tag: String): String {
    val trimmed = tag.trim().replace('_', '-')
    if (trimmed.isEmpty()) return ""
    return Locale.forLanguageTag(trimmed).stripExtensions().toLanguageTag()
        .takeUnless { it == "und" }
        .orEmpty()
}

/** Retry policy for transient SpeechRecognizer errors (capped at 3 consecutive failures). */
internal class SpeechRetries(private val wakePhrase: Boolean) {
    private var failures = 0

    fun reset() {
        failures = 0
    }

    fun nextDelay(busy: Boolean, elapsedMs: Long): Long? {
        if (wakePhrase && !busy && elapsedMs >= 2000) reset()
        if (failures >= 3) return null
        val delay = (if (busy) 600L else 250L) shl failures
        failures++
        return delay
    }
}

/** Tracks segmented-session utterances so final `onResults` never duplicates already committed text. */
internal class SpeechSegments(minimumMs: Int) {
    var minimumMs = minimumMs
        private set
    var delivered = false
        private set

    fun begin() {
        delivered = false
    }

    fun segment(text: String, partial: String): String {
        if (minimumMs == 0) return ""
        val utterance = text.ifBlank { partial }
        if (utterance.isNotBlank()) delivered = true
        return utterance
    }

    fun fullResult(text: String, partial: String): String {
        minimumMs = 0
        return if (delivered) partial else text.ifBlank { partial }
    }

    fun ended(elapsedMs: Long) {
        if (!delivered && elapsedMs < minimumMs) minimumMs = 0
    }

    fun fallBack(): Boolean {
        if (minimumMs == 0 || delivered) return false
        minimumMs = 0
        return true
    }
}

/**
 * Native Android live speech dictation engine ported from Pezo Mobile (`AndroidSpeechTranscriber`),
 * free of Compose/AntiGem dependencies and tuned for bilingual Arabic (`ar-EG` → `ar` → system default)
 * and English live streaming with pause/resume/cancel and RMS amplitude updates.
 */
class AndroidSpeechTranscriber(
    context: Context,
    private val mode: Mode = Mode.DICTATION,
    private val language: (() -> String)? = null,
) {
    enum class Mode(private val minimumMs: Int) {
        DICTATION(0),
        WAKE_PHRASE(300_000),
        FOLLOW_UP(30_000);

        internal fun segmentLengthMs(sdk: Int): Int = if (sdk >= 33) minimumMs else 0
    }

    companion object {
        fun isAvailable(context: Context): Boolean =
            runCatching { SpeechRecognizer.isRecognitionAvailable(context.applicationContext) }
                .getOrDefault(false)

        /** Gracefully downgrades regional tags (`ar-EG` → `ar` → `""`) when an OEM lacks a locale pack. */
        internal fun nextFallbackLanguage(currentTag: String): String? {
            val normalized = speechLanguageTag(currentTag)
            if (normalized.isEmpty()) return null
            val dash = normalized.indexOf('-')
            return if (dash > 0) normalized.substring(0, dash) else ""
        }
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _amp = MutableStateFlow(0.08f)
    val latestAmplitude: StateFlow<Float> = _amp.asStateFlow()

    private var session: Session? = null

    private fun onMain(action: () -> Unit) {
        main.post { action() }
    }

    fun startTranscriptionSession(
        scope: CoroutineScope,
        onPartialText: (String) -> Unit,
        onFinalText: (String) -> Unit,
        onError: (String) -> Unit,
    ) = onMain {
        endSession()
        val next = Session(scope, onPartialText, onFinalText, onError)
        session = next
        main.post(next.listen)
    }

    private inner class Session(
        val scope: CoroutineScope,
        val partial: (String) -> Unit,
        val onFinal: (String) -> Unit,
        val reportError: (String) -> Unit,
    ) {
        var paused = false
        var lastPartial = ""
        private val retries = SpeechRetries(mode == Mode.WAKE_PHRASE)
        private val segments = SpeechSegments(mode.segmentLengthMs(Build.VERSION.SDK_INT))
        private var tag = speechLanguageTag(
            language?.invoke() ?: Locale.getDefault().toLanguageTag(),
        )
        private var recognizer: SpeechRecognizer? = null
        private var listening = false
        private var startedAt = 0L
        val listen = Runnable { begin() }

        fun release() {
            main.removeCallbacks(listen)
            listening = false
            val old = recognizer
            recognizer = null
            runCatching { old?.cancel() }
            runCatching { old?.destroy() }
            _amp.value = 0.08f
        }

        private fun fail(message: String) {
            if (session !== this) return
            endSession()
            reportError(message)
        }

        private fun begin() {
            if (session !== this || paused || listening) return
            if (!scope.isActive) {
                endSession()
                return
            }
            try {
                if (recognizer == null) {
                    if (!SpeechRecognizer.isRecognitionAvailable(app)) {
                        fail("خدمة الإملاء الصوتي غير متوفرة على هذا الجهاز — جرّب وضع Voice Clip.")
                        return
                    }
                    val sr = SpeechRecognizer.createSpeechRecognizer(app)
                    recognizer = sr
                    sr.setRecognitionListener(listener(sr))
                }
                segments.begin()
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (tag.isNotBlank()) {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
                    }
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    if (Build.VERSION.SDK_INT >= 33 && segments.minimumMs > 0) {
                        putExtra(
                            RecognizerIntent.EXTRA_SEGMENTED_SESSION,
                            RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                        )
                        putExtra(
                            RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                            segments.minimumMs,
                        )
                    }
                }
                listening = true
                startedAt = SystemClock.elapsedRealtime()
                recognizer?.startListening(intent)
            } catch (_: SecurityException) {
                fail("يلزم السماح بصلاحية الميكروفون للإملاء الصوتي (Mic permission required).")
            } catch (_: IllegalArgumentException) {
                retryWithoutSegments()
            } catch (_: RuntimeException) {
                fail("تعذر تشغيل الإملاء الصوتي الآن — حاول مرة أخرى أو استخدم Voice Clip.")
            }
        }

        private fun schedule(delay: Long) {
            if (session !== this || paused) return
            main.removeCallbacks(listen)
            main.postDelayed(listen, delay)
        }

        private fun retryWithoutSegments() {
            if (lastPartial.isNotBlank() || !segments.fallBack()) {
                fail("خدمة التعرف على الصوت غير متاحة حالياً (Speech service unavailable).")
                return
            }
            release()
            schedule(250)
        }

        private fun finishRequest(result: String? = null) {
            listening = false
            if (segments.minimumMs > 0) release()
            val text = if (result != null) {
                segments.fullResult(result, lastPartial)
            } else {
                segments.ended(SystemClock.elapsedRealtime() - startedAt)
                lastPartial
            }
            lastPartial = ""
            if (text.isNotBlank() || segments.delivered) {
                retries.reset()
                if (text.isNotBlank()) onFinal(text)
                schedule(150)
            } else {
                retry(busy = false)
            }
        }

        private fun retry(busy: Boolean) {
            val delay = retries.nextDelay(busy, SystemClock.elapsedRealtime() - startedAt)
            if (delay == null) {
                fail(
                    if (busy) {
                        "خدمة الصوت مشغولة حالياً — انتظر لحظة وحاول تاني (Recognizer busy)."
                    } else {
                        "لم يتم التقاط كلام واضح — قرّب من الميكروفون وحاول تاني (No speech recognized)."
                    },
                )
                return
            }
            if (busy) release()
            schedule(delay)
        }

        private fun listener(source: SpeechRecognizer) = object : RecognitionListener {
            private fun current() = session === this@Session && recognizer === source && listening && !paused
            private fun text(results: Bundle?) =
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (current()) {
                    _amp.value = ((rmsdB + 2f) / 12f).coerceIn(0.08f, 1f)
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (!current()) return
                val t = text(partialResults)
                if (t.isNotBlank()) {
                    lastPartial = t
                    partial(t)
                }
            }

            override fun onSegmentResults(segmentResults: Bundle) {
                if (!current()) return
                val utterance = segments.segment(text(segmentResults), lastPartial)
                if (utterance.isBlank()) return
                lastPartial = ""
                retries.reset()
                onFinal(utterance)
            }

            override fun onEndOfSegmentedSession() {
                if (current() && segments.minimumMs > 0) finishRequest()
            }

            override fun onResults(results: Bundle?) {
                if (current()) finishRequest(text(results))
            }

            override fun onError(error: Int) {
                if (!current()) return
                listening = false
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> finishRequest()
                    SpeechRecognizer.ERROR_CLIENT -> retryWithoutSegments()
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> retry(busy = true)
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                    -> {
                        val fallback = nextFallbackLanguage(tag)
                        if (fallback != null) {
                            tag = fallback
                            release()
                            schedule(250)
                        } else {
                            fail("حزمة اللغة المختارة غير متوفرة للإملاء — غيّر اللغة لـ تلقائي أو نزّل العربية من Google.")
                        }
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        fail("يلزم السماح بصلاحية الميكروفون (Microphone permission required).")
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    SpeechRecognizer.ERROR_SERVER,
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                    -> fail("مشكلة اتصال بخدمة الإملاء — تأكد من الإنترنت أو نزّل حزمة الأوفلاين.")
                    SpeechRecognizer.ERROR_AUDIO ->
                        fail("خطأ في التقاط الصوت من الميكروفون (Audio recording error).")
                    SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                        fail("طلبات إملاء كثيرة — انتظر لحظات ثم أعد المحاولة.")
                    else ->
                        fail("تعذر الإملاء الصوتي (كود $error) — جرّب وضع Voice Clip.")
                }
            }
        }
    }

    private fun endSession() {
        val old = session
        session = null
        old?.release()
    }

    fun stopTranscriptionSession(onDone: ((String) -> Unit)? = null) = onMain {
        val rest = session?.lastPartial.orEmpty()
        endSession()
        onDone?.invoke(rest)
    }

    fun cancelTranscriptionSession() = onMain {
        endSession()
    }

    fun pauseTranscriptionSession() = onMain {
        val current = session ?: return@onMain
        current.paused = true
        current.release()
        val rest = current.lastPartial
        current.lastPartial = ""
        if (rest.isNotBlank()) current.onFinal(rest)
    }

    fun resumeTranscriptionSession() = onMain {
        val current = session ?: return@onMain
        if (!current.paused) return@onMain
        current.paused = false
        main.post(current.listen)
    }
}
