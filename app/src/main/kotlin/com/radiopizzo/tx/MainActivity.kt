package com.radiopizzo.tx

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private data class StorePreset(
        val label: String,
        val host: String,
        val port: Int,
        val mount: String,
        val tls: Boolean
    )

    private val presets = listOf(
        StorePreset("Personalizzato", "", 8000, "/live", false),
        StorePreset("Punto Vendita 1 - Pizzo", "stream.radiopizzo.it", 443, "/store1", true),
        StorePreset("Punto Vendita 2 - Castello", "stream.radiopizzo.it", 443, "/store2", true),
        StorePreset("Diretta Esterna (TCP)", "192.168.1.10", 8000, "/field", false)
    )

    private lateinit var spinnerPresets: Spinner
    private lateinit var editHost: EditText
    private lateinit var editPort: EditText
    private lateinit var editMount: EditText
    private lateinit var editPassword: EditText
    private lateinit var checkTls: CheckBox
    private lateinit var radioMic: RadioButton
    private lateinit var radioFile: RadioButton
    private lateinit var textTrackName: TextView
    private lateinit var textStatus: TextView

    private var selectedTrackUri: String? = null
    private val prefs by lazy { getSharedPreferences("tx_prefs", Context.MODE_PRIVATE) }

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {}

            selectedTrackUri = uri.toString()
            textTrackName.text = queryDisplayName(uri) ?: uri.lastPathSegment ?: "Brano selezionato"
            radioFile.isChecked = true
            saveConfig()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val mode = currentSourceMode()
        val micOk = mode == AudioSourceMode.FILE || grants[Manifest.permission.RECORD_AUDIO] == true
        if (micOk) {
            launchService()
        } else {
            textStatus.text = "Stato: Permesso microfono negato"
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(LiveBroadcastService.EXTRA_STATUS) ?: return
            textStatus.text = "Stato: $status"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        spinnerPresets = findViewById(R.id.spinnerPresets)
        editHost = findViewById(R.id.editHost)
        editPort = findViewById(R.id.editPort)
        editMount = findViewById(R.id.editMount)
        editPassword = findViewById(R.id.editPassword)
        checkTls = findViewById(R.id.checkTls)
        radioMic = findViewById(R.id.radioMic)
        radioFile = findViewById(R.id.radioFile)
        textTrackName = findViewById(R.id.textTrackName)
        textStatus = findViewById(R.id.textStatus)

        spinnerPresets.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.label }
        )

        loadSavedConfig()

        spinnerPresets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val p = presets[position]
                if (position > 0) {
                    editHost.setText(p.host)
                    editPort.setText(p.port.toString())
                    editMount.setText(p.mount)
                    checkTls.isChecked = p.tls
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnPickTrack).setOnClickListener {
            pickAudioLauncher.launch(arrayOf("audio/*"))
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            saveConfig()
            ensurePermissionsAndStart()
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            val stopIntent = Intent(this, LiveBroadcastService::class.java).apply {
                action = LiveBroadcastService.ACTION_STOP
            }
            startService(stopIntent)
            textStatus.text = "Stato: Fermato"
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(LiveBroadcastService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onPause() {
        unregisterReceiver(statusReceiver)
        super.onPause()
    }

    private fun currentSourceMode(): AudioSourceMode =
        if (radioFile.isChecked) AudioSourceMode.FILE else AudioSourceMode.MIC

    private fun loadSavedConfig() {
        editHost.setText(prefs.getString("host", "") ?: "")
        editPort.setText(prefs.getInt("port", 8000).toString())
        editMount.setText(prefs.getString("mount", "/live") ?: "/live")
        editPassword.setText(prefs.getString("password", "") ?: "")
        checkTls.isChecked = prefs.getBoolean("tls", false)

        val savedMode = prefs.getString("source_mode", AudioSourceMode.MIC.name)
        radioFile.isChecked = savedMode == AudioSourceMode.FILE.name
        radioMic.isChecked = !radioFile.isChecked

        selectedTrackUri = prefs.getString("track_uri", null)
        if (!selectedTrackUri.isNullOrBlank()) {
            val uri = Uri.parse(selectedTrackUri)
            textTrackName.text = queryDisplayName(uri) ?: uri.lastPathSegment ?: "Brano salvato"
        }
    }

    private fun saveConfig() {
        val port = editPort.text.toString().toIntOrNull() ?: 8000
        prefs.edit()
            .putString("host", editHost.text.toString().trim())
            .putInt("port", port)
            .putString("mount", editMount.text.toString().trim())
            .putString("password", editPassword.text.toString())
            .putBoolean("tls", checkTls.isChecked)
            .putString("source_mode", currentSourceMode().name)
            .putString("track_uri", selectedTrackUri)
            .apply()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (currentSourceMode() == AudioSourceMode.MIC) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            launchService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun launchService() {
        val mode = currentSourceMode()
        if (mode == AudioSourceMode.FILE && selectedTrackUri.isNullOrBlank()) {
            textStatus.text = "Stato: Seleziona prima un brano"
            return
        }

        val intent = Intent(this, LiveBroadcastService::class.java).apply {
            action = LiveBroadcastService.ACTION_START
            putExtra(LiveBroadcastService.EXTRA_HOST, editHost.text.toString().trim())
            putExtra(LiveBroadcastService.EXTRA_PORT, editPort.text.toString().toIntOrNull() ?: 8000)
            putExtra(LiveBroadcastService.EXTRA_MOUNT, editMount.text.toString().trim())
            putExtra(LiveBroadcastService.EXTRA_PASSWORD, editPassword.text.toString())
            putExtra(LiveBroadcastService.EXTRA_TLS, checkTls.isChecked)
            putExtra(LiveBroadcastService.EXTRA_SOURCE_MODE, mode.name)
            putExtra(LiveBroadcastService.EXTRA_TRACK_URI, selectedTrackUri)
        }
        ContextCompat.startForegroundService(this, intent)
        textStatus.text = "Stato: Connessione in corso..."
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
    }
}
