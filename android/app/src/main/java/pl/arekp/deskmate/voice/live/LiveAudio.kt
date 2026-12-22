package pl.arekp.deskmate.voice.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import pl.arekp.deskmate.DiagLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.sqrt

// Dźwięk dla Gemini Live. Na podstawie projektu Orbit (dinosaurmike/Orbit, licencja MIT,
// Copyright (c) 2026 dinosaurmike) – przepisane i dostosowane do DeskMate.

/**
 * Mikrofon: PCM 16 kHz mono, kawałki po 50 ms. Źródło VOICE_COMMUNICATION + wycinanie echa (AEC)
 * i szumu – żeby głos robota z głośnika nie był brany za użytkownika (wtedy da się mu przerwać).
 */
class LiveMicrophone {
    /** 0 = cisza, 1 = głośno. */
    @Volatile var level = 0f
        private set
    @Volatile var onSound: ((ByteArray) -> Unit)? = null
    @Volatile private var worker: Thread? = null
    @Volatile var echoCancel = false
        private set

    @SuppressLint("MissingPermission") // RECORD_AUDIO sprawdza MainActivity
    fun start(): Boolean {
        if (worker != null) return true
        val rate = 16_000
        val buf = maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), rate / 5)
        val rec = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf)
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull() ?: return false
        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
        echoCancel = aec != null
        val t = Thread({
            val samples = ShortArray(rate / 20) // 50 ms
            try {
                if (worker !== Thread.currentThread()) return@Thread
                rec.startRecording()
                while (worker === Thread.currentThread()) {
                    val n = rec.read(samples, 0, samples.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    for (i in 0 until n) sum += samples[i].toDouble() * samples[i]
                    level = (sqrt(sum / n) / 3000.0).toFloat().coerceIn(0f, 1f)
                    val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                    bytes.asShortBuffer().put(samples, 0, n)
                    onSound?.invoke(bytes.array())
                }
            } catch (e: Exception) {
                DiagLog.w(TAG, "Mikrofon Live", e)
            } finally {
                runCatching { rec.stop() }
                aec?.release()
                ns?.release()
                rec.release()
                level = 0f
            }
        }, "live-mic")
        worker = t
        t.start()
        return true
    }

    /** Zatrzymuje i czeka (krótko), aż mikrofon będzie wolny dla innych (rozpoznawanie mowy, słowo budzące). */
    fun stop() {
        val t = worker ?: return
        worker = null
        runCatching { t.join(400) }
    }

    private companion object { const val TAG = "LiveMic" }
}

/**
 * Głośnik: PCM 24 kHz z Gemini. Tryb „rozmowy przez głośnik” (MODE_IN_COMMUNICATION), żeby
 * telefon mógł wyciąć własny głos z mikrofonu. Wszystko na jednym wątku dźwięku (bez zacięć oczu).
 */
class LiveSpeaker(private val audio: AudioManager) {
    private val rate = 24_000
    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "live-speaker") }
    @Volatile private var track: AudioTrack? = null
    @Volatile private var framesWritten = 0L
    @Volatile private var lastBusy = 0L
    @Volatile private var generation = 0
    @Volatile private var callMode = false
    private val levels = java.util.ArrayDeque<Pair<Long, Float>>()

    /** Zadanie na wątku dźwięku; po zakończeniu rozmowy (wątek zamknięty) – pomijane. */
    private fun post(block: () -> Unit) {
        runCatching { thread.execute(block) }
    }

    fun beginConversation() {
        callMode = true
        post {
            try {
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= 31) {
                    audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        ?.let { audio.setCommunicationDevice(it) }
                } else {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = true
                }
            } catch (e: Exception) {
                DiagLog.w(TAG, "Tryb rozmowy niedostępny", e)
            }
        }
    }

    fun endConversation() {
        stop()
        if (!callMode) {
            thread.shutdown()
            return
        }
        callMode = false
        post {
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    audio.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = false
                }
                audio.mode = AudioManager.MODE_NORMAL
            } catch (e: Exception) {
                DiagLog.w(TAG, "Wyjście z trybu rozmowy", e)
            }
        }
        thread.shutdown() // wątek kończy się po wykonaniu zaległych zadań – głośnik jest jednorazowy
    }

    fun play(sound: ByteArray) {
        val gen = generation
        post {
            if (gen != generation) return@post // przerwano, zanim to doszło
            val t = track ?: newTrack()
            val s = ByteBuffer.wrap(sound).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val piece = rate / 20
            var start = 0
            while (start < s.limit()) {
                val end = minOf(start + piece, s.limit())
                var sum = 0.0
                for (i in start until end) sum += s.get(i).toDouble() * s.get(i)
                val loud = (sqrt(sum / (end - start)) / 4000.0).toFloat().coerceIn(0f, 1f)
                synchronized(levels) { levels.add(framesWritten + end to loud) }
                start = end
            }
            framesWritten += sound.size / 2
            t.write(sound, 0, sound.size)
        }
    }

    private fun newTrack(): AudioTrack {
        val usage = if (callMode) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(rate * 2)
            .build()
        t.play()
        track = t
        framesWritten = 0
        synchronized(levels) { levels.clear() }
        return t
    }

    /** Głośność głosu w tej chwili (0..1) – do ruchu ust. */
    fun level(): Float {
        val t = track ?: return 0f
        val head = try { t.playbackHeadPosition.toLong() } catch (e: IllegalStateException) { return 0f }
        synchronized(levels) {
            while (levels.isNotEmpty() && levels.first().first < head) levels.removeFirst()
            return levels.peekFirst()?.second ?: 0f
        }
    }

    /** Mówi teraz (albo przed chwilą – 400 ms zapasu na echo). */
    fun busy(): Boolean {
        val t = track ?: return false
        try {
            if (t.playbackHeadPosition < framesWritten) lastBusy = System.currentTimeMillis()
        } catch (e: IllegalStateException) {
            return false
        }
        return System.currentTimeMillis() - lastBusy < 400
    }

    /** Natychmiast milknie i wyrzuca to, co czekało w kolejce. */
    fun stop() {
        generation++
        post {
            val t = track
            track = null
            t?.run { runCatching { pause(); flush() }; release() }
            synchronized(levels) { levels.clear() }
        }
    }

    private companion object { const val TAG = "LiveSpeaker" }
}
