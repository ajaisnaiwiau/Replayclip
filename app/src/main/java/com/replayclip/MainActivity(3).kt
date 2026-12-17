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
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var startBtn: Button
    private lateinit var clipBtn: Button
    private lateinit var manualBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var micBox: CheckBox

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Mantém o monitoramento remoto ativo mesmo quando não há gravação.
        val monitorIntent = Intent(this, ControlMonitorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(monitorIntent)
        } else {
            startService(monitorIntent)
        }

        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(20))
        }

        root.addView(TextView(this).apply {
            text = "Cold Clipador"
            textSize = 26f
        })
        status = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(8), 0, dp(16))
        }
        root.addView(status)

        micBox = CheckBox(this).apply {
            text = "Gravar também o microfone"
            isChecked = prefs.getBoolean("mic", false)
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean("mic", v).apply() }
        }
        root.addView(micBox)

        startBtn = button("Começar a gravar") { onStartClick() }
        clipBtn = button("Salvar clipe (últimos ${RecorderService.CLIP_SECS}s)") {
            send(RecorderService.ACTION_SAVE)
        }
        manualBtn = button("● GRAVAR MANUAL (sem limite)") { send(RecorderService.ACTION_REC) }
        stopBtn = button("Parar tudo") { send(RecorderService.ACTION_STOP) }
        root.addView(startBtn)
        root.addView(clipBtn)
        root.addView(manualBtn)
        root.addView(stopBtn)
        root.addView(button("Permitir bolinha flutuante") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })

        root.addView(TextView(this).apply {
            text = "Os vídeos ficam em Filmes/ReplayClip.\n" +
                "Vídeo: 24 FPS, 6 Mbps."
            textSize = 13f
            gravity = Gravity.START
            setPadding(0, dp(20), 0, 0)
        })
        setContentView(root)

        val need = missingPerms()
        if (need.isNotEmpty()) requestPermissions(need, 1)
    }

    override fun onResume() {
        super.onResume()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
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
        startBtn.isEnabled = !run && allowed
        clipBtn.isEnabled = run && allowed
        manualBtn.isEnabled = run && allowed
        // O botão Parar continua disponível como controle de segurança.
        stopBtn.isEnabled = run
        micBox.isEnabled = allowed && !run
        manualBtn.text = if (RecorderService.manualOn) {
            val s = (SystemClock.elapsedRealtime() - RecorderService.manualStart) / 1000
            "■ PARAR E SALVAR (%d:%02d)".format(s / 60, s % 60)
        } else {
            "● GRAVAR MANUAL (sem limite)"
        }
    }

    private fun missingPerms(): Array<String> {
        val list = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun onStartClick() {
        val need = missingPerms()
        if (need.isNotEmpty()) {
            requestPermissions(need, 2)
            return
        }
        askCapture()
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 100)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 2) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                askCapture()
            } else {
                Toast.makeText(this, "Preciso da permissão de áudio para gravar.", Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, RecorderService::class.java)
                    .setAction(RecorderService.ACTION_START)
                    .putExtra(RecorderService.EXTRA_CODE, resultCode)
                    .putExtra(RecorderService.EXTRA_DATA, data)
                    .putExtra(RecorderService.EXTRA_MIC, micBox.isChecked)
                startForegroundService(i)
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Captura de tela não autorizada.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun send(action: String) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
    }
}
