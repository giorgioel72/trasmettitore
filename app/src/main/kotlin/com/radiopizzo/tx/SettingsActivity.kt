package com.radiopizzo.tx

import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("tx_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val editHost = findViewById<EditText>(R.id.editHost)
        val editPort = findViewById<EditText>(R.id.editPort)
        val editMount = findViewById<EditText>(R.id.editMount)
        val editPassword = findViewById<EditText>(R.id.editPassword)
        val checkTls = findViewById<CheckBox>(R.id.checkTls)
        val checkLoop = findViewById<CheckBox>(R.id.checkLoopPlaylist)

        editHost.setText(prefs.getString("host", "") ?: "")
        editPort.setText(prefs.getInt("port", 8000).toString())
        editMount.setText(prefs.getString("mount", "/live") ?: "/live")
        editPassword.setText(prefs.getString("password", "") ?: "")
        checkTls.isChecked = prefs.getBoolean("tls", false)
        checkLoop.isChecked = prefs.getBoolean("loop_playlist", false)

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            val port = editPort.text.toString().toIntOrNull() ?: 8000
            prefs.edit()
                .putString("host", editHost.text.toString().trim())
                .putInt("port", port)
                .putString("mount", editMount.text.toString().trim())
                .putString("password", editPassword.text.toString())
                .putBoolean("tls", checkTls.isChecked)
                .putBoolean("loop_playlist", checkLoop.isChecked)
                .apply()

            Toast.makeText(this, "Impostazioni salvate", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
