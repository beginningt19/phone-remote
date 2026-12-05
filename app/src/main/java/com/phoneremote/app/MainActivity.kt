package com.phoneremote.app

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<android.view.View>(R.id.cardShare).setOnClickListener {
            startActivity(Intent(this, ShareActivity::class.java))
        }
        findViewById<android.view.View>(R.id.cardControl).setOnClickListener {
            startActivity(Intent(this, ViewerActivity::class.java))
        }
        findViewById<android.view.View>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<TextView>(R.id.txtVersion).text =
            "Version ${BuildConfig.VERSION_NAME} · This phone's ID: ${Prefs.pretty(Prefs.myId(this))}"
    }
}
