package com.phoneremote.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class ShareActivity : AppCompatActivity() {

    private lateinit var txtId: TextView
    private lateinit var txtPin: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtA11y: TextView
    private lateinit var txtLog: TextView
    private lateinit var btnStart: Button

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, ShareService::class.java)
                .setAction(ShareService.ACTION_START)
                .putExtra(ShareService.EXTRA_DATA, data)
            ContextCompat.startForegroundService(this, i)
            txtStatus.text = "Starting…"
        } else {
            Toast.makeText(this, "Sharing was not allowed.", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { askConsent() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share)
        txtId = findViewById(R.id.txtId)
        txtPin = findViewById(R.id.txtPin)
        txtStatus = findViewById(R.id.txtStatus)
        txtA11y = findViewById(R.id.txtA11y)
        txtLog = findViewById(R.id.txtLog)
        btnStart = findViewById(R.id.btnStart)

        txtId.text = Prefs.pretty(Prefs.myId(this))

        btnStart.setOnClickListener {
            if (ShareService.running) {
                startService(Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP))
            } else {
                start()
            }
        }
        findViewById<Button>(R.id.btnA11y).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnAppInfo).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    override fun onResume() {
        super.onResume()
        ShareService.uiListener = { refresh() }
        refresh()
    }

    override fun onPause() {
        ShareService.uiListener = null
        super.onPause()
    }

    private fun refresh() {
        txtLog.text = ShareService.log.toString().ifBlank { "—" }
        val a11y = ControlService.isEnabled(this)
        txtA11y.text = if (a11y) {
            "✅ Remote control is ON — the other phone can tap and type here."
        } else {
            "⚠️ Remote control is OFF — the other phone can only watch this screen."
        }
        if (ShareService.running) {
            btnStart.text = "Stop sharing"
            txtPin.text = ShareService.pin
            txtStatus.text = ShareService.status
        } else {
            btnStart.text = "Start sharing"
            txtPin.text = "— — — —"
            txtStatus.text = ShareService.status.ifBlank {
                "Tap Start sharing, then tap Start on the screen-sharing prompt."
            }
        }
    }

    private fun start() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            askConsent()
        }
    }

    private fun askConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // Share the whole screen (not a single app), so the controller can move between apps.
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        try {
            consent.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Screen sharing isn't available: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
