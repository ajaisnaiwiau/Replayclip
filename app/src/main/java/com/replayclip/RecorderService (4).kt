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
import kotlin.math.abs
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
        const val ACTION_SAVE = "com.replayclip.SAVE"   // salva o clipe dos últimos 15 s
        const val ACTION_REC = "com.replayclip.REC"     // liga/desliga a gravação manual

        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_MIC = "mic"

        const val CHANNEL = "rec"

        const val FPS = 24
        const val BITRATE = 6_000_000          // 6 Mbps (era 8)
        const val CLIP_SECS = 15               // clipe "dos 15 segundos anteriores"

        private const val SAMPLE_RATE = 44100

        // maior lado do vídeo em pixels. 1280 = 720p (leve e ainda nítido no celular).
        // Se quiser mais nitidez, suba para 1600; se o celular ainda engasgar, desça para 960.
        private const val MAX_SIDE = 1280
        private const val AUDIO_BITRATE = 96_000   // era 128 kbps

        // volume da sua voz (microfone): 1.0 = original. Se ainda ficar baixo, suba (ex.: 4.0).
        // Se ficar com chiado/estourado, desça (ex.: 2.0).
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

    private var manualActive = false
    private var manualStartMs = 0L

    // gravação manual: vai direto para o arquivo, sem limite de tempo
    private val muxLock = Any()
    private var manualMux: MediaMuxer? = null
    private var manualPfd: ParcelFileDescriptor? = null
    private var manualUri: android.net.Uri? = null
    private var manualVTrack = -1
    private var manualATrack = -1
    private var manualBase = -1L

    private var overlay: View? = null
    private var manualBtn: TextView? = null

    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (running) return START_NOT_STICKY
                createChannel()
                goForeground()
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (data == null) {
                    stopAll()
                    return START_NOT_STICKY
                }
                try {
                    begin(code, data, intent.getBooleanExtra(EXTRA_MIC, false))
                } catch (e: Exception) {
                    toast("Falha ao iniciar: ${e.message}")
                    stopAll()
                }
            }
            ACTION_SAVE -> if (running) {
                toast("Salvando clipe dos últimos ${CLIP_SECS}s…")
                saveClip(CLIP_SECS)
            } else stopSelf()
            ACTION_REC -> if (running) toggleManual() else stopSelf()
            ACTION_STOP -> stopAll()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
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
            // quadro-chave a cada 2 s: quadro-chave é caro em bits, então sobra mais qualidade
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // VBR: gasta menos bits em tela parada e mais quando tem movimento
            if (vbr) setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            // perfil High comprime melhor que o Baseline com o mesmo bitrate
            if (high) setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            )
            // tela parada continua gerando quadros
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / FPS)
        }

    /** Procura um encoder H.264 por hardware (o chip faz o trabalho, bem mais leve que por software). */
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

    /** Cria o encoder H.264 (por hardware) com perfil High + VBR; se o celular não aceitar, cai para o padrão. */
    private fun createVideoEncoder(w: Int, h: Int): MediaCodec {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        var enc = newEncoder()
        val vbr = runCatching {
            enc.codecInfo.getCapabilitiesForType(mime).encoderCapabilities
                .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }.getOrDefault(false)
        try {
            enc.configure(buildVideoFormat(w, h, true, vbr), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            runCatching { enc.release() }
            enc = newEncoder()
            try {
                enc.configure(buildVideoFormat(w, h, false, vbr), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e2: Exception) {
                // último recurso: encoder padrão do sistema
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(mime)
                enc.configure(buildVideoFormat(w, h, false, vbr), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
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
        startForeground(1, buildNotification(), type)
    }

    // ------------------------------------------------------------ codificação

    private fun addSample(q: ArrayDeque<Sample>, s: Sample) {
        synchronized(lock) {
            q.addLast(s)
            val keepUs = (keepSecs + 3) * 1_000_000L
            while (q.size > 1 && s.ptsUs - q.peekFirst()!!.ptsUs > keepUs) q.pollFirst()
        }
        writeManual(s, q === video)
    }

    /** Se a gravação manual estiver ligada, grava o pedaço direto no arquivo. */
    private fun writeManual(s: Sample, isVideo: Boolean) {
        synchronized(muxLock) {
            val mux = manualMux ?: return
            if (manualBase < 0) {
                // começa só em um quadro-chave de vídeo
                if (!isVideo || (s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) return
                manualBase = s.ptsUs
            }
            if (s.ptsUs < manualBase) return
            val track = if (isVideo) manualVTrack else manualATrack
            if (track < 0) return
            val bi = MediaCodec.BufferInfo()
            bi.set(0, s.data.size, s.ptsUs - manualBase, s.flags)
            runCatching { mux.writeSampleData(track, ByteBuffer.wrap(s.data), bi) }
        }
    }

    private fun drain(enc: MediaCodec, info: MediaCodec.BufferInfo, q: ArrayDeque<Sample>, isVideo: Boolean, timeoutUs: Long) {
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
            while (recording) drain(enc, info, video, true, 10_000)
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
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = max(minBuf, 4096) * 4

            // áudio interno do celular (jogo, vídeo, etc.)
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
            }

            // microfone (opcional), misturado com o áudio interno
            if (wantMic) {
                // VOICE_RECOGNITION costuma captar a voz mais forte; se não der, cai para o MIC comum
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
                        } else r.release()
                    } catch (ex: Exception) {
                    }
                }
            }

            val s = sysRec
            val m = micRec
            if (s == null && m == null) return // sem áudio: o clipe sai só com vídeo

            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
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
            val info = MediaCodec.BufferInfo()

            while (recording) {
                var n: Int
                if (s != null) {
                    n = s.read(a, 0, a.size)
                    if (n > 0 && m != null) {
                        val k = max(m.read(b, 0, n), 0)
                        for (i in 0 until n) {
                            val mv = if (i < k) (b[i] * MIC_GAIN).toInt() else 0
                            a[i] = (a[i] + mv).coerceIn(-32768, 32767).toShort()
                        }
                    }
                } else {
                    n = m!!.read(a, 0, a.size)
                    for (i in 0 until max(n, 0)) {
                        a[i] = (a[i] * MIC_GAIN).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }
                if (n < 0) break
                if (n == 0) continue

                val idx = e.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val ib = e.getInputBuffer(idx)!!
                    ib.clear()
                    ib.order(ByteOrder.LITTLE_ENDIAN)
                    ib.asShortBuffer().put(a, 0, n)
                    val pts = System.nanoTime() / 1000 - n * 1_000_000L / SAMPLE_RATE
                    e.queueInputBuffer(idx, 0, n * 2, pts, 0)
                }
                drain(e, info, audio, false, 0)
            }
        } catch (e: Exception) {
            // áudio é "extra": se falhar, o vídeo continua
        } finally {
            runCatching { sysRec?.stop() }
            runCatching { sysRec?.release() }
            runCatching { micRec?.stop() }
            runCatching { micRec?.release() }
            runCatching { enc?.stop() }
            runCatching { enc?.release() }
        }
    }

    // ------------------------------------------------------------------ salvar

    /** Tira uma "foto" do buffer agora e grava os últimos [secs] segundos num MP4. */
    private fun saveClip(secs: Int) {
        val snap = synchronized(lock) {
            Snap(ArrayList(video), ArrayList(audio), videoFormat, audioFormat)
        }
        if (snap.video.isEmpty() || snap.vf == null) {
            toast("Ainda não há vídeo gravado. Tente de novo em alguns segundos.")
            return
        }
        Thread({ writeClip(snap, secs) }, "rc-save").start()
    }

    private fun writeClip(s: Snap, secs: Int) {
        var uri: android.net.Uri? = null
        try {
            val vf = s.vf ?: return
            fun isKey(x: Sample) = (x.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

            val endPts = s.video.last().ptsUs
            val wanted = endPts - secs * 1_000_000L
            val first = s.video.lastOrNull { it.ptsUs <= wanted && isKey(it) }
                ?: s.video.firstOrNull { isKey(it) }
            if (first == null) {
                toast("Sem quadro-chave ainda. Tente de novo.")
                return
            }
            val base = first.ptsUs
            val vl = s.video.filter { it.ptsUs >= base }
            val af = s.af
            val al = if (af != null) s.audio.filter { it.ptsUs >= base } else emptyList()

            val name = "ReplayClip_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReplayClip")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("não consegui criar o arquivo")
            uri = u

            contentResolver.openFileDescriptor(u, "w")!!.use { pfd ->
                val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val vTrack = mux.addTrack(vf)
                val aTrack = if (af != null) mux.addTrack(af) else -1
                mux.start()

                val bi = MediaCodec.BufferInfo()
                var i = 0
                var j = 0
                while (i < vl.size || j < al.size) {
                    val useV = j >= al.size || (i < vl.size && vl[i].ptsUs <= al[j].ptsUs)
                    val smp = if (useV) vl[i++] else al[j++]
                    bi.set(0, smp.data.size, smp.ptsUs - base, smp.flags)
                    mux.writeSampleData(if (useV) vTrack else aTrack, ByteBuffer.wrap(smp.data), bi)
                }
                mux.stop()
                mux.release()
            }

            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            contentResolver.update(u, done, null, null)
            toast("Clipe salvo em Filmes/ReplayClip")
        } catch (e: Exception) {
            uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            toast("Erro ao salvar: ${e.message}")
        }
    }

    // ------------------------------------------------------- gravação manual

    private fun toggleManual() {
        if (!running) return
        if (!manualActive) {
            if (!startManualFile()) {
                toast("Ainda não dá para iniciar. Tente de novo em alguns segundos.")
                return
            }
            manualActive = true
            manualStartMs = SystemClock.elapsedRealtime()
            manualStart = manualStartMs
            manualOn = true
            toast("Gravação manual INICIADA, sem limite. Toque de novo para parar e salvar.")
        } else {
            manualActive = false
            manualOn = false
            finishManual()
            toast("Gravação manual parada. Salvando…")
        }
        refreshOverlay()
    }

    private fun startManualFile(): Boolean {
        val vf = synchronized(lock) { videoFormat } ?: return false
        val af = synchronized(lock) { audioFormat }
        return try {
            val name = "ReplayClip_Manual_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReplayClip")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            val pfd = contentResolver.openFileDescriptor(u, "w") ?: return false
            val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vt = mux.addTrack(vf)
            val at = if (af != null) mux.addTrack(af) else -1
            mux.start()
            synchronized(muxLock) {
                manualUri = u
                manualPfd = pfd
                manualVTrack = vt
                manualATrack = at
                manualBase = -1L
                manualMux = mux
            }
            true
        } catch (e: Exception) {
            toast("Erro ao iniciar gravação: ${e.message}")
            false
        }
    }

    private fun finishManual() {
        val t = synchronized(muxLock) {
            val r = Triple(manualMux, manualPfd, manualUri)
            manualMux = null
            manualPfd = null
            manualUri = null
            r
        }
        val mux = t.first ?: return
        val pfd = t.second
        val u = t.third
        Thread({
            val ok = runCatching { mux.stop() }.isSuccess
            runCatching { mux.release() }
            runCatching { pfd?.close() }
            if (u != null) {
                if (ok) {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    runCatching { contentResolver.update(u, done, null, null) }
                    toast("Gravação salva em Filmes/ReplayClip")
                } else {
                    runCatching { contentResolver.delete(u, null, null) }
                    toast("Gravação muito curta, não foi salva.")
                }
            }
        }, "rc-manual-save").start()
    }

    // ------------------------------------------------------------------ parar

    private fun failed(msg: String) {
        ui.post {
            toast(msg)
            stopAll()
        }
    }

    private fun stopAll() {
        if (stopped) return
        stopped = true
        recording = false
        running = false
        manualOn = false
        finishManual()
        removeOverlay()
        runCatching { display?.release() }
        display = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    // ------------------------------------------------------------ notificação

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Gravação", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun action(act: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code,
        Intent(this, RecorderService::class.java).setAction(act),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("ReplayClip gravando")
            .setContentText("Clipe dos últimos ${CLIP_SECS}s sempre pronto")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_save, "Salvar clipe", action(ACTION_SAVE, 1))
            .addAction(android.R.drawable.ic_menu_recent_history, "Manual", action(ACTION_REC, 2))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Parar", action(ACTION_STOP, 3))
            .build()

    // ----------------------------------------------------------------- bolinha

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun circle(label: String, color: Int) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 11f
        gravity = Gravity.CENTER
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(54), dp(54)).apply {
            setMargins(dp(4), dp(4), dp(4), dp(4))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addOverlay() {
        if (overlay != null) return
        if (!Settings.canDrawOverlays(this)) return // sem permissão: só os botões da notificação
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(200)
        }

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // arrastar a bolinha; toque curto = clique
        fun attach(v: View, onClick: () -> Unit) {
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            v.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        startX = lp.x
                        startY = lp.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                        if (moved) {
                            lp.x = startX + dx.toInt()
                            lp.y = startY + dy.toInt()
                            runCatching { wm.updateViewLayout(box, lp) }
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) onClick()
                }
                true
            }
        }

        val saveBtn = circle("SALVAR", Color.parseColor("#E53935"))
        attach(saveBtn) {
            if (running) {
                toast("Salvando clipe dos últimos ${CLIP_SECS}s…")
                saveClip(CLIP_SECS)
            }
        }
        val recBtn = circle("REC", Color.parseColor("#424242"))
        attach(recBtn) { toggleManual() }

        box.addView(saveBtn)
        box.addView(recBtn)
        manualBtn = recBtn
        overlay = box
        runCatching { wm.addView(box, lp) }
    }

    private fun refreshOverlay() {
        ui.post {
            val b = manualBtn ?: return@post
            val on = manualActive
            b.text = if (on) "PARAR" else "REC"
            (b.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (on) "#43A047" else "#424242")
            )
        }
    }

    private fun removeOverlay() {
        val v = overlay ?: return
        overlay = null
        manualBtn = null
        ui.post {
            runCatching {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v)
            }
        }
    }

    // ------------------------------------------------------------------- aviso

    private fun toast(msg: String) {
        ui.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
    }
}
