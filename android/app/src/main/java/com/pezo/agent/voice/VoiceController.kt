package com.pezo.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import java.io.File
import java.util.Locale

/**
 * Upgraded native Android audio engine for Pezo v0.7:
 * - AAC/M4A voice clip recording (`16kHz / 64kbps`) with Pause/Resume, Cancel, and live amplitude.
 * - Network TTS playback (Edge Neural V2 / Gemini TTS) with AudioAttributes, AudioFocus handling,
 *   toggleable `playingMessageId` tracking, and automatic offline Android TTS fallback on error.
 * - Bilingual offline `TextToSpeech` with Markdown/code cleaning and sentence-aware chunking.
 */
class VoiceController(private val context: Context) {

    companion object {
        private const val DEFAULT_TTS_CHUNK_CHARS = 3500
        private val TOOL_TAG_REGEX = Regex("<pezo_tool>[\\s\\S]*?</pezo_tool>", RegexOption.IGNORE_CASE)
        private val FENCED_CODE_REGEX = Regex("```[\\s\\S]*?```")
        private val MD_IMAGE_REGEX = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
        private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        private val URL_REGEX = Regex("https?://\\S+")
        private val HEADER_REGEX = Regex("(?m)^#{1,6}\\s+")
        private val BULLET_REGEX = Regex("(?m)^\\s*[-*•]\\s+")
        private val EMPHASIS_REGEX = Regex("[*_~`]+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        /** Strips tool tags, code fences, Markdown formatting, and raw URLs for natural speech. */
        fun cleanForSpeech(text: String): String {
            var s = text
            s = TOOL_TAG_REGEX.replace(s, " ")
            s = FENCED_CODE_REGEX.replace(s, " كود برمجي ")
            s = MD_IMAGE_REGEX.replace(s, "$1")
            s = MD_LINK_REGEX.replace(s, "$1")
            s = URL_REGEX.replace(s, " ")
            s = HEADER_REGEX.replace(s, "")
            s = BULLET_REGEX.replace(s, "")
            s = EMPHASIS_REGEX.replace(s, "")
            s = s.replace("|", " ")
            return WHITESPACE_REGEX.replace(s, " ").trim()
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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? =
        runCatching { context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
            .getOrNull()
    private val speechAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                mainHandler.post { stopPlayback() }
            }
        }
    }

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var player: MediaPlayer? = null
    private var currentAudioTempFile: File? = null
    private var localTts: TextToSpeech? = null
    private var localTtsReady: Boolean = false
    private var pendingLocalSpeech: Pair<String?, String>? = null
    private var finalUtteranceId: String? = null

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
            onDone = onDone,
        )
    }

    fun playAudioBytes(
        messageId: String?,
        bytes: ByteArray,
        contentType: String,
        fallbackText: String? = null,
        onDone: (() -> Unit)? = null,
    ) {
        stopPlayback()
        if (bytes.isEmpty()) {
            if (!fallbackText.isNullOrBlank()) {
                speakOfflineFallback(messageId, fallbackText)
            } else {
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
            notifyPlayback(messageId, true)

            val mp = MediaPlayer().apply {
                setAudioAttributes(speechAudioAttributes)
                setDataSource(tmp.absolutePath)
                setOnCompletionListener {
                    runCatching { tmp.delete() }
                    if (currentAudioTempFile == tmp) currentAudioTempFile = null
                    releasePlayerOnly()
                    abandonAudioFocus()
                    notifyPlayback(messageId, false)
                    onDone?.invoke()
                }
                setOnErrorListener { _, _, _ ->
                    runCatching { tmp.delete() }
                    if (currentAudioTempFile == tmp) currentAudioTempFile = null
                    releasePlayerOnly()
                    abandonAudioFocus()
                    if (!fallbackText.isNullOrBlank()) {
                        speakOfflineFallback(messageId, fallbackText)
                    } else {
                        notifyPlayback(messageId, false)
                        onDone?.invoke()
                    }
                    true
                }
                prepare()
                start()
            }
            player = mp
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            if (currentAudioTempFile == tmp) currentAudioTempFile = null
            releasePlayerOnly()
            abandonAudioFocus()
            if (!fallbackText.isNullOrBlank()) {
                speakOfflineFallback(messageId, fallbackText)
            } else {
                notifyPlayback(messageId, false)
                onDone?.invoke()
            }
        }
    }

    fun speakOfflineFallback(text: String) {
        speakOfflineFallback(messageId = null, text = text)
    }

    /**
     * Built-in Android offline TextToSpeech fallback (auto-picks Arabic `ar-EG` → `ar` if Arabic
     * script is present, otherwise English). Cleans Markdown/code and splits long replies into chunks.
     */
    fun speakOfflineFallback(messageId: String?, text: String) {
        mainHandler.post {
            stopPlayback()
            val cleaned = cleanForSpeech(text)
            if (cleaned.isEmpty()) return@post

            notifyPlayback(messageId, true)
            if (localTts == null) {
                pendingLocalSpeech = messageId to cleaned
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
                            notifyPlayback(messageId, false)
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
                pendingLocalSpeech = messageId to cleaned
            }
        }
    }

    private fun attachTtsListener(tts: TextToSpeech?) {
        tts?.setAudioAttributes(speechAudioAttributes)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null && utteranceId == finalUtteranceId) {
                    mainHandler.post {
                        val activeId = playingMessageId
                        finalUtteranceId = null
                        abandonAudioFocus()
                        notifyPlayback(activeId, false)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    val activeId = playingMessageId
                    finalUtteranceId = null
                    abandonAudioFocus()
                    notifyPlayback(activeId, false)
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    val activeId = playingMessageId
                    finalUtteranceId = null
                    abandonAudioFocus()
                    notifyPlayback(activeId, false)
                }
            }
        })
    }

    private fun speakViaLocalTts(messageId: String?, text: String) {
        val tts = localTts ?: run {
            notifyPlayback(messageId, false)
            return
        }
        val hasArabic = text.any { it in '\u0600'..'\u06FF' }
        val locale = if (hasArabic) Locale("ar", "EG") else Locale.US
        val res = tts.setLanguage(locale)
        if (hasArabic && (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED)) {
            tts.setLanguage(Locale("ar"))
        }

        val chunks = splitForOfflineTts(text)
        if (chunks.isEmpty()) {
            notifyPlayback(messageId, false)
            return
        }

        requestAudioFocus()
        val stamp = System.currentTimeMillis()
        finalUtteranceId = "pezo_local_${stamp}_${chunks.lastIndex}"
        chunks.forEachIndexed { idx, chunk ->
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            tts.speak(chunk, mode, null, "pezo_local_${stamp}_$idx")
        }
    }

    fun stopPlayback() {
        val prevId = playingMessageId
        finalUtteranceId = null
        releasePlayerOnly()
        currentAudioTempFile?.let { runCatching { it.delete() } }
        currentAudioTempFile = null
        localTts?.runCatching { stop() }
        pendingLocalSpeech = null
        abandonAudioFocus()
        if (prevId != null) {
            notifyPlayback(prevId, false)
        } else {
            playingMessageId = null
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
                    .setAudioAttributes(speechAudioAttributes)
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

    private fun notifyPlayback(messageId: String?, playing: Boolean) {
        if (playing) {
            playingMessageId = messageId
        } else if (playingMessageId == messageId) {
            playingMessageId = null
        }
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
