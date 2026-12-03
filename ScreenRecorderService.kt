package com.madclip.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

// ───────────────────────── Constantes e helpers globais ─────────────────────────

const val CHANNEL_ID = "madclip_channel"
const val NOTIF_ID_REC = 1001
const val NOTIF_ID_BUBBLE = 1002

fun ensureNotificationChannel(ctx: Context) {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(CHANNEL_ID) == null) {
        val ch = NotificationChannel(CHANNEL_ID, "MadClip", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }
}

enum class RecordingPreset(val label: String, val shortSide: Int, val fps: Int, val bitrate: Int) {
    LEVE("Leve", 720, 30, 4_000_000),
    EQUILIBRADO("Equilibrado", 1080, 60, 8_000_000),
    ULTRA("Ultra", 1080, 60, 12_000_000);

    val description: String
        get() = "${shortSide}p · ${fps}FPS · ${bitrate / 1_000_000}Mbps"
}

// ───────────────────────── Ring Buffer (RAM) ─────────────────────────

class EncodedSample(val data: ByteArray, val ptsUs: Long, val flags: Int) {
    val isKey: Boolean get() = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
}

class ClipSnapshot(
    val video: List<EncodedSample>,
    val audio: List<EncodedSample>,
    val startPtsUs: Long
)

/**
 * Guarda os últimos N segundos de vídeo/áudio JÁ CODIFICADOS (H.264/AAC), o que
 * mantém o uso de RAM baixo (60s a 12Mbps ≈ 90MB). O encoder gera um quadro-chave
 * por segundo, então sempre existe um ponto de corte válido para iniciar o clipe.
 */
class ClipRingBuffer {
    private val lock = Any()
    private val video = java.util.ArrayDeque<EncodedSample>()
    private val audio = java.util.ArrayDeque<EncodedSample>()
    private val marginUs = 2_000_000L

    @Volatile
    var windowUs: Long = 30_000_000L

    fun addVideo(s: EncodedSample) = synchronized(lock) {
        video.addLast(s)
        trim(video, s.ptsUs)
    }

    fun addAudio(s: EncodedSample) = synchronized(lock) {
        audio.addLast(s)
        trim(audio, s.ptsUs)
    }

    private fun trim(q: java.util.ArrayDeque<EncodedSample>, newestPts: Long) {
        val cutoff = newestPts - windowUs - marginUs
        while (true) {
            val head = q.peekFirst() ?: break
            if (head.ptsUs < cutoff) q.pollFirst() else break
        }
    }

    fun bufferedUs(): Long = synchronized(lock) {
        val first = video.peekFirst() ?: return 0L
        val last = video.peekLast() ?: return 0L
        min(last.ptsUs - first.ptsUs, windowUs)
    }

    /** Retorna os últimos [requestedUs] (começando no quadro-chave mais próximo, para trás). */
    fun snapshot(requestedUs: Long): ClipSnapshot? = synchronized(lock) {
        val newest = video.peekLast()?.ptsUs ?: return null
        val target = newest - requestedUs
        var startPts = -1L
        for (s in video) {
            if (!s.isKey) continue
            if (s.ptsUs <= target) {
                startPts = s.ptsUs
            } else {
                if (startPts < 0) startPts = s.ptsUs
                break
            }
        }
        if (startPts < 0) return null
        ClipSnapshot(
            video = video.filter { it.ptsUs >= startPts },
            audio = audio.filter { it.ptsUs >= startPts },
            startPtsUs = startPts
        )
    }

    fun clear() = synchronized(lock) {
        video.clear()
        audio.clear()
    }
}

// ───────────────────────── Saída em MediaStore (Filmes/MadClip) ─────────────────────────

object MediaStoreOutput {
    class Target(val uri: Uri, val pfd: ParcelFileDescriptor)

    fun create(ctx: Context, name: String, subdir: String): Target? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MadClip/$subdir")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
        if (pfd == null) {
            ctx.contentResolver.delete(uri, null, null)
            return null
        }
        return Target(uri, pfd)
    }

    fun finish(ctx: Context, uri: Uri) {
        val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, v, null, null)
    }

    fun discard(ctx: Context, uri: Uri) {
        runCatching { ctx.contentResolver.delete(uri, null, null) }
    }

    fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}

/** Grava o snapshot do ring buffer em um MP4 sem interromper a captura. */
fun writeClip(ctx: Context, snap: ClipSnapshot, vFormat: MediaFormat, aFormat: MediaFormat?): Uri? {
    val target = MediaStoreOutput.create(ctx, "MadClip_${MediaStoreOutput.timestamp()}.mp4", "Clips") ?: return null
    var muxer: MediaMuxer? = null
    var started = false
    var ok = false
    try {
        val m = MediaMuxer(target.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = m
        val vTrack = m.addTrack(vFormat)
        val aTrack = if (aFormat != null) m.addTrack(aFormat) else -1
        m.start()
        started = true

        val info = MediaCodec.BufferInfo()
        fun put(track: Int, s: EncodedSample) {
            info.set(0, s.data.size, max(0L, s.ptsUs - snap.startPtsUs), s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
            m.writeSampleData(track, ByteBuffer.wrap(s.data), info)
        }

        val audio = if (aTrack >= 0) snap.audio else emptyList()
        var ai = 0
        for (v in snap.video) {
            while (ai < audio.size && audio[ai].ptsUs <= v.ptsUs) put(aTrack, audio[ai++])
            put(vTrack, v)
        }
        while (ai < audio.size) put(aTrack, audio[ai++])
        ok = true
    } catch (e: Exception) {
        ok = false
    } finally {
        if (started) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        runCatching { target.pfd.close() }
    }
    return if (ok) {
        MediaStoreOutput.finish(ctx, target.uri)
        target.uri
    } else {
        MediaStoreOutput.discard(ctx, target.uri)
        null
    }
}

/** Gravação principal contínua (opcional), alimentada pelos mesmos encoders do ring buffer. */
class FullRecorder(private val ctx: Context, private val expectAudio: Boolean) {
    private var target: MediaStoreOutput.Target? = null
    private var muxer: MediaMuxer? = null
    private var vFormat: MediaFormat? = null
    private var aFormat: MediaFormat? = null
    private var vTrack = -1
    private var aTrack = -1
    private var started = false
    private var baseUs = -1L
    private val pending = ArrayList<Pair<Boolean, EncodedSample>>()

    @Synchronized
    fun onVideoFormat(f: MediaFormat) {
        vFormat = f
        tryStart()
    }

    @Synchronized
    fun onAudioFormat(f: MediaFormat) {
        aFormat = f
        tryStart()
    }

    private fun tryStart() {
        if (started) return
        val vf = vFormat ?: return
        if (expectAudio && aFormat == null) return
        val t = MediaStoreOutput.create(ctx, "MadClip_REC_${MediaStoreOutput.timestamp()}.mp4", "Gravacoes") ?: return
        try {
            val m = MediaMuxer(t.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            vTrack = m.addTrack(vf)
            aFormat?.let { aTrack = m.addTrack(it) }
            m.start()
            target = t
            muxer = m
            started = true
            pending.forEach { writeNow(it.first, it.second) }
            pending.clear()
        } catch (e: Exception) {
            runCatching { t.pfd.close() }
            MediaStoreOutput.discard(ctx, t.uri)
        }
    }

    @Synchronized
    fun write(isVideo: Boolean, s: EncodedSample) {
        if (!started) {
            if (pending.size < 600) pending.add(isVideo to s)
            return
        }
        writeNow(isVideo, s)
    }

    private fun writeNow(isVideo: Boolean, s: EncodedSample) {
        val m = muxer ?: return
        if (baseUs < 0) {
            if (!isVideo) return          // começa sempre pelo vídeo (quadro-chave inicial)
            baseUs = s.ptsUs
        }
        if (s.ptsUs < baseUs) return
        val track = if (isVideo) vTrack else aTrack
        if (track < 0) return
        val info = MediaCodec.BufferInfo()
        info.set(0, s.data.size, s.ptsUs - baseUs, s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        runCatching { m.writeSampleData(track, ByteBuffer.wrap(s.data), info) }
    }

    @Synchronized
    fun stop() {
        val t = target
        if (started) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        runCatching { t?.pfd?.close() }
        if (t != null) MediaStoreOutput.finish(ctx, t.uri)
        muxer = null
        started = false
    }
}

// ───────────────────────── Serviço ─────────────────────────

class ScreenRecorderService : Service() {

    companion object {
        const val ACTION_START = "com.madclip.app.START"
        const val ACTION_STOP = "com.madclip.app.STOP"
        const val ACTION_SAVE_CLIP = "com.madclip.app.SAVE_CLIP"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_PRESET = "preset"
        const val EXTRA_WINDOW_SEC = "windowSec"
        const val EXTRA_BUBBLE = "bubble"
        const val EXTRA_RECORD_FULL = "recordFull"

        // Estado compartilhado com a UI e com a bolha (mesmo processo).
        val isRecording = MutableStateFlow(false)
        val bufferedSeconds = MutableStateFlow(0)
        val clipWindowSec = MutableStateFlow(30)
        val systemVolume = MutableStateFlow(1f)
        val micVolume = MutableStateFlow(1f)
        val lastEvent = MutableStateFlow<String?>(null)
        val clipSaved = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ring = ClipRingBuffer()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioCodec: MediaCodec? = null
    private var sysRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private var fullRecorder: FullRecorder? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var running = false
    @Volatile private var videoFormat: MediaFormat? = null
    @Volatile private var audioFormat: MediaFormat? = null
    private var hasAudio = false
    private var preset = RecordingPreset.EQUILIBRADO

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post { stopCapture() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_SAVE_CLIP -> saveClip()
            ACTION_STOP -> stopCapture()
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCapture()
        scope.cancel()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    // ── Início ──

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("InlinedApi")
    private fun handleStart(intent: Intent) {
        if (running) return
        ensureNotificationChannel(this)

        // O Android 14 exige startForeground ANTES de obter o MediaProjection.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= 30 && hasMicPermission()) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        ServiceCompat.startForeground(this, NOTIF_ID_REC, buildNotification("Iniciando…"), type)

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null) {
            lastEvent.value = "Permissão de captura inválida"
            stopCapture()
            return
        }

        preset = RecordingPreset.values().getOrElse(intent.getIntExtra(EXTRA_PRESET, 1)) { RecordingPreset.EQUILIBRADO }
        clipWindowSec.value = intent.getIntExtra(EXTRA_WINDOW_SEC, clipWindowSec.value)
        val wantBubble = intent.getBooleanExtra(EXTRA_BUBBLE, true)
        val recordFull = intent.getBooleanExtra(EXTRA_RECORD_FULL, true)

        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            projection = mpm.getMediaProjection(resultCode, data).also {
                it.registerCallback(projectionCallback, mainHandler)   // obrigatório no Android 14+
            }

            acquireWakeLock()
            ring.clear()
            ring.windowUs = clipWindowSec.value * 1_000_000L
            videoFormat = null
            audioFormat = null

            setupAudio()
            fullRecorder = if (recordFull) FullRecorder(applicationContext, hasAudio) else null
            setupVideo()

            running = true
            videoThread = Thread({ videoLoop() }, "madclip-video").also { it.start() }
            if (hasAudio) audioThread = Thread({ audioLoop() }, "madclip-audio").also { it.start() }

            isRecording.value = true
            lastEvent.value = "Gravando"
            startBackgroundJobs()

            if (wantBubble && Settings.canDrawOverlays(this)) {
                ContextCompat.startForegroundService(this, Intent(this, FloatingBubbleService::class.java))
            }
        } catch (e: Exception) {
            lastEvent.value = "Falha ao iniciar: ${e.message}"
            stopCapture()
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MadClip::rec").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun startBackgroundJobs() {
        scope.launch { clipWindowSec.collect { ring.windowUs = it * 1_000_000L } }
        scope.launch {
            var tick = 0
            while (isActive && running) {
                bufferedSeconds.value = (ring.bufferedUs() / 1_000_000L).toInt()
                if (tick++ % 4 == 0) {
                    getSystemService(NotificationManager::class.java).notify(
                        NOTIF_ID_REC,
                        buildNotification("Buffer ${bufferedSeconds.value}s · clipe de ${clipWindowSec.value}s")
                    )
                }
                delay(500)
            }
        }
    }

    // ── Vídeo ──

    @Suppress("DEPRECATION")
    private fun setupVideo() {
        val metrics = DisplayMetrics()
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)

        val scale = min(1f, preset.shortSide.toFloat() / min(metrics.widthPixels, metrics.heightPixels))
        val w = (metrics.widthPixels * scale).toInt().let { it - it % 2 }
        val h = (metrics.heightPixels * scale).toInt().let { it - it % 2 }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, preset.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)        // 1 quadro-chave/s → cortes precisos no buffer
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L) // gera quadros mesmo com tela parada
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        videoCodec = codec

        virtualDisplay = projection!!.createVirtualDisplay(
            "MadClip", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface, null, mainHandler
        )
    }

    private fun videoLoop() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        videoFormat = f
                        fullRecorder?.onVideoFormat(f)
                    }
                    idx >= 0 -> {
                        emit(true, codec, idx, info)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        } catch (_: IllegalStateException) {
            // codec liberado durante o encerramento
        }
    }

    private fun emit(isVideo: Boolean, codec: MediaCodec, idx: Int, info: MediaCodec.BufferInfo) {
        val buf = codec.getOutputBuffer(idx)
        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
        if (buf != null && info.size > 0 && !isConfig) {
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            val bytes = ByteArray(info.size)
            buf.get(bytes)
            val sample = EncodedSample(bytes, info.presentationTimeUs, info.flags)
            if (isVideo) ring.addVideo(sample) else ring.addAudio(sample)
            fullRecorder?.write(isVideo, sample)
        }
        codec.releaseOutputBuffer(idx, false)
    }

    // ── Áudio (sistema + microfone, mixados com volumes independentes) ──

    private val sampleRate = 44100
    private val chunkFrames = 1024

    @SuppressLint("MissingPermission")
    private fun setupAudio() {
        // Áudio interno (AudioPlaybackCapture)
        sysRecord = try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(max(minBuf, chunkFrames * 4) * 4)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        } catch (e: Exception) {
            null
        }

        // Microfone
        micRecord = if (hasMicPermission()) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, sampleRate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    max(minBuf, chunkFrames * 2) * 4
                ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (e: Exception) {
                null
            }
        } else null

        hasAudio = sysRecord != null || micRecord != null
        if (!hasAudio) return

        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, chunkFrames * 4)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec

        sysRecord?.startRecording()
        micRecord?.startRecording()
    }

    private fun audioLoop() {
        val codec = audioCodec ?: return
        val info = MediaCodec.BufferInfo()
        val sysBuf = ShortArray(chunkFrames * 2)
        val micBuf = ShortArray(chunkFrames)
        val mixed = ShortArray(chunkFrames * 2)
        val baseUs = System.nanoTime() / 1000      // mesmo relógio (CLOCK_MONOTONIC) do vídeo
        var framesTotal = 0L

        try {
            while (running) {
                val sysN = sysRecord?.read(sysBuf, 0, sysBuf.size) ?: 0
                val micN = micRecord?.read(micBuf, 0, micBuf.size) ?: 0
                if (sysN <= 0 && micN <= 0) {
                    Thread.sleep(20)
                    continue
                }
                if (sysN < sysBuf.size) sysBuf.fill(0.toShort(), max(sysN, 0), sysBuf.size)
                if (micN < micBuf.size) micBuf.fill(0.toShort(), max(micN, 0), micBuf.size)

                val sv = systemVolume.value
                val mv = micVolume.value
                for (i in 0 until chunkFrames) {
                    val m = micBuf[i] * mv
                    val l = sysBuf[2 * i] * sv + m
                    val r = sysBuf[2 * i + 1] * sv + m
                    mixed[2 * i] = l.coerceIn(-32768f, 32767f).toInt().toShort()
                    mixed[2 * i + 1] = r.coerceIn(-32768f, 32767f).toInt().toShort()
                }

                val inIdx = codec.dequeueInputBuffer(20_000)
                if (inIdx >= 0) {
                    val ib = codec.getInputBuffer(inIdx)!!
                    ib.clear()
                    ib.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(mixed)
                    val pts = baseUs + framesTotal * 1_000_000L / sampleRate
                    codec.queueInputBuffer(inIdx, 0, mixed.size * 2, pts, 0)
                    framesTotal += chunkFrames
                }
                drainAudio(codec, info)
            }
        } catch (_: IllegalStateException) {
        } catch (_: InterruptedException) {
        }
    }

    private fun drainAudio(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 0)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    audioFormat = f
                    fullRecorder?.onAudioFormat(f)
                }
                idx >= 0 -> emit(false, codec, idx, info)
                else -> return
            }
        }
    }

    // ── Salvar clipe do passado (sem parar a gravação) ──

    private fun saveClip() {
        val vf = videoFormat
        if (!running || vf == null) {
            toast("Inicie a gravação primeiro")
            return
        }
        val snap = ring.snapshot(clipWindowSec.value * 1_000_000L)
        if (snap == null) {
            toast("Buffer ainda vazio, aguarde 1–2s")
            return
        }
        val af = if (hasAudio) audioFormat else null
        ioExecutor.execute {
            val uri = writeClip(applicationContext, snap, vf, af)
            if (uri != null) {
                lastEvent.value = "Clipe salvo em Filmes/MadClip/Clips"
                clipSaved.tryEmit(true)
                toast("Clipe salvo ✓")
            } else {
                lastEvent.value = "Falha ao salvar o clipe"
                toast("Falha ao salvar o clipe")
            }
        }
    }

    private fun toast(msg: String) {
        mainHandler.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
    }

    // ── Encerramento ──

    @Synchronized
    private fun stopCapture() {
        val wasRunning = running
        running = false

        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { audioThread?.join(500) }
        runCatching { videoThread?.join(500) }
        audioThread = null
        videoThread = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null

        videoCodec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        videoCodec = null
        runCatching { inputSurface?.release() }
        inputSurface = null

        audioCodec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        audioCodec = null
        sysRecord?.let { runCatching { it.stop() }; runCatching { it.release() } }
        micRecord?.let { runCatching { it.stop() }; runCatching { it.release() } }
        sysRecord = null
        micRecord = null

        fullRecorder?.stop()
        fullRecorder = null

        stopService(Intent(this, FloatingBubbleService::class.java))
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null

        ring.clear()
        isRecording.value = false
        bufferedSeconds.value = 0
        if (wasRunning) lastEvent.value = "Gravação finalizada"

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        fun svc(action: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, ScreenRecorderService::class.java).setAction(action), flags
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_madclip)
            .setContentTitle("MadClip")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Salvar clipe", svc(ACTION_SAVE_CLIP, 1))
            .addAction(0, "Parar", svc(ACTION_STOP, 2))
            .build()
    }
}
