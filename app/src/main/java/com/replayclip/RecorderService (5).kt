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
        // EXTRA_MIC mantido para compatibilidade com versões anteriores.
        const val EXTRA_MIC = "mic"
        const val EXTRA_AUDIO_SOURCE = "audio_source"

        const val AUDIO_INTERNAL = 0
        const val AUDIO_MIC = 1
        const val AUDIO_MIX = 2

        const val CHANNEL = "rec"
        const val CLIP_SECS = 30
        const val MODE_MANUAL = 0
        const val MODE_CLIP = 1
        const val MODE_BOTH = 2

        private const val SAMPLE_RATE = 48000
        private const val MIC_GAIN = 1.5f

        @Volatile var running = false
        @Volatile var manualOn = false
        @Volatile var manualStart = 0L

        // Informações da última configuração aplicada, acessíveis pela MainActivity.
        @Volatile var displayBitrateMode = "aguardando gravação"
        @Volatile var displayVideoBitrateKbps = 6000
        @Volatile var displayFps = 60
        @Volatile var displayResolution = 1080
        @Volatile var displayEncoderName = "não identificado"
    }

    @Volatile private var activeFps = 60
    @Volatile private var activeVideoBitrate = 6_000_000
    @Volatile private var activeAudioBitrate = 160_000
    @Volatile private var activeBitrateModeLabel = "não identificado"
    @Volatile private var activeVideoEncoderName = "não identificado"
    @Volatile private var activeMode = MODE_BOTH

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
    private var manualPaused = false
    private var manualPauseStartedUs = 0L
    private var manualPausedTotalUs = 0L
    private var manualStartMs = 0L

    private val muxLock = Any()
    private var manualMux: MediaMuxer? = null
    private var manualPfd: ParcelFileDescriptor? = null
    private var manualUri: android.net.Uri? = null
    private var manualVTrack = -1
    private var manualATrack = -1
    private var manualBase = -1L

    private var overlay: View? = null
    private var overlayTab: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayCollapsed = false
    private var overlayRightEdge = false
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragInitialX = 0
    private var dragInitialY = 0
    private var dragMoved = false
    private var manualBtn: TextView? = null
    private var manualPauseBtn: TextView? = null
    private var manualStopBtn: TextView? = null
    private var overlayClipBtn: TextView? = null
    private val manualPending = ArrayList<Pair<Sample, Boolean>>()

    private val ui = Handler(Looper.getMainLooper())
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()

    // ---- Regularização dos tempos (PTS) do vídeo -------------------------------
    // O VirtualDisplay entrega quadros no ritmo do vsync da tela (com jitter) e o
    // encoder descarta quadros de forma irregular quando a tela roda acima de 60 Hz
    // ou quando o jogo oscila. O arquivo até tem ~60 quadros/s, mas com intervalos
    // desiguais (8 ms, 25 ms, 16 ms...), e a galeria mostra isso como travadinha.
    // Aqui os quadros são encaixados numa grade fixa de 1/60 s. Só os tempos mudam
    // (no máximo ~1 quadro); nenhum quadro é removido e nenhum pixel é alterado.
    private var vT0Us = -1L
    private var vLastSlot = -1L
    private var vLastOutUs = -1L

    // ---- Diagnóstico: mede os intervalos reais entre quadros vindos do encoder ----
    private var dgLastRawUs = -1L
    private var dgFrames = 0
    private var dgLong = 0          // intervalos maiores que 1,5 quadro (> 25 ms a 60 FPS)
    private var dgMaxGapUs = 0L
    private var dgSinceUs = 0L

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
                val audioSource = intent.getIntExtra(
                    EXTRA_AUDIO_SOURCE,
                    if (intent.getBooleanExtra(EXTRA_MIC, false)) AUDIO_MIX else AUDIO_INTERNAL
                )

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
                            begin(code, data, audioSource)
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
                if (activeMode == MODE_MANUAL) {
                    toast("O modo selecionado é somente gravação manual.")
                } else if (running && isRemoteActive()) {
                    toast("Salvando clipe dos últimos ${CLIP_SECS}s…")
                    saveClip(CLIP_SECS)
                } else {
                    toast("Função bloqueada pelo servidor.")
                }
            }

            ACTION_REC -> {
                if (activeMode == MODE_CLIP) toast("O modo selecionado é somente clipe de 30 segundos.")
                else if (running && isRemoteActive()) toggleManual()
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
        runCatching { writer.shutdown() }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ início

    private fun begin(code: Int, data: Intent, audioSource: Int) {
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

        // Preferências escolhidas na tela; aplicadas ao iniciar cada sessão.
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        // Respeita o FPS escolhido na tela (padrão 60). Antes estava fixo em 60 e a opção era ignorada.
        activeFps = prefs.getInt("video_fps", 60).let { if (it == 15 || it == 30) it else 60 }
        activeVideoBitrate = prefs.getInt("video_bitrate_kbps", 16000).coerceIn(4000, 40000) * 1000
        activeAudioBitrate = prefs.getInt("audio_bitrate_kbps", 160).coerceIn(64, 256) * 1000
        activeMode = prefs.getInt("capture_mode", MODE_BOTH).coerceIn(MODE_MANUAL, MODE_BOTH)
        // Grava na resolução REAL da tela, com a mesma proporção. Esticar uma tela de
        // 720x1600 para 1080x1920 não ganha detalhe nenhum: só obriga o Android a
        // escalar (GPU) e o encoder a processar 2,5x mais pixels. Se a tela for maior
        // que 1080 no lado menor, limita em 1080 mantendo a proporção.
        // Escolha da tela inicial: 0 = nativa; 480/720/1080 = lado menor do vídeo.
        val screenShort = minOf(dm.widthPixels, dm.heightPixels)
        val chosen = prefs.getInt("video_resolution_v2", 0)
        val target = if (chosen > 0) chosen else minOf(screenShort, 1080)
        val scale = target.toFloat() / screenShort
        fun align16(v: Float) = (((v + 8f) / 16f).toInt() * 16).coerceAtLeast(16)
        val w = align16(dm.widthPixels * scale)
        val h = align16(dm.heightPixels * scale)

        // A resolução NUNCA é reduzida. Se o encoder do aparelho declara que não aguenta
        // esse tamanho no FPS pedido (caso típico: 1080p a 60 FPS no Moto G20), usa o
        // maior FPS que ele aguenta. O jogo roda igual; só o clipe sai a 30 em vez de 60,
        // liso, em vez de 60 nominais com quadros perdidos (travadas).
        val maxFps = maxAchievableFps(w, h)
        if (maxFps in 1 until activeFps) {
            val old = activeFps
            activeFps = intArrayOf(60, 30, 15).firstOrNull { it <= maxFps } ?: 15
            toast("O encoder deste celular não aguenta ${minOf(w, h)}p a $old FPS sem travar. Gravando em ${minOf(w, h)}p a $activeFps FPS.")
        }
        displayVideoBitrateKbps = activeVideoBitrate / 1000
        displayFps = activeFps
        displayResolution = minOf(w, h)

        val enc = createVideoEncoder(w, h)
        val surface = enc.createInputSurface()
        enc.start()

        display = p.createVirtualDisplay(
            "replayclip", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )

        vT0Us = -1L; vLastSlot = -1L; vLastOutUs = -1L
        dgLastRawUs = -1L; dgFrames = 0; dgLong = 0; dgMaxGapUs = 0L; dgSinceUs = 0L

        recording = true
        Thread({ videoLoop(enc, surface) }, "rc-video").start()
        Thread({ audioLoop(p, audioSource) }, "rc-audio").start()

        addOverlay()
        running = true
        val bitrateMbps = activeVideoBitrate / 1_000_000f
        toast("Gravação: ${activeBitrateModeLabel} | ${String.format(Locale.US, "%.1f", bitrateMbps)} Mbps configurados | ${activeFps} FPS")

        // Avisa se a tela está acima de 60 Hz: o corte para 60 FPS fica irregular e trava.
        @Suppress("DEPRECATION")
        val hz = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.refreshRate
        if (hz > 61f) {
            toast("Sua tela está em ${hz.toInt()} Hz. Use 60 Hz para gravar sem travar.")
        }
    }

    private fun buildVideoFormat(w: Int, h: Int, high: Boolean, bitrateMode: Int): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, activeVideoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, activeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Modo de bitrate definido pelo chamador; nesta versão, VBR.
            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            // Dicas ao codec para priorizar a taxa de quadros selecionada.
            // Se o fabricante não aceitar alguma chave, a gravação continua normalmente.
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            // Operating rate acima do FPS alvo deixa o encoder no clock máximo, com folga
            // para cenas pesadas (o valor igual ao FPS não dá margem nenhuma).
            runCatching { setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(activeFps * 2, 120)) }
            // Sem B-frames e com latência mínima: quadros saem na ordem e sem espera.
            if (Build.VERSION.SDK_INT >= 29) runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
            if (Build.VERSION.SDK_INT >= 30) runCatching { setInteger(MediaFormat.KEY_LATENCY, 1) }
            // Limite máximo de quadros solicitado ao encoder (Android 10+).
            runCatching { setInteger("max-fps-to-encoder", activeFps) }
            if (high) setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            )
            // Só repete o quadro se a tela ficar parada por 200 ms. Com 1/60 s o encoder
            // inseria quadros duplicados no meio do jogo e quebrava o ritmo (travadinhas).
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
        }

    /**
     * Maior FPS que algum encoder H.264 de hardware declara conseguir manter (de verdade,
     * não só "aceitar") na resolução w x h. Devolve 0 se o firmware não informa nada;
     * nesse caso nada é reduzido.
     */
    private fun maxAchievableFps(w: Int, h: Int): Int {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        var best = 0
        for (ci in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!ci.isEncoder || ci.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val hw = if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated && !ci.isSoftwareOnly
                     else !ci.name.startsWith("OMX.google.", ignoreCase = true) &&
                          !ci.name.startsWith("c2.android.", ignoreCase = true)
            if (!hw) continue
            val rate = runCatching {
                ci.getCapabilitiesForType(mime).videoCapabilities?.getAchievableFrameRatesFor(w, h)?.upper
            }.getOrNull() ?: continue
            best = maxOf(best, rate.toInt())
        }
        return best
    }

    /**
     * Tenta os encoders H.264 de hardware disponíveis sem confiar cegamente
     * na consulta areSizeAndRateSupported: alguns firmwares Android informam
     * incorretamente o limite de FPS, embora o encoder aceite a configuração.
     * A saída nunca é reduzida: todas as tentativas usam a resolução real da tela e 60 FPS.
     */
    private fun createVideoEncoder(w: Int, h: Int): MediaCodec {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val vbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)

        val candidates = codecList.codecInfos.filter { ci ->
            ci.isEncoder &&
                ci.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated && !ci.isSoftwareOnly
                else !ci.name.startsWith("OMX.google.", ignoreCase = true) &&
                     !ci.name.startsWith("c2.android.", ignoreCase = true)
        }.sortedByDescending { ci ->
            // Apenas ordena os candidatos; não elimina o encoder por uma
            // informação de capacidade que pode estar incorreta no firmware.
            runCatching {
                ci.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(w, h) == true
            }.getOrDefault(false)
        }

        var lastError: Exception? = null
        for (candidate in candidates) {
            var enc: MediaCodec? = null
            try {
                // Não filtra pela tabela de capacidades de VBR: há firmwares
                // que reportam essa tabela incorretamente. O configure() real
                // confirma se o modo é aceito.
                enc = MediaCodec.createByCodecName(candidate.name)
                try {
                    enc.configure(
                        buildVideoFormat(w, h, true, vbr),
                        null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                } catch (e: Exception) {
                    // Sem perfil High: recria o codec e tenta o padrão.
                    try { enc.release() } catch (_: Exception) {}
                    enc = MediaCodec.createByCodecName(candidate.name)
                    enc.configure(
                        buildVideoFormat(w, h, false, vbr),
                        null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                }

                activeBitrateModeLabel = "VBR"
                activeVideoEncoderName = enc.name
                displayBitrateMode = activeBitrateModeLabel
                displayEncoderName = activeVideoEncoderName
                displayFps = activeFps
                displayResolution = minOf(w, h)
                displayVideoBitrateKbps = activeVideoBitrate / 1000
                return enc
            } catch (e: Exception) {
                lastError = e
                runCatching { enc?.release() }
            }
        }

        throw IllegalStateException(
            "Nenhum encoder H.264 de hardware conseguiu configurar ${w}x${h} a $activeFps FPS em VBR. Nenhuma redução de qualidade foi aplicada.",
            lastError
        )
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
        val isVideoSample = q === video
        // Disco lento não pode travar a thread que esvazia o encoder.
        // Só enfileira se a gravação manual está ligada (evita uma tarefa por quadro à toa).
        if (manualOn) runCatching { writer.execute { writeManual(s, isVideoSample) } }
    }

    private fun writeManual(s: Sample, isVideo: Boolean) {
        synchronized(muxLock) {
            if (!manualActive || manualPaused || (manualMux == null && manualPfd == null)) return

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
        val adjustedPts = s.ptsUs - manualBase - manualPausedTotalUs
        if (adjustedPts < 0) return
        bi.set(0, s.data.size, adjustedPts, s.flags)
        runCatching { mux.writeSampleData(track, ByteBuffer.wrap(s.data), bi) }
    }

    /**
     * Finaliza o MP4 manual e publica-o na galeria. O MediaStore mantém o ficheiro
     * pendente enquanto o muxer escreve; só o torna visível depois de mux.stop().
     */
    private fun closeManualOutput(deleteFile: Boolean): Boolean {
        val mux = manualMux
        val pfd = manualPfd
        val uri = manualUri
        var muxStopped = false

        if (mux != null) {
            muxStopped = runCatching { mux.stop() }.isSuccess
            runCatching { mux.release() }
        }
        runCatching { pfd?.close() }

        if (uri != null) {
            if (deleteFile || mux == null || !muxStopped) {
                runCatching { contentResolver.delete(uri, null, null) }
            } else if (Build.VERSION.SDK_INT >= 29) {
                val done = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                runCatching { contentResolver.update(uri, done, null, null) }
            }
        }

        manualMux = null
        manualPfd = null
        manualUri = null
        manualVTrack = -1
        manualATrack = -1
        manualBase = -1L
        manualPending.clear()
        return mux != null && muxStopped && !deleteFile
    }

    private fun regularizeVideoPts(rawUs: Long): Long {
        val fps = activeFps.coerceAtLeast(1)
        val frameUs = 1_000_000L / fps

        // Diagnóstico (usa o tempo bruto, antes da regularização).
        if (dgLastRawUs >= 0) {
            val gap = rawUs - dgLastRawUs
            dgFrames++
            if (gap > frameUs * 3 / 2) dgLong++
            if (gap > dgMaxGapUs) dgMaxGapUs = gap
        } else {
            dgSinceUs = rawUs
        }
        dgLastRawUs = rawUs

        if (vT0Us < 0) {
            vT0Us = rawUs
            vLastSlot = 0
            vLastOutUs = rawUs
            return rawUs
        }

        val exact = (rawUs - vT0Us).toDouble() * fps / 1_000_000.0
        var slot = Math.round(exact)
        if (slot <= vLastSlot) {
            // Dois quadros no mesmo encaixe: empurra o segundo um encaixe à frente,
            // mas só se o vídeo não ficar mais de ~1 quadro adiantado em relação ao
            // tempo real (evita o vídeo "correr" caso o encoder entregue mais de 60/s).
            if (vLastSlot + 1 - exact <= 1.5) {
                slot = vLastSlot + 1
            } else {
                val out = maxOf(rawUs, vLastOutUs + 1)
                vLastOutUs = out
                return out
            }
        }
        vLastSlot = slot
        var out = vT0Us + slot * 1_000_000L / fps
        if (out <= vLastOutUs) out = vLastOutUs + 1
        vLastOutUs = out
        return out
    }

    /** Resumo dos intervalos entre quadros desde o último clipe salvo; zera os contadores. */
    private fun takeFrameStats(): String? {
        val frames = dgFrames
        if (frames < 30) return null
        val spanUs = (dgLastRawUs - dgSinceUs).coerceAtLeast(1L)
        val fps = frames * 1_000_000.0 / spanUs
        val pct = dgLong * 100.0 / frames
        val msg = String.format(
            Locale.US, "Quadros: %.1f FPS reais | %.1f%% com intervalo longo | pior intervalo %d ms",
            fps, pct, dgMaxGapUs / 1000
        )
        android.util.Log.i("ReplayClip", msg)
        dgFrames = 0; dgLong = 0; dgMaxGapUs = 0L; dgSinceUs = dgLastRawUs
        return msg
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
                    val pts = if (isVideo) regularizeVideoPts(info.presentationTimeUs)
                              else info.presentationTimeUs
                    addSample(q, Sample(bytes, pts, info.flags))
                }

                enc.releaseOutputBuffer(i, false)
            }
        }
    }

    private fun videoLoop(enc: MediaCodec, surface: Surface) {
        // Prioridade moderada para a thread que esvazia a fila do encoder de vídeo.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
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
    private fun audioLoop(p: MediaProjection, audioSource: Int) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        var sysRec: AudioRecord? = null
        var micRec: AudioRecord? = null
        var enc: MediaCodec? = null

        try {
            // O Android pode recusar 48 kHz mono em alguns firmwares.
            // Testa taxas e canais alternativos e configura o AAC com o formato aceito.
            data class CaptureFormat(val rate: Int, val channels: Int, val mask: Int)
            val formats = listOf(
                CaptureFormat(48000, 2, AudioFormat.CHANNEL_IN_STEREO),
                CaptureFormat(48000, 1, AudioFormat.CHANNEL_IN_MONO),
                CaptureFormat(44100, 2, AudioFormat.CHANNEL_IN_STEREO),
                CaptureFormat(44100, 1, AudioFormat.CHANNEL_IN_MONO),
                CaptureFormat(32000, 1, AudioFormat.CHANNEL_IN_MONO),
                CaptureFormat(16000, 1, AudioFormat.CHANNEL_IN_MONO)
            )
            var chosen: CaptureFormat? = null

            if (audioSource == AUDIO_INTERNAL || audioSource == AUDIO_MIX) {
                for (candidate in formats) {
                    var candidateRecord: AudioRecord? = null
                    try {
                        val fmt = AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(candidate.rate)
                            .setChannelMask(candidate.mask)
                            .build()
                        val minBuf = AudioRecord.getMinBufferSize(
                            candidate.rate, candidate.mask, AudioFormat.ENCODING_PCM_16BIT
                        )
                        if (minBuf <= 0) continue
                        val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build()
                        val r = AudioRecord.Builder()
                            .setAudioFormat(fmt)
                            .setBufferSizeInBytes(max(minBuf * 4, 8192))
                            .setAudioPlaybackCaptureConfig(cfg)
                            .build()
                        candidateRecord = r
                        if (r.state == AudioRecord.STATE_INITIALIZED) {
                            r.startRecording()
                            if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                sysRec = r
                                chosen = candidate
                                break
                            }
                        }
                        runCatching { r.release() }
                    } catch (_: Exception) {
                        runCatching { candidateRecord?.release() }
                    }
                }
            }

            if (audioSource == AUDIO_MIC || audioSource == AUDIO_MIX) {
                val micFormats = if (chosen != null) listOf(chosen!!) else formats
                val sources = intArrayOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC
                )
                micLoop@ for (candidate in micFormats) {
                    val fmt = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(candidate.rate)
                        .setChannelMask(candidate.mask)
                        .build()
                    val minBuf = AudioRecord.getMinBufferSize(
                        candidate.rate, candidate.mask, AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minBuf <= 0) continue
                    for (source in sources) {
                        var r: AudioRecord? = null
                        try {
                            r = AudioRecord.Builder()
                                .setAudioSource(source)
                                .setAudioFormat(fmt)
                                .setBufferSizeInBytes(max(minBuf * 4, 8192))
                                .build()
                            if (r.state == AudioRecord.STATE_INITIALIZED) {
                                r.startRecording()
                                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                    micRec = r
                                    if (chosen == null) chosen = candidate
                                    break@micLoop
                                }
                            }
                            runCatching { r.release() }
                        } catch (_: Exception) {
                            runCatching { r?.release() }
                        }
                    }
                }
            }

            val s = sysRec
            val m = micRec
            val capture = chosen
            if (capture == null || (s == null && m == null)) {
                ui.post {
                    toast(
                        if (audioSource == AUDIO_INTERNAL || audioSource == AUDIO_MIX)
                            "O Android bloqueou a captura de áudio deste aplicativo/jogo. O vídeo continuará gravando."
                        else
                            "Não foi possível iniciar o microfone. O vídeo continuará gravando."
                    )
                }
                return
            }

            val channels = capture.channels
            val af = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, capture.rate, channels
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, activeAudioBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
            }
            val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            e.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            e.start()
            enc = e

            val sampleCapacity = 2048 * channels
            val a = ShortArray(sampleCapacity)
            val b = ShortArray(sampleCapacity)
            val info = MediaCodec.BufferInfo()
            val audioStartPtsUs = System.nanoTime() / 1000L
            var audioFramesCaptured = 0L

            while (recording) {
                val n = if (s != null) {
                    s.read(a, 0, a.size, AudioRecord.READ_NON_BLOCKING)
                } else {
                    m!!.read(a, 0, a.size, AudioRecord.READ_NON_BLOCKING)
                }
                if (n < 0) {
                    if (!recording) break
                    drain(e, info, audio, false, 0)
                    Thread.sleep(5)
                    continue
                }
                if (n == 0) {
                    drain(e, info, audio, false, 0)
                    Thread.sleep(2)
                    continue
                }

                if (s != null && m != null) {
                    val k = m.read(b, 0, minOf(n, b.size), AudioRecord.READ_NON_BLOCKING)
                        .coerceAtLeast(0)
                    for (i in 0 until n) {
                        val mic = if (i < k) (b[i] * MIC_GAIN).toInt() else 0
                        a[i] = (a[i] + mic).coerceIn(-32768, 32767).toShort()
                    }
                } else if (s == null) {
                    for (i in 0 until n) {
                        a[i] = (a[i] * MIC_GAIN).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }

                val frames = n / channels
                val pts = audioStartPtsUs + audioFramesCaptured * 1_000_000L / capture.rate
                audioFramesCaptured += frames.toLong()
                val idx = e.dequeueInputBuffer(10000)
                if (idx >= 0) {
                    val ib = e.getInputBuffer(idx)
                    if (ib != null && ib.capacity() >= n * 2) {
                        ib.clear()
                        ib.order(ByteOrder.LITTLE_ENDIAN)
                        ib.asShortBuffer().put(a, 0, n)
                        e.queueInputBuffer(idx, 0, n * 2, pts, 0)
                    } else {
                        e.queueInputBuffer(idx, 0, 0, pts, 0)
                    }
                }
                drain(e, info, audio, false, 0)
            }
        } catch (ex: Exception) {
            ui.post { toast("Áudio indisponível; o vídeo continuará gravando. " + (ex.message ?: "")) }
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
        // Salvar o clipe não pode competir com o jogo nem com o encoder por CPU.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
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

            val name = "ReplayClip_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReplayClip")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }

            val resolver = contentResolver
            uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Não consegui criar o arquivo")

            val pfd = resolver.openFileDescriptor(uri, "w")
                ?: throw IOException("Não consegui abrir o arquivo")
            var mux: MediaMuxer? = null
            var muxStarted = false
            var muxStopped = false
            try {
                mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val vTrack = if (vl.isNotEmpty()) mux.addTrack(vf) else -1
                val aTrack = if (al.isNotEmpty() && af != null) mux.addTrack(af) else -1
                if (vTrack < 0) throw IOException("O clipe não contém faixa de vídeo")
                mux.start()
                muxStarted = true

                val samples = ArrayList<Pair<Sample, Int>>(vl.size + al.size)
                for (sm in vl) samples.add(sm to vTrack)
                if (aTrack >= 0) for (sm in al) samples.add(sm to aTrack)
                samples.sortWith(compareBy<Pair<Sample, Int>> { it.first.ptsUs }.thenBy { it.second })

                val bi = MediaCodec.BufferInfo()
                for ((sm, track) in samples) {
                    val pts = sm.ptsUs - base
                    if (pts < 0L) continue
                    bi.set(0, sm.data.size, pts, sm.flags)
                    mux.writeSampleData(track, ByteBuffer.wrap(sm.data), bi)
                }
                mux.stop()
                muxStopped = true
            } finally {
                if (!muxStopped && muxStarted) runCatching { mux?.stop() }
                runCatching { mux?.release() }
                runCatching { pfd.close() }
            }

            if (Build.VERSION.SDK_INT >= 29) {
                val published = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                if (resolver.update(uri, published, null, null) <= 0) {
                    throw IOException("O vídeo foi criado, mas não consegui publicá-lo na galeria")
                }
            }

            val stats = takeFrameStats()
            ui.post { toast(if (stats != null) "Clipe de ${secs}s salvo em Filmes/ReplayClip! 🎬\n$stats" else "Clipe de ${secs}s salvo em Filmes/ReplayClip! 🎬") }
        } catch (e: Exception) {
            uri?.let { runCatching { contentResolver.delete(it, null, null) } }
            ui.post { toast("Erro ao salvar: ${e.message}") }
        }
    }

    // ------------------------------------------------------------ gravação manual

    private fun toggleManual() {
        if (manualActive) {
            stopManual()
        } else {
            startManual()
        }
    }

    private fun startManual() {
        synchronized(muxLock) {
            if (manualActive) return
            try {
                val name = "Manual_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.mp4"
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    if (Build.VERSION.SDK_INT >= 29) {
                        put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ReplayClip")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Não criou arquivo")
                val pfd = contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("Não abriu arquivo")

                manualUri = uri
                manualPfd = pfd
                manualMux = null
                manualVTrack = -1
                manualATrack = -1
                manualBase = -1L
                manualPending.clear()
                manualActive = true
                manualPaused = false
                manualPauseStartedUs = 0L
                manualPausedTotalUs = 0L
                manualOn = true
                manualStartMs = SystemClock.elapsedRealtime()

                ui.post {
                    toast("Gravação manual ligada 🔴")
                    updateOverlay()
                }
            } catch (e: Exception) {
                runCatching { manualPfd?.close() }
                manualPfd = null
                manualUri = null
                manualMux = null
                manualActive = false
                manualPaused = false
                manualPauseStartedUs = 0L
                manualPausedTotalUs = 0L
                manualOn = false
                ui.post { toast("Erro ao iniciar: ${e.message}") }
            }
        }
    }

    private fun toggleManualPause() {
        synchronized(muxLock) {
            if (!manualActive) return
            if (!manualPaused) {
                manualPaused = true
                manualOn = false
                manualPauseStartedUs = System.nanoTime() / 1000L
                toast("Gravação pausada ⏸️")
            } else {
                val nowUs = System.nanoTime() / 1000L
                if (manualPauseStartedUs > 0L) {
                    manualPausedTotalUs += (nowUs - manualPauseStartedUs).coerceAtLeast(0L)
                }
                manualPauseStartedUs = 0L
                manualPaused = false
                manualOn = true
                toast("Gravação continuando 🔴")
            }
            updateOverlay()
        }
    }

    private fun stopManual() {
        synchronized(muxLock) {
            if (!manualActive) return
            // Para de aceitar novos samples, mas deixa os já enfileirados terminarem.
            manualOn = false
            manualPaused = false
            manualPauseStartedUs = 0L

            runCatching {
                writer.execute {
                    val saved = synchronized(muxLock) {
                        val result = closeManualOutput(deleteFile = false)
                        manualActive = false
                        manualOn = false
                        manualPaused = false
                        manualPauseStartedUs = 0L
                        manualPausedTotalUs = 0L
                        result
                    }
                    ui.post {
                        toast(if (saved) "Gravação manual salva em Filmes/ReplayClip 🎬"
                              else "Gravação muito curta: nenhum vídeo foi salvo.")
                        updateOverlay()
                    }
                }
            }.onFailure {
                val saved = closeManualOutput(deleteFile = false)
                manualActive = false
                manualOn = false
                manualPaused = false
                manualPauseStartedUs = 0L
                manualPausedTotalUs = 0L
                ui.post {
                    toast(if (saved) "Gravação manual salva em Filmes/ReplayClip 🎬"
                          else "Gravação muito curta: nenhum vídeo foi salvo.")
                    updateOverlay()
                }
            }
        }
    }

    // ------------------------------------------------------------------ overlay

    private fun addOverlay() {
        if (overlay != null) return
        // A permissão de sobreposição é separada das permissões do gravador.
        // Nunca deixe a falta dela derrubar a sessão de captura.
        if (!Settings.canDrawOverlays(this)) {
            toast("Permita a bolinha flutuante nas configurações do Android.")
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 16
            y = 120
        }

        val box = LinearLayout(this).apply {
            // REC/PAUSAR/PARAR ficam na primeira linha; CLIPAR na segunda.
            orientation = LinearLayout.VERTICAL
            setPadding(12, 10, 12, 10)
            background = GradientDrawable().apply {
                setColor(Color.argb(180, 0, 0, 0))
                cornerRadius = 24f
            }
        }

        val firstRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        manualBtn = TextView(this).apply {
            text = "● REC"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(8, 4, 8, 4)
        }

        manualPauseBtn = TextView(this).apply {
            text = "⏸ PAUSAR"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(8, 4, 8, 4)
            visibility = View.GONE
        }

        manualStopBtn = TextView(this).apply {
            text = "■ PARAR"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(8, 4, 8, 4)
            visibility = View.GONE
        }

        overlayClipBtn = TextView(this).apply {
            text = "CLIPAR 30 SEGUNDOS"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(8, 4, 8, 4)
        }

        if (activeMode != MODE_CLIP) {
            firstRow.addView(manualBtn)
            firstRow.addView(manualPauseBtn)
            firstRow.addView(manualStopBtn)
            box.addView(firstRow)
        }
        if (activeMode != MODE_MANUAL) box.addView(overlayClipBtn)
        overlay = box
        overlayParams = params
        try {
            wm.addView(box, params)
        } catch (e: Exception) {
            // Uma falha de overlay não pode cancelar a gravação de vídeo.
            overlay = null
            overlayParams = null
            toast("Não consegui mostrar a bolinha. Confira a permissão de sobreposição.")
            return
        }

        // Arraste qualquer parte dos controles para mudar a barra de posição.
        val dragTouchListener = View.OnTouchListener { touchedView, event ->
            val lp = overlayParams ?: return@OnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    dragInitialX = lp.x
                    dragInitialY = lp.y
                    dragMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - dragStartX).toInt()
                    val dy = (event.rawY - dragStartY).toInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) {
                        dragMoved = true
                    }
                    if (dragMoved) {
                        // Permite arrastar livremente, inclusive parcialmente ou totalmente
                        // para fora da tela, sem prender o controle nas bordas.
                        lp.x = dragInitialX + dx
                        lp.y = dragInitialY + dy
                        runCatching { wm.updateViewLayout(box, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragMoved) {
                        // Mantém a posição exata escolhida pelo usuário.
                        runCatching { wm.updateViewLayout(box, lp) }
                    } else if (touchedView !== box) {
                        touchedView.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        box.setOnTouchListener(dragTouchListener)
        manualBtn?.setOnTouchListener(dragTouchListener)
        manualPauseBtn?.setOnTouchListener(dragTouchListener)
        manualStopBtn?.setOnTouchListener(dragTouchListener)
        overlayClipBtn?.setOnTouchListener(dragTouchListener)

        manualBtn?.setOnClickListener {
            if (activeMode != MODE_CLIP && running && isRemoteActive()) toggleManual()
            else toast("Função bloqueada pelo servidor.")
        }
        manualPauseBtn?.setOnClickListener {
            if (running && isRemoteActive()) toggleManualPause()
            else toast("Função bloqueada pelo servidor.")
        }
        manualStopBtn?.setOnClickListener {
            if (running && isRemoteActive()) stopManual()
            else toast("Função bloqueada pelo servidor.")
        }
        overlayClipBtn?.setOnClickListener {
            if (activeMode != MODE_MANUAL && running && isRemoteActive()) saveClip(CLIP_SECS)
            else toast("Função bloqueada pelo servidor.")
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // Recolhe a barra na lateral, deixando uma pequena aba para reabrir.
    private fun collapseOverlay() {
        if (overlayCollapsed || overlay == null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val lp = overlayParams ?: return
        val tab = TextView(this).apply {
            text = if (overlayRightEdge) "‹" else "›"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, 8, 0, 8)
            background = GradientDrawable().apply {
                setColor(Color.argb(210, 0, 0, 0))
                cornerRadius = 18f
            }
            setOnClickListener { expandOverlay() }
        }
        runCatching { wm.removeView(overlay) }
        lp.width = dp(22)
        lp.height = dp(68)
        lp.x = if (overlayRightEdge) {
            (resources.displayMetrics.widthPixels - lp.width).coerceAtLeast(0)
        } else {
            0
        }
        overlayTab = tab
        overlayCollapsed = true
        runCatching { wm.addView(tab, lp) }
    }

    private fun expandOverlay() {
        if (!overlayCollapsed || overlay == null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val lp = overlayParams ?: return
        runCatching { overlayTab?.let { wm.removeView(it) } }
        lp.width = WindowManager.LayoutParams.WRAP_CONTENT
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        lp.x = if (overlayRightEdge) {
            (resources.displayMetrics.widthPixels - dp(190)).coerceAtLeast(0)
        } else {
            0
        }
        overlayCollapsed = false
        overlayTab = null
        runCatching { overlay?.let { wm.addView(it, lp) } }
    }

    private fun updateOverlay() {
        ui.post {
            // Antes de iniciar, mostra somente REC. Durante a gravação,
            // REC é substituído por PAUSAR/CONTINUAR e PARAR na mesma linha.
            manualBtn?.text = "● REC"
            manualBtn?.visibility = if (activeMode == MODE_CLIP || manualActive) View.GONE else View.VISIBLE
            manualPauseBtn?.visibility = if (activeMode != MODE_CLIP && manualActive) View.VISIBLE else View.GONE
            manualStopBtn?.visibility = if (activeMode != MODE_CLIP && manualActive) View.VISIBLE else View.GONE
            overlayClipBtn?.visibility = if (activeMode == MODE_MANUAL) View.GONE else View.VISIBLE
            manualPauseBtn?.text = if (manualPaused) "▶ CONTINUAR" else "⏸ PAUSAR"
            val enabled = isRemoteActive()
            manualBtn?.alpha = if (enabled) 1f else 0.4f
            manualPauseBtn?.alpha = if (enabled) 1f else 0.4f
            manualStopBtn?.alpha = if (enabled) 1f else 0.4f
            overlayClipBtn?.alpha = if (enabled) 1f else 0.4f
        }
    }

    private fun removeOverlay() {
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            overlay?.let { wm.removeView(it) }
            overlayTab?.let { wm.removeView(it) }
        }
        overlay = null
        overlayTab = null
        overlayParams = null
        overlayCollapsed = false
        manualBtn = null
        manualPauseBtn = null
        manualStopBtn = null
        overlayClipBtn = null
    }

    // ------------------------------------------------------------------ notificação

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "ReplayClip", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NotificationManager::class.java)).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getService(
            this, 0, Intent(this, RecorderService::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL)
        else
            @Suppress("DEPRECATION")
            Notification.Builder(this)

        return builder
            .setContentTitle("Cold Clipador")
            .setContentText("Gravando com as configurações selecionadas…")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun isRemoteActive(): Boolean {
        return SupabaseControl.currentStatus.equals("active", ignoreCase = true)
    }

    private fun toast(msg: String) {
        ui.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun failed(msg: String) {
        ui.post { toast(msg) }
        stopAll()
    }

    private fun stopAll(saveManual: Boolean = true) {
        recording = false
        running = false

        runCatching {
            if (saveManual) stopManual() else {
                manualActive = false
                manualPaused = false
                manualOn = false
                closeManualOutput(deleteFile = true)
            }
        }
        removeOverlay()
        runCatching { projection?.stop() }
        projection = null
        runCatching { display?.release() }
        display = null
        synchronized(lock) {
            video.clear()
            audio.clear()
            videoFormat = null
            audioFormat = null
        }
        checkingMaintenance = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }
}
