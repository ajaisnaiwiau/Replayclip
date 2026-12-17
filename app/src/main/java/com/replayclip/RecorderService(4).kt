
package com.replayclip

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Um pedaço já codificado (vídeo H.264 ou áudio AAC) guardado no buffer circular. */
class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

private class Snap(
    val video: List<Sample>,
    val audio: List<Sample>,
    val vf: MediaFormat?,
    val af: MediaFormat?
)

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.replayclip.START"
        const val ACTION_STOP = "com.replayclip.STOP"
        const val ACTION_SAVE = "com.replayclip.SAVE"
        const val ACTION_REC = "com.replayclip.REC"
        const val ACTION_REMOTE_BLOCK = "com.replayclip.REMOTE_BLOCK"
        const val ACTION_REMOTE_REFRESH = "com.replayclip.REMOTE_REFRESH"

        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_MIC = "mic"

        const val CHANNEL = "rec"

        const val FPS = 24
        const val BITRATE = 6_000_000
        const val CLIP_SECS = 15

        private const val SAMPLE_RATE = 44100
        private const val MAX_SIDE = 1280
        private const val AUDIO_BITRATE = 96_000
        private const val MIC_GAIN = 3.0f

        @Volatile var running = false
        @Volatile var manualOn = false
        @Volatile var manualStart = 0L
    }

    private val lock = Any()
    private val video = ArrayDeque<Sample>()
    private val audio = ArrayDeque<Sample>()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null

    @Volatile private var recording = false
    @Volatile private var keepSecs = CLIP_SECS
    private var stopped = false
    @Volatile private var checkingMaintenance = false

    private var manualActive = false
    private var manualStartMs = 0L

    private val muxLock = Any()
    private var manualMux: MediaMuxer? = null
    private var manualPfd: ParcelFileDescriptor? = null
    private var manualUri: android.net.Uri? = null
    private var manualVTrack = -1
    private var manualATrack = -1
    private var manualBase = -1L

    private var overlay: View? = null
    private var manualBtn: TextView? = null
    private var overlayClipBtn: TextView? = null
    private val manualPending = ArrayList<Pair<Sample, Boolean>>()

    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (running || checkingMaintenance) return START_NOT_STICKY

                createChannel()
                goForeground()

                val code = intent.getIntExtra(EXTRA_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                val wantMic = intent.getBooleanExtra(EXTRA_MIC, false)

                if (data == null) {
                    toast("Dados da captura não encontrados. Tente novamente.")
                    stopAll()
                    return START_NOT_STICKY
                }

                checkingMaintenance = true
                SupabaseControl.getStatus { status ->
                    checkingMaintenance = false

                    if (status.equals("active", ignoreCase = true)) {
                        try {
                            begin(code, data, wantMic)
                        } catch (e: Exception) {
                            toast("Falha ao iniciar: ${e.message}")
                            stopAll()
                        }
                    } else if (status.equals("maintenance", ignoreCase = true)) {
                        toast("ReplayClip em manutenção. Tente novamente mais tarde.")
                        stopAll()
                    } else {
                        toast("Não foi possível verificar a liberação. Verifique sua internet e tente novamente.")
                        stopAll()
                    }
                }
            }

            ACTION_SAVE -> {
                if (running && isRemoteActive()) {
                    toast("Salvando clipe dos últimos ${CLIP_SECS}s…")
                    saveClip(CLIP_SECS)
                } else {
                    toast("Função bloqueada pelo servidor.")
                }
            }

            ACTION_REC -> {
                if (running && isRemoteActive()) toggleManual()
                else toast("Função bloqueada pelo servidor.")
            }

            ACTION_REMOTE_BLOCK -> {
                if (running) {
                    toast("Acesso desativado pelo servidor. Todas as gravações foram interrompidas.")
                    stopAll(saveManual = false)
                }
            }

            ACTION_REMOTE_REFRESH -> updateOverlay()
            ACTION_STOP -> stopAll()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        checkingMaintenance = false
        stopAll()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ início

    private fun begin(code: Int, data: Intent, wantMic: Boolean) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
            ?: throw IllegalStateException("permissão de captura negada")

        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                ui.post {
                    toast("Captura de tela encerrada.")
                    stopAll()
                }
            }
        }, ui)
        projection = p

        @Suppress("DEPRECATION")
        val dm = DisplayMetrics().also {
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(it)
        }

        val scale = min(1f, MAX_SIDE.toFloat() / max(dm.widthPixels, dm.heightPixels))
        val w = ((dm.widthPixels * scale).toInt() / 16) * 16
        val h = ((dm.heightPixels * scale).toInt() / 16) * 16

        val enc = createVideoEncoder(w, h)
        val surface = enc.createInputSurface()
        enc.start()

        display = p.createVirtualDisplay(
            "replayclip", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )

        recording = true
        Thread({ videoLoop(enc, surface) }, "rc-video").start()
        Thread({ audioLoop(p, wantMic) }, "rc-audio").start()

        addOverlay()
        running = true
    }

    private fun buildVideoFormat(w: Int, h: Int, high: Boolean, vbr: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (vbr) setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            if (high) setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            )
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / FPS)
        }

    /** Procura um encoder H.264 por hardware. */
    private fun hardwareAvcEncoder(): MediaCodec? = runCatching {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated && !ci.isSoftwareOnly
                else !ci.name.startsWith("OMX.google.") && !ci.name.startsWith("c2.android.")
        }
        info?.let { MediaCodec.createByCodecName(it.name) }
    }.getOrNull()

    private fun newEncoder(): MediaCodec =
        hardwareAvcEncoder() ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)

    private fun createVideoEncoder(w: Int, h: Int): MediaCodec {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        var enc = newEncoder()
        val vbr = runCatching {
            enc.codecInfo.getCapabilitiesForType(mime).encoderCapabilities
                .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }.getOrDefault(false)

        try {
            enc.configure(
                buildVideoFormat(w, h, true, vbr),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
        } catch (e: Exception) {
            runCatching { enc.release() }
            enc = newEncoder()
            try {
                enc.configure(
                    buildVideoFormat(w, h, false, vbr),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            } catch (e2: Exception) {
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(mime)
                enc.configure(
                    buildVideoFormat(w, h, false, vbr),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            }
        }
        return enc
    }

    private fun goForeground() {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= 30 &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, buildNotification(), type)
        } else {
            startForeground(1, buildNotification())
        }
    }

    // ------------------------------------------------------------ codificação

    private fun addSample(q: ArrayDeque<Sample>, s: Sample) {
        synchronized(lock) {
            q.addLast(s)
            val keepUs = (keepSecs + 3) * 1_000_000L
            while (q.size > 1 && s.ptsUs - q.peekFirst()!!.ptsUs > keepUs) {
                q.pollFirst()
            }
        }
        writeManual(s, q === video)
    }

    private fun writeManual(s: Sample, isVideo: Boolean) {
        synchronized(muxLock) {
            if (!manualActive || (manualMux == null && manualPfd == null)) return

            if (manualBase < 0) {
                if (!isVideo || (s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) return
                manualBase = s.ptsUs
            }
            if (s.ptsUs < manualBase) return

            val mux = manualMux
            if (mux == null) {
                manualPending.add(s to isVideo)
                val formats = synchronized(lock) { videoFormat to audioFormat }
                val vf = formats.first ?: return
                val af = formats.second
                if (af == null && SystemClock.elapsedRealtime() - manualStartMs < 2500L) return

                try {
                    val m = manualPfd ?: return
                    val out = MediaMuxer(m.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    manualVTrack = out.addTrack(vf)
                    manualATrack = if (af != null) out.addTrack(af) else -1
                    out.start()
                    manualMux = out

                    val pending = manualPending.sortedBy { it.first.ptsUs }
                    manualPending.clear()
                    for ((sample, videoSample) in pending) {
                        writeManualSample(out, sample, videoSample)
                    }
                } catch (e: Exception) {
                    manualPending.clear()
                    ui.post { toast("Erro ao preparar gravação manual: ${e.message}") }
                    closeManualOutput(deleteFile = true)
                    manualActive = false
                    manualOn = false
                }
                return
            }

            writeManualSample(mux, s, isVideo)
        }
    }

    private fun writeManualSample(mux: MediaMuxer, s: Sample, isVideo: Boolean) {
        val track = if (isVideo) manualVTrack else manualATrack
        if (track < 0 || s.ptsUs < manualBase) return

        val bi = MediaCodec.BufferInfo()
        bi.set(0, s.data.size, s.ptsUs - manualBase, s.flags)
        runCatching { mux.writeSampleData(track, ByteBuffer.wrap(s.data), bi) }
    }

    private fun closeManualOutput(deleteFile: Boolean) {
        runCatching { manualMux?.stop() }
        runCatching { manualMux?.release() }
        runCatching { manualPfd?.close() }

        if (deleteFile) {
            manualUri?.let { runCatching { contentResolver.delete(it, null, null) } }
        }

        manualMux = null
        manualPfd = null
        manualUri = null
        manualVTrack = -1
        manualATrack = -1
        manualBase = -1L
        manualPending.clear()
    }

    private fun drain(
        enc: MediaCodec,
        info: MediaCodec.BufferInfo,
        q: ArrayDeque<Sample>,
        isVideo: Boolean,
        timeoutUs: Long
    ) {
        while (true) {
            val i = enc.dequeueOutputBuffer(info, timeoutUs)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return

            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) {
                    if (isVideo) videoFormat = enc.outputFormat else audioFormat = enc.outputFormat
                }
                continue
            }

            if (i >= 0) {
                val buf = enc.getOutputBuffer(i)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                if (buf != null && info.size > 0 && !isConfig) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(bytes)
                    addSample(q, Sample(bytes, info.presentationTimeUs, info.flags))
                }

                enc.releaseOutputBuffer(i, false)
            }
        }
    }

    private fun videoLoop(enc: MediaCodec, surface: Surface) {
        val info = MediaCodec.BufferInfo()
        try {
            while (recording) {
                drain(enc, info, video, true, 10_000)
            }
        } catch (e: Exception) {
            if (recording) failed("Erro no vídeo: ${e.message}")
        } finally {
            runCatching { enc.stop() }
            runCatching { enc.release() }
            runCatching { surface.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun audioLoop(p: MediaProjection, wantMic: Boolean) {
        var sysRec: AudioRecord? = null
        var micRec: AudioRecord? = null
        var enc: MediaCodec? = null

        try {
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = max(minBuf, 4096) * 4

            try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val r = AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()

                if (r.state == AudioRecord.STATE_INITIALIZED) sysRec = r else r.release()
            } catch (ex: Exception) {
                // Captura de áudio interno é opcional.
            }

            if (wantMic) {
                val sources = intArrayOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC
                )

                for (src in sources) {
                    try {
                        val r = AudioRecord.Builder()
                            .setAudioSource(src)
                            .setAudioFormat(fmt)
                            .setBufferSizeInBytes(bufBytes)
                            .build()

                        if (r.state == AudioRecord.STATE_INITIALIZED) {
                            micRec = r
                            break
                        } else {
                            r.release()
                        }
                    } catch (ex: Exception) {
                        // Tenta a próxima fonte de microfone.
                    }
                }
            }

            val s = sysRec
            val m = micRec
            if (s == null && m == null) return

            val af = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SAMPLE_RATE,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }

            val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            e.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            e.start()
            enc = e

            s?.startRecording()
            m?.startRecording()

            val a = ShortArray(2048)
            val b = ShortArray(2048)
