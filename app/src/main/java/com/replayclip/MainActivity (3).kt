package com.replayclip

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var encoderStatus: TextView
    private lateinit var startBtn: Button
    private lateinit var clipBtn: Button
    private lateinit var manualBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var fpsSpinner: Spinner
    private lateinit var resolutionSpinner: Spinner
    private lateinit var videoBitrateSpinner: Spinner
    private lateinit var audioBitrateSpinner: Spinner
    private lateinit var audioSourceSpinner: Spinner
    private lateinit var modeSpinner: Spinner

    private val fpsValues = intArrayOf(15, 30, 60)
    // 0 = resolução nativa da tela (padrão); os demais são o lado menor do vídeo.
    private val resolutionValues = intArrayOf(0, 480, 720, 1080)
    private val videoBitrateValues = intArrayOf(2000, 4000, 6000, 8000, 10000, 12000, 16000, 20000, 25000)
    private val audioBitrateValues = intArrayOf(64, 96, 128, 160, 192, 256)
    private val modeValues = intArrayOf(RecorderService.MODE_MANUAL, RecorderService.MODE_CLIP, RecorderService.MODE_BOTH)
    private val audioSourceValues = intArrayOf(
        RecorderService.AUDIO_INTERNAL,
        RecorderService.AUDIO_MIC,
        RecorderService.AUDIO_MIX
    )

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val monitorIntent = Intent(this, ControlMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(monitorIntent)
        else startService(monitorIntent)

        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(32), dp(20), dp(20))
        }

        root.addView(TextView(this).apply {
            text = "Cold Clipador"
            textSize = 26f
        })
        status = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(status)

        encoderStatus = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(encoderStatus)

        addSection(root, "FPS do vídeo (em 1080p, 30 FPS é o mais liso)")
        fpsSpinner = addSpinner(root, listOf("15 FPS", "30 FPS", "60 FPS"), when (prefs.getInt("video_fps", 60)) {
            15 -> 0; 30 -> 1; else -> 2
        }) { pos -> prefs.edit().putInt("video_fps", fpsValues[pos]).apply() }

        addSection(root, "Resolução")
        resolutionSpinner = addSpinner(
            root,
            listOf("Nativa da tela (recomendado)", "480p", "720p", "1080p"),
            resolutionValues.indexOf(prefs.getInt("video_resolution_v2", 0)).coerceAtLeast(0)
        ) { pos -> prefs.edit().putInt("video_resolution_v2", resolutionValues[pos]).apply() }

        addSection(root, "Bitrate do vídeo")
        videoBitrateSpinner = addSpinner(root,
            videoBitrateValues.map { "%,d Kbps (%d Mbps)".format(java.util.Locale("pt", "BR"), it, it / 1000) },
            videoBitrateValues.indexOf(prefs.getInt("video_bitrate_kbps", 16000)).let { if (it < 0) videoBitrateValues.indexOf(16000) else it }
        ) { pos -> prefs.edit().putInt("video_bitrate_kbps", videoBitrateValues[pos]).apply() }

        addSection(root, "Bitrate do áudio")
        val savedAudioRate = audioBitrateValues.indexOf(prefs.getInt("audio_bitrate_kbps", 160)).let { if (it < 0) 3 else it }
        audioBitrateSpinner = addSpinner(root, audioBitrateValues.map { "$it Kbps" }, savedAudioRate) { pos ->
            prefs.edit().putInt("audio_bitrate_kbps", audioBitrateValues[pos]).apply()
        }

        addSection(root, "Fonte de áudio")
        val savedSource = audioSourceValues.indexOf(prefs.getInt("audio_source", RecorderService.AUDIO_INTERNAL)).let { if (it < 0) 0 else it }
        audioSourceSpinner = addSpinner(root,
            listOf("Áudio interno", "Microfone", "Áudio interno + microfone"), savedSource
        ) { pos -> prefs.edit().putInt("audio_source", audioSourceValues[pos]).apply() }

        addSection(root, "Modo de gravação")
        val savedMode = modeValues.indexOf(prefs.getInt("capture_mode", RecorderService.MODE_BOTH)).let { if (it < 0) 2 else it }
        modeSpinner = addSpinner(root, listOf("Gravar manual", "Clipar os últimos 30 segundos", "Os dois juntos"), savedMode) { pos ->
            prefs.edit().putInt("capture_mode", modeValues[pos]).apply()
        }

        root.addView(TextView(this).apply {
            text = "AVISO: Antes de modificar alguma configuração, clique em Parar tudo. Depois modifique. Depois que modificar, clique em Começar a gravar para aplicar as alterações."
            textSize = 13f
            setPadding(0, dp(12), 0, dp(8))
        })

        startBtn = button("Começar a gravar") { onStartClick() }
        clipBtn = button("Clipar os últimos ${RecorderService.CLIP_SECS} segundos") { send(RecorderService.ACTION_SAVE) }
        manualBtn = button("● GRAVAR MANUAL (sem limite)") { send(RecorderService.ACTION_REC) }
        stopBtn = button("Parar tudo") { send(RecorderService.ACTION_STOP) }
        root.addView(startBtn)
        root.addView(clipBtn)
        root.addView(manualBtn)
        root.addView(stopBtn)
        root.addView(button("Permitir bolinha flutuante") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        root.addView(TextView(this).apply {
            text = "Os vídeos ficam em Filmes/ReplayClip.\nAs opções são aplicadas ao iniciar uma nova gravação."
            textSize = 13f
            gravity = Gravity.START
            setPadding(0, dp(16), 0, 0)
        })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        val need = missingPerms()
        if (need.isNotEmpty()) requestPermissions(need, 1)
    }

    override fun onResume() { super.onResume(); ui.removeCallbacks(ticker); ui.post(ticker) }
    override fun onPause() { ui.removeCallbacks(ticker); super.onPause() }

    private fun addSection(root: LinearLayout, title: String) {
        root.addView(TextView(this).apply { text = title; textSize = 15f; setPadding(0, dp(10), 0, dp(2)) })
    }

    private fun addSpinner(root: LinearLayout, items: List<String>, selected: Int, onSelected: (Int) -> Unit): Spinner {
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(selected, false)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = onSelected(position)
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        root.addView(spinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return spinner
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun refresh() {
        val run = RecorderService.running
        val remote = SupabaseControl.currentStatus
        val allowed = remote.equals("active", ignoreCase = true)
        status.text = when {
            !allowed && remote == null -> "Verificando autorização do servidor… Todas as funções estão bloqueadas."
            !allowed -> "INACTIVE: todas as gravações e clipes estão bloqueados."
            run -> "ACTIVE: gravação liberada. O clipe dos últimos ${RecorderService.CLIP_SECS}s está pronto."
            else -> "ACTIVE: liberado pelo servidor. Pronto para gravar."
        }

        encoderStatus.text = """Encoder: ${RecorderService.displayEncoderName}
Modo de bitrate: ${RecorderService.displayBitrateMode}
Bitrate configurado: ${RecorderService.displayVideoBitrateKbps} Kbps (${"%.1f".format(RecorderService.displayVideoBitrateKbps / 1000f)} Mbps)
FPS: ${RecorderService.displayFps}
Resolução: ${RecorderService.displayResolution}p"""

        startBtn.isEnabled = !run && allowed
        clipBtn.isEnabled = run && allowed
        manualBtn.isEnabled = run && allowed
        stopBtn.isEnabled = run
        val settingsEnabled = !run
        fpsSpinner.isEnabled = settingsEnabled
        resolutionSpinner.isEnabled = settingsEnabled
        videoBitrateSpinner.isEnabled = settingsEnabled
        audioBitrateSpinner.isEnabled = settingsEnabled
        audioSourceSpinner.isEnabled = settingsEnabled
        modeSpinner.isEnabled = settingsEnabled
        val mode = getSharedPreferences("prefs", MODE_PRIVATE).getInt("capture_mode", RecorderService.MODE_BOTH)
        clipBtn.visibility = if (mode == RecorderService.MODE_MANUAL) View.GONE else View.VISIBLE
        manualBtn.visibility = if (mode == RecorderService.MODE_CLIP) View.GONE else View.VISIBLE
        manualBtn.text = if (RecorderService.manualOn) {
            val seconds = (SystemClock.elapsedRealtime() - RecorderService.manualStart) / 1000
            "■ PARAR E SALVAR (%d:%02d)".format(seconds / 60, seconds % 60)
        } else "● GRAVAR MANUAL (sem limite)"
    }

    private fun missingPerms(): Array<String> {
        val list = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) list.add(Manifest.permission.POST_NOTIFICATIONS)
        return list.toTypedArray()
    }

    private fun onStartClick() {
        // Sem essa permissão, addOverlay podia lançar SecurityException e
        // interromper toda a inicialização do gravador. Peça antes de capturar.
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Ative 'Permitir sobreposição' para usar a bolinha flutuante e depois toque em Começar a gravar.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val need = missingPerms()
        if (need.isNotEmpty()) { requestPermissions(need, 2); return }
        askCapture()
    }

    private fun askCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), 100)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 2) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askCapture()
            else Toast.makeText(this, "Preciso da permissão de áudio para gravar.", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100) {
            if (resultCode == RESULT_OK && data != null) {
                val source = getSharedPreferences("prefs", MODE_PRIVATE).getInt("audio_source", RecorderService.AUDIO_INTERNAL)
                val intent = Intent(this, RecorderService::class.java)
                    .setAction(RecorderService.ACTION_START)
                    .putExtra(RecorderService.EXTRA_CODE, resultCode)
                    .putExtra(RecorderService.EXTRA_DATA, data)
                    .putExtra(RecorderService.EXTRA_AUDIO_SOURCE, source)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
                moveTaskToBack(true)
            } else Toast.makeText(this, "Captura de tela não autorizada.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun send(action: String) {
        val intent = Intent(this, RecorderService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && action == RecorderService.ACTION_START) startForegroundService(intent)
        else startService(intent)
    }
}
