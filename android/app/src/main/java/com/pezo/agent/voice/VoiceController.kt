package com.pezo.agent.voice

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.speech.tts.TextToSpeech
import java.io.File
import java.util.Locale

/**
 * Lightweight native Android audio recorder (for `POST /voice/stt`), network audio player
 * (for Edge Neural / Gemini TTS), and instant offline Android `TextToSpeech` (Arabic + English)
 * fallback so Read Aloud never fails even offline or without API keys.
 */
class VoiceController(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var player: MediaPlayer? = null
    private var localTts: TextToSpeech? = null
    private var localTtsReady: Boolean = false
    private var pendingLocalSpeech: String? = null

    val isRecording: Boolean
        get() = recorder != null

    fun startRecording(): File {
        stopRecordingInternal()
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
        mr.setAudioEncodingBitRate(32_000)
        mr.setOutputFile(outFile.absolutePath)
        mr.prepare()
        mr.start()

        recorder = mr
        recordFile = outFile
        return outFile
    }

    fun stopRecordingAndReadBytes(): ByteArray? {
        val file = recordFile
        stopRecordingInternal()
        if (file == null || !file.isFile) return null
        val bytes = file.readBytes()
        file.delete()
        return bytes
    }

    fun playAudioBytes(bytes: ByteArray, contentType: String, onDone: (() -> Unit)? = null) {
        stopPlayback()
        val ext = if (contentType.contains("wav", ignoreCase = true)) "wav" else "mp3"
        val tmp = File(context.cacheDir, "pezo_tts_${System.currentTimeMillis()}.$ext")
        tmp.writeBytes(bytes)

        val mp = MediaPlayer().apply {
            setDataSource(tmp.absolutePath)
            setOnCompletionListener {
                tmp.delete()
                onDone?.invoke()
            }
            setOnErrorListener { _, _, _ ->
                tmp.delete()
                onDone?.invoke()
                true
            }
            prepare()
            start()
        }
        player = mp
    }

    /**
     * Built-in Android offline TextToSpeech fallback (automatically picks Arabic if the reply
     * contains Arabic script, otherwise English). Zero extra APK size!
     */
    fun speakOfflineFallback(text: String) {
        stopPlayback()
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (localTts == null) {
            pendingLocalSpeech = clean
            localTts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    localTtsReady = true
                    val queued = pendingLocalSpeech
                    pendingLocalSpeech = null
                    if (!queued.isNullOrBlank()) {
                        speakViaLocalTts(queued)
                    }
                }
            }
        } else if (localTtsReady) {
            speakViaLocalTts(clean)
        } else {
            pendingLocalSpeech = clean
        }
    }

    private fun speakViaLocalTts(text: String) {
        val tts = localTts ?: return
        val hasArabic = text.any { it in '\u0600'..'\u06FF' }
        val locale = if (hasArabic) Locale("ar", "EG") else Locale.US
        val res = tts.setLanguage(locale)
        if (hasArabic && (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED)) {
            tts.setLanguage(Locale("ar"))
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "pezo_local_${System.currentTimeMillis()}")
    }

    fun stopPlayback() {
        player?.runCatching {
            if (isPlaying) stop()
            release()
        }
        player = null
        localTts?.runCatching { stop() }
    }

    fun release() {
        stopRecordingInternal()
        stopPlayback()
        localTts?.runCatching { shutdown() }
        localTts = null
        localTtsReady = false
    }

    private fun stopRecordingInternal() {
        recorder?.runCatching {
            stop()
            release()
        }
        recorder = null
        recordFile = null
    }
}
