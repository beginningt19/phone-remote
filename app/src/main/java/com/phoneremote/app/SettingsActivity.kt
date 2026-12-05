package com.phoneremote.app

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val server = findViewById<EditText>(R.id.inputServer)
        val url = findViewById<EditText>(R.id.inputTurnUrl)
        val user = findViewById<EditText>(R.id.inputTurnUser)
        val pass = findViewById<EditText>(R.id.inputTurnPass)

        val currentServer = Prefs.server(this)
        server.setText(if (currentServer == Prefs.DEFAULT_SERVER) "" else currentServer)
        url.setText(Prefs.turnUrl(this))
        user.setText(Prefs.turnUser(this))
        pass.setText(Prefs.turnPass(this))

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            Prefs.saveConnection(
                this,
                server.text.toString(),
                url.text.toString(),
                user.text.toString(),
                pass.text.toString(),
            )
            Toast.makeText(this, "Saved. Applies to the next connection.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
