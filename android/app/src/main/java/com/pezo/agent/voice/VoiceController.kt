package com.pezo.agent.voice

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import java.io.File

/**
 * Lightweight native Android audio recorder (for `POST /voice/stt`) and player (for `POST /voice/tts`).
 * Zero local ML/model bloat.
 */
class VoiceController(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var player: MediaPlayer? = null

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

    fun stopPlayback() {
        player?.runCatching {
            if (isPlaying) stop()
            release()
        }
        player = null
    }

    fun release() {
        stopRecordingInternal()
        stopPlayback()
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
