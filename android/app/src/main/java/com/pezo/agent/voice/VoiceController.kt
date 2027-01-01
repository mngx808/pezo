package com.pezo.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.ui.LocaleHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale

data class PezoVoiceOption(
    val id: String,
    val labelAr: String,
    val labelEn: String,
    val locale: String,
)

object PezoVoiceCatalog {
    val VOICES: List<PezoVoiceOption> = listOf(
        PezoVoiceOption("ar-EG-SalmaNeural", "سلمى (مصري)", "Salma (Egyptian)", "ar-EG"),
        PezoVoiceOption("ar-EG-ShakerNeural", "شاكر (مصري)", "Shaker (Egyptian)", "ar-EG"),
        PezoVoiceOption("ar-SA-ZariyahNeural", "زارية (خليجي)", "Zariyah (Saudi)", "ar-SA"),
        PezoVoiceOption("ar-SA-HamedNeural", "حامد (خليجي)", "Hamed (Saudi)", "ar-SA"),
        PezoVoiceOption("en-US-AriaNeural", "Aria (إنجليزي)", "Aria (English US)", "en-US"),
        PezoVoiceOption("en-US-GuyNeural", "Guy (إنجليزي)", "Guy (English US)", "en-US"),
    )

    fun labelFor(id: String, arabic: Boolean = true): String {
        val found = VOICES.firstOrNull { it.id.equals(id, ignoreCase = true) }
        return if (found != null) {
            if (arabic) found.labelAr else found.labelEn
        } else {
            id
        }
    }
}

enum class TtsPhase {
    IDLE,
    LOADING,
    PLAYING,
    PAUSED,
}

data class PlaybackState(
    val phase: TtsPhase = TtsPhase.IDLE,
    val messageId: String? = null,
    val title: String = "",
    val voiceId: String = "ar-EG-SalmaNeural",
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val speed: Float = 1.0f,
)

/**
 * Upgraded native Android audio engine for Pezo v0.8 (Phase 1):
 * - Loud, clear media playback explicitly routed via `USAGE_MEDIA` (`STREAM_MUSIC`) + `LoudnessEnhancer` (+600 mB).
 * - 6 selectable Edge Neural voices (`PezoVoiceCatalog.VOICES`).
 * - Aggressive Markdown/code/URL/raw-path sanitization before TTS.
 * - App-scoped `StateFlow<PlaybackState>` driving immediate loading spinner, SeekBar scrubbing,
 *   elapsed/total duration, speed control (0.85x..1.5x), pause/resume, and background media notification.
 * - Resilient offline Android `TextToSpeech` fallback on network errors.
 */
class VoiceController(private val context: Context) {

    companion object {
        private const val DEFAULT_TTS_CHUNK_CHARS = 3500
        private const val PROGRESS_TICK_MS = 250L
        private const val LOUDNESS_GAIN_MB = 600

        private val TOOL_TAG_REGEX = Regex("<pezo_tool>[\\s\\S]*?</pezo_tool>", RegexOption.IGNORE_CASE)
        private val FENCED_CODE_REGEX = Regex("```[\\s\\S]*?```")
        private val MD_IMAGE_REGEX = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
        private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val URL_REGEX = Regex("https?://\\S+")
        private val INLINE_CODE_REGEX = Regex("`([^`]+)`")
        private val UNIX_PATH_REGEX = Regex("(?<!\\w)/(?:home|data|Users|opt|var|etc|tmp|usr|sdcard|storage)/\\S+")
        private val WIN_PATH_REGEX = Regex("[A-Za-z]:\\\\\\S+")
        private val REPO_PATH_REGEX = Regex("\\b(?:crates|android|docs|registry|src|app)/[A-Za-z0-9_./-]+")
        private val FILE_EXT_REGEX = Regex("\\b[A-Za-z0-9_-]+\\.(?:rs|kt|kts|xml|toml|json|md|py|js|ts|sh|so|apk|db|ya?ml)\\b")
        private val RULE_LINE_REGEX = Regex("(?m)^\\s*[-*_]{3,}\\s*$")
        private val HEADER_REGEX = Regex("(?m)^#{1,6}\\s+")
        private val BULLET_REGEX = Regex("(?m)^\\s*[-*•]\\s+")
        private val EMPHASIS_REGEX = Regex("[*_~`#]+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        /** Strips tool tags, code fences, Markdown symbols, URLs, and raw internal paths for clean speech. */
        fun cleanForSpeech(text: String): String {
            var s = text
            s = TOOL_TAG_REGEX.replace(s, " ")
            s = FENCED_CODE_REGEX.replace(s, " ")
            s = MD_IMAGE_REGEX.replace(s, " ")
            s = MD_LINK_REGEX.replace(s) { m ->
                val label = m.groupValues[1]
                if (looksLikePath(label) || label.startsWith("http")) " " else label
            }
            s = URL_REGEX.replace(s, " ")
            s = INLINE_CODE_REGEX.replace(s) { m ->
                val inner = m.groupValues[1]
                if (looksLikePath(inner)) " " else inner
            }
            s = UNIX_PATH_REGEX.replace(s, " ")
            s = WIN_PATH_REGEX.replace(s, " ")
            s = REPO_PATH_REGEX.replace(s, " ")
            s = FILE_EXT_REGEX.replace(s, " ")
            s = RULE_LINE_REGEX.replace(s, " ")
            s = HEADER_REGEX.replace(s, "")
            s = BULLET_REGEX.replace(s, "")
            s = EMPHASIS_REGEX.replace(s, "")
            s = s.replace("|", " ").replace("---", " ")
            return WHITESPACE_REGEX.replace(s, " ").trim()
        }

        private fun looksLikePath(token: String): Boolean {
            val t = token.trim()
            return t.startsWith("/home/") ||
                t.startsWith("/data/") ||
                t.startsWith("crates/") ||
                t.startsWith("android/") ||
                t.contains(":\\") ||
                FILE_EXT_REGEX.matches(t)
        }

        /** Splits long replies into sentence/newline-aware chunks safe for Android TextToSpeech limits. */
        fun splitForOfflineTts(text: String, maxChars: Int = DEFAULT_TTS_CHUNK_CHARS): List<String> {
            val clean = text.trim()
            if (clean.isEmpty()) return emptyList()
            val limit = maxChars.coerceAtLeast(20)
            if (clean.length <= limit) return listOf(clean)

            val chunks = ArrayList<String>()
            var remaining = clean
            while (remaining.length > limit) {
                val window = remaining.substring(0, limit)
                val splitIdx = listOf(
                    window.lastIndexOf('\n'),
                    window.lastIndexOf('.'),
                    window.lastIndexOf('؟'),
                    window.lastIndexOf('!'),
                    window.lastIndexOf('،'),
                    window.lastIndexOf(' '),
                ).firstOrNull { it >= limit / 3 } ?: limit

                val end = if (splitIdx < limit && (remaining[splitIdx] == '.' || remaining[splitIdx] == '؟' || remaining[splitIdx] == '!' || remaining[splitIdx] == '،')) {
                    splitIdx + 1
                } else {
                    splitIdx
                }
                val part = remaining.substring(0, end).trim()
                if (part.isNotEmpty()) chunks.add(part)
                remaining = remaining.substring(end).trimStart()
            }
            if (remaining.isNotEmpty()) chunks.add(remaining)
            return chunks
        }

        fun formatDuration(ms: Int): String {
            val totalSecs = (ms.coerceAtLeast(0)) / 1000
            val mins = totalSecs / 60
            val secs = totalSecs % 60
            return String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    val playbackAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? =
        runCatching { context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
            .getOrNull()
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> mainHandler.post { stopPlayback() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> mainHandler.post { pausePlayback() }
        }
    }

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var player: MediaPlayer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var currentAudioTempFile: File? = null
    private var localTts: TextToSpeech? = null
    private var localTtsReady: Boolean = false
    private var pendingLocalSpeech: Triple<String?, String, String>? = null
    private var finalUtteranceId: String? = null
    private var currentSpeed: Float = 1.0f
    private var isOfflineSpeaking: Boolean = false

    private val progressRunnable = object : Runnable {
        override fun run() {
            val mp = player ?: return
            val pos = runCatching { mp.currentPosition }.getOrDefault(0)
            val dur = runCatching { mp.duration }.getOrDefault(_playbackState.value.durationMs)
            val isPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
            if (isPlaying) {
                _playbackState.value = _playbackState.value.copy(
                    phase = TtsPhase.PLAYING,
                    positionMs = pos.coerceAtLeast(0),
                    durationMs = dur.coerceAtLeast(0),
                )
                mainHandler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    var isPaused: Boolean = false
        private set

    var playingMessageId: String? = null
        private set

    var onPlaybackChanged: ((String?, Boolean) -> Unit)? = null

    val isRecording: Boolean
        get() = recorder != null

    fun startRecording(): File {
        cancelRecording()
        val outFile = File(context.cacheDir, "pezo_stt_${System.currentTimeMillis()}.m4a")
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        mr.setAudioSource(MediaRecorder.AudioSource.MIC)
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        mr.setAudioSamplingRate(16_000)
        mr.setAudioEncodingBitRate(64_000)
        mr.setOutputFile(outFile.absolutePath)
        mr.prepare()
        mr.start()

        recorder = mr
        recordFile = outFile
        isPaused = false
        return outFile
    }

    fun pauseRecording() {
        val mr = recorder ?: return
        if (isPaused) return
        runCatching {
            mr.pause()
            isPaused = true
        }
    }

    fun resumeRecording() {
        val mr = recorder ?: return
        if (!isPaused) return
        runCatching {
            mr.resume()
            isPaused = false
        }
    }

    fun currentAmplitude(): Float {
        val mr = recorder ?: return 0.06f
        if (isPaused) return 0.06f
        val raw = runCatching { mr.maxAmplitude }.getOrDefault(0)
        return (raw / 22_000f).coerceIn(0.06f, 1f)
    }

    fun stopRecordingAndReadBytes(): ByteArray? {
        val file = recordFile
        stopRecordingInternal()
        if (file == null || !file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull()
        runCatching { file.delete() }
        return bytes
    }

    fun cancelRecording() {
        val file = recordFile
        stopRecordingInternal()
        runCatching { file?.delete() }
    }

    /** Immediately displays the loading spinner in both the chat bubble and bottom player bar. */
    fun markLoading(messageId: String?, title: String = "", voiceId: String = "ar-EG-SalmaNeural") {
        stopPlayback(clearUi = false)
        playingMessageId = messageId
        _playbackState.value = PlaybackState(
            phase = TtsPhase.LOADING,
            messageId = messageId,
            title = title.take(60),
            voiceId = voiceId,
            positionMs = 0,
            durationMs = 0,
            speed = currentSpeed,
        )
        notifyPlaybackCallback(messageId, false)
        pushServiceMediaState()
    }

    fun playAudioBytes(
        bytes: ByteArray,
        contentType: String,
        onDone: (() -> Unit)? = null,
    ) {
        playAudioBytes(
            messageId = null,
            bytes = bytes,
            contentType = contentType,
            fallbackText = null,
            voiceId = "ar-EG-SalmaNeural",
            title = "",
            onDone = onDone,
        )
    }

    fun playAudioBytes(
        messageId: String?,
        bytes: ByteArray,
        contentType: String,
        fallbackText: String? = null,
        voiceId: String = "ar-EG-SalmaNeural",
        title: String = "",
        onDone: (() -> Unit)? = null,
    ) {
        stopPlayback(clearUi = false)
        if (bytes.isEmpty()) {
            if (!fallbackText.isNullOrBlank()) {
                speakOfflineFallback(messageId, fallbackText, voiceId, title)
            } else {
                resetStateIdle(messageId)
                onDone?.invoke()
            }
            return
        }

        val ext = if (contentType.contains("wav", ignoreCase = true)) "wav" else "mp3"
        val tmp = File(context.cacheDir, "pezo_tts_${System.currentTimeMillis()}.$ext")
        try {
            tmp.writeBytes(bytes)
            currentAudioTempFile = tmp
            requestAudioFocus()
            isOfflineSpeaking = false
            playingMessageId = messageId

            val mp = MediaPlayer().apply {
                setAudioAttributes(playbackAudioAttributes)
                setVolume(1.0f, 1.0f)
                setDataSource(tmp.absolutePath)
                setOnCompletionListener {
                    mainHandler.removeCallbacks(progressRunnable)
                    runCatching { tmp.delete() }
                    if (currentAudioTempFile == tmp) currentAudioTempFile = null
                    releasePlayerOnly()
                    abandonAudioFocus()
                    resetStateIdle(messageId)
                    onDone?.invoke()
                }
                setOnErrorListener { _, _, _ ->
                    mainHandler.removeCallbacks(progressRunnable)
                    runCatching { tmp.delete() }
                    if (currentAudioTempFile == tmp) currentAudioTempFile = null
                    releasePlayerOnly()
                    abandonAudioFocus()
                    if (!fallbackText.isNullOrBlank()) {
                        speakOfflineFallback(messageId, fallbackText, voiceId, title)
                    } else {
                        resetStateIdle(messageId)
                        onDone?.invoke()
                    }
                    true
                }
                prepare()
                runCatching {
                    loudnessEnhancer = LoudnessEnhancer(audioSessionId).apply {
                        setTargetGain(LOUDNESS_GAIN_MB)
                        enabled = true
                    }
                }
                applySpeedSafely(this, currentSpeed)
                start()
            }
            player = mp
            val dur = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
            _playbackState.value = PlaybackState(
                phase = TtsPhase.PLAYING,
                messageId = messageId,
                title = title.take(60),
                voiceId = voiceId,
                positionMs = 0,
                durationMs = dur,
                speed = currentSpeed,
            )
            notifyPlaybackCallback(messageId, true)
            pushServiceMediaState()
            mainHandler.removeCallbacks(progressRunnable)
            mainHandler.postDelayed(progressRunnable, PROGRESS_TICK_MS)
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            if (currentAudioTempFile == tmp) currentAudioTempFile = null
            releasePlayerOnly()
            abandonAudioFocus()
            if (!fallbackText.isNullOrBlank()) {
                speakOfflineFallback(messageId, fallbackText, voiceId, title)
            } else {
                resetStateIdle(messageId)
                onDone?.invoke()
            }
        }
    }

    fun pausePlayback() {
        val mp = player ?: return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                mainHandler.removeCallbacks(progressRunnable)
                val pos = runCatching { mp.currentPosition }.getOrDefault(_playbackState.value.positionMs)
                _playbackState.value = _playbackState.value.copy(
                    phase = TtsPhase.PAUSED,
                    positionMs = pos.coerceAtLeast(0),
                )
                pushServiceMediaState()
            }
        }
    }

    fun resumePlayback() {
        val mp = player ?: return
        runCatching {
            if (!mp.isPlaying) {
                requestAudioFocus()
                applySpeedSafely(mp, currentSpeed)
                mp.start()
                _playbackState.value = _playbackState.value.copy(phase = TtsPhase.PLAYING)
                pushServiceMediaState()
                mainHandler.removeCallbacks(progressRunnable)
                mainHandler.postDelayed(progressRunnable, PROGRESS_TICK_MS)
            }
        }
    }

    fun togglePauseResume() {
        when (_playbackState.value.phase) {
            TtsPhase.PLAYING -> if (isOfflineSpeaking) stopPlayback() else pausePlayback()
            TtsPhase.PAUSED -> resumePlayback()
            else -> Unit
        }
    }

    fun seekTo(positionMs: Int) {
        val mp = player ?: return
        val dur = runCatching { mp.duration }.getOrDefault(_playbackState.value.durationMs).coerceAtLeast(0)
        val target = positionMs.coerceIn(0, dur)
        runCatching { mp.seekTo(target) }
        _playbackState.value = _playbackState.value.copy(positionMs = target)
    }

    fun setPlaybackSpeed(speed: Float) {
        currentSpeed = speed.coerceIn(0.6f, 2.0f)
        player?.let { applySpeedSafely(it, currentSpeed) }
        localTts?.runCatching { setSpeechRate(currentSpeed) }
        _playbackState.value = _playbackState.value.copy(speed = currentSpeed)
    }

    private fun applySpeedSafely(mp: MediaPlayer, speed: Float) {
        runCatching {
            val params: PlaybackParams = mp.playbackParams
            params.speed = speed
            mp.playbackParams = params
        }
    }

    fun speakOfflineFallback(text: String) {
        speakOfflineFallback(messageId = null, text = text)
    }

    fun speakOfflineFallback(
        messageId: String?,
        text: String,
        voiceId: String = "ar-EG-SalmaNeural",
        title: String = "",
    ) {
        mainHandler.post {
            stopPlayback(clearUi = false)
            val cleaned = cleanForSpeech(text)
            if (cleaned.isEmpty()) {
                resetStateIdle(messageId)
                return@post
            }

            isOfflineSpeaking = true
            playingMessageId = messageId
            _playbackState.value = PlaybackState(
                phase = TtsPhase.PLAYING,
                messageId = messageId,
                title = title.ifBlank { cleaned.take(40) },
                voiceId = voiceId,
                positionMs = 0,
                durationMs = 0,
                speed = currentSpeed,
            )
            notifyPlaybackCallback(messageId, true)
            pushServiceMediaState()

            if (localTts == null) {
                pendingLocalSpeech = Triple(messageId, cleaned, voiceId)
                localTts = TextToSpeech(context.applicationContext) { status ->
                    mainHandler.post {
                        if (status == TextToSpeech.SUCCESS) {
                            localTtsReady = true
                            attachTtsListener(localTts)
                            val queued = pendingLocalSpeech
                            pendingLocalSpeech = null
                            if (queued != null && queued.second.isNotBlank()) {
                                speakViaLocalTts(queued.first, queued.second)
                            }
                        } else {
                            pendingLocalSpeech = null
                            localTtsReady = false
                            localTts = null
                            resetStateIdle(messageId)
                            Toast.makeText(
                                context,
                                "تعذر تشغيل النطق المحلي (Android TTS). تأكد من تفعيل Google Speech Services.",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            } else if (localTtsReady) {
                speakViaLocalTts(messageId, cleaned)
            } else {
                pendingLocalSpeech = Triple(messageId, cleaned, voiceId)
            }
        }
    }

    private fun attachTtsListener(tts: TextToSpeech?) {
        tts?.setAudioAttributes(playbackAudioAttributes)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null && utteranceId == finalUtteranceId) {
                    mainHandler.post {
                        val activeId = playingMessageId
                        finalUtteranceId = null
                        abandonAudioFocus()
                        resetStateIdle(activeId)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    val activeId = playingMessageId
                    finalUtteranceId = null
                    abandonAudioFocus()
                    resetStateIdle(activeId)
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    val activeId = playingMessageId
                    finalUtteranceId = null
                    abandonAudioFocus()
                    resetStateIdle(activeId)
                }
            }
        })
    }

    private fun speakViaLocalTts(messageId: String?, text: String) {
        val tts = localTts ?: run {
            resetStateIdle(messageId)
            return
        }
        val hasArabic = text.any { it in '\u0600'..'\u06FF' }
        val locale = if (hasArabic) Locale("ar", "EG") else Locale.US
        val res = tts.setLanguage(locale)
        if (hasArabic && (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED)) {
            tts.setLanguage(Locale("ar"))
        }
        runCatching { tts.setSpeechRate(currentSpeed) }

        val chunks = splitForOfflineTts(text)
        if (chunks.isEmpty()) {
            resetStateIdle(messageId)
            return
        }

        requestAudioFocus()
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val stamp = System.currentTimeMillis()
        finalUtteranceId = "pezo_local_${stamp}_${chunks.lastIndex}"
        chunks.forEachIndexed { idx, chunk ->
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            tts.speak(chunk, mode, params, "pezo_local_${stamp}_$idx")
        }
    }

    fun stopPlayback() {
        stopPlayback(clearUi = true)
    }

    private fun stopPlayback(clearUi: Boolean) {
        val prevId = playingMessageId
        mainHandler.removeCallbacks(progressRunnable)
        finalUtteranceId = null
        isOfflineSpeaking = false
        releasePlayerOnly()
        currentAudioTempFile?.let { runCatching { it.delete() } }
        currentAudioTempFile = null
        localTts?.runCatching { stop() }
        pendingLocalSpeech = null
        abandonAudioFocus()
        if (clearUi) {
            resetStateIdle(prevId)
        }
    }

    private fun resetStateIdle(prevId: String?) {
        playingMessageId = null
        isOfflineSpeaking = false
        _playbackState.value = PlaybackState(phase = TtsPhase.IDLE, speed = currentSpeed)
        notifyPlaybackCallback(prevId, false)
        pushServiceMediaState()
    }

    private fun pushServiceMediaState() {
        runCatching {
            val st = _playbackState.value
            PezoForegroundService.updateMediaPlayback(
                context = context,
                active = st.phase != TtsPhase.IDLE,
                playing = st.phase == TtsPhase.PLAYING,
                loading = st.phase == TtsPhase.LOADING,
                title = st.title,
                voiceLabel = PezoVoiceCatalog.labelFor(st.voiceId, LocaleHelper.isArabic(context)),
            )
        }
    }

    fun release() {
        cancelRecording()
        stopPlayback()
        localTts?.runCatching { shutdown() }
        localTts = null
        localTtsReady = false
    }

    private fun releasePlayerOnly() {
        loudnessEnhancer?.runCatching { release() }
        loudnessEnhancer = null
        player?.runCatching {
            if (isPlaying) stop()
            release()
        }
        player = null
    }

    private fun requestAudioFocus() {
        runCatching {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = audioFocusRequest ?: AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                )
                    .setAudioAttributes(playbackAudioAttributes)
                    .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                    .build()
                    .also { audioFocusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                )
            }
        }
    }

    private fun abandonAudioFocus() {
        runCatching {
            val am = audioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(audioFocusListener)
            }
        }
    }

    private fun notifyPlaybackCallback(messageId: String?, playing: Boolean) {
        mainHandler.post {
            onPlaybackChanged?.invoke(messageId, playing)
        }
    }

    private fun stopRecordingInternal() {
        recorder?.runCatching {
            stop()
            release()
        }
        recorder = null
        recordFile = null
        isPaused = false
    }
}
