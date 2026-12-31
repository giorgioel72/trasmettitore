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
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    private data class MountPreset(val label: String, val mount: String)

    private val mountPresets = listOf(
        MountPreset("Mount da Impostazioni", ""),
        MountPreset("Punto Vendita 1 - Pizzo (/store1)", "/store1"),
        MountPreset("Punto Vendita 2 - Castello (/store2)", "/store2"),
        MountPreset("Diretta Esterna (/field)", "/field")
    )

    private lateinit var spinnerPresets: Spinner
    private lateinit var radioMic: RadioButton
    private lateinit var radioPlaylist: RadioButton
    private lateinit var textQueueCount: TextView
    private lateinit var textStatus: TextView
    private lateinit var btnTalkover: Button
    private lateinit var adapter: PlaylistAdapter

    private val tracks = mutableListOf<PlaylistTrack>()
    private var selectedMount: String = ""
    private var talkoverActive: Boolean = false
    private val prefs by lazy { getSharedPreferences("tx_prefs", Context.MODE_PRIVATE) }

    private val pickTracksLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { uri ->
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {}
            val title = queryDisplayName(uri) ?: uri.lastPathSegment ?: "Brano"
            tracks.add(PlaylistTrack(uri.toString(), title))
        }
        PlaylistStore.save(this, tracks)
        adapter.notifyDataSetChanged()
        updateQueueLabel()
        radioPlaylist.isChecked = true
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micOk = currentMode() == AudioSourceMode.PLAYLIST || grants[Manifest.permission.RECORD_AUDIO] == true
        if (micOk) launchService() else textStatus.text = "Stato: Permesso microfono negato"
    }

    private val talkoverPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) setTalkoverState(true)
        else textStatus.text = "Stato: Permesso microfono negato per Talkover"
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(LiveBroadcastService.EXTRA_STATUS) ?: return
            val activeIndex = intent.getIntExtra(LiveBroadcastService.EXTRA_ACTIVE_INDEX, -1)
            textStatus.text = "Stato: $status"
            adapter.setActiveIndex(activeIndex)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        spinnerPresets = findViewById(R.id.spinnerPresets)
        radioMic = findViewById(R.id.radioMic)
        radioPlaylist = findViewById(R.id.radioPlaylist)
        textQueueCount = findViewById(R.id.textQueueCount)
        textStatus = findViewById(R.id.textStatus)
        btnTalkover = findViewById(R.id.btnTalkover)

        tracks.addAll(PlaylistStore.load(this))
        adapter = PlaylistAdapter(
            items = tracks,
            onMoveUp = { pos ->
                if (pos > 0) {
                    val tmp = tracks[pos - 1]
                    tracks[pos - 1] = tracks[pos]
                    tracks[pos] = tmp
                    PlaylistStore.save(this, tracks)
                    adapter.notifyDataSetChanged()
                }
            },
            onMoveDown = { pos ->
                if (pos < tracks.lastIndex) {
                    val tmp = tracks[pos + 1]
                    tracks[pos + 1] = tracks[pos]
                    tracks[pos] = tmp
                    PlaylistStore.save(this, tracks)
                    adapter.notifyDataSetChanged()
                }
            },
            onRemove = { pos ->
                tracks.removeAt(pos)
                PlaylistStore.save(this, tracks)
                adapter.notifyDataSetChanged()
                updateQueueLabel()
            }
        )

        val recycler = findViewById<RecyclerView>(R.id.recyclerPlaylist)
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        updateQueueLabel()

        spinnerPresets.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            mountPresets.map { it.label }
        )
        spinnerPresets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedMount = mountPresets[position].mount
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<Button>(R.id.btnAddTracks).setOnClickListener {
            pickTracksLauncher.launch(arrayOf("audio/*"))
        }

        findViewById<Button>(R.id.btnClearQueue).setOnClickListener {
            tracks.clear()
            PlaylistStore.save(this, tracks)
            adapter.notifyDataSetChanged()
            updateQueueLabel()
        }

        btnTalkover.setOnClickListener {
            val nextState = !talkoverActive
            if (nextState && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                talkoverPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                setTalkoverState(nextState)
            }
        }
        updateTalkoverUi()

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            ensurePermissionsAndStart()
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            talkoverActive = false
            updateTalkoverUi()
            startService(Intent(this, LiveBroadcastService::class.java).apply {
                action = LiveBroadcastService.ACTION_STOP
            })
            adapter.setActiveIndex(-1)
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

    private fun setTalkoverState(enabled: Boolean) {
        talkoverActive = enabled
        updateTalkoverUi()
        val intent = Intent(this, LiveBroadcastService::class.java).apply {
            action = LiveBroadcastService.ACTION_TALKOVER
            putExtra(LiveBroadcastService.EXTRA_TALKOVER_ENABLED, enabled)
        }
        startService(intent)
    }

    private fun updateTalkoverUi() {
        btnTalkover.text = if (talkoverActive) "Talkover: ON" else "Talkover"
    }

    private fun currentMode(): AudioSourceMode =
        if (radioPlaylist.isChecked) AudioSourceMode.PLAYLIST else AudioSourceMode.MIC

    private fun updateQueueLabel() {
        textQueueCount.text = "Coda: ${tracks.size} brani"
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (currentMode() == AudioSourceMode.MIC) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = needed.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) launchService() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun launchService() {
        val mode = currentMode()
        if (mode == AudioSourceMode.PLAYLIST && tracks.isEmpty()) {
            textStatus.text = "Stato: Aggiungi almeno un brano alla playlist"
            return
        }
        val host = prefs.getString("host", "").orEmpty()
        if (host.isBlank()) {
            textStatus.text = "Stato: Configura Host e Password in Impostazioni"
            return
        }

        val intent = Intent(this, LiveBroadcastService::class.java).apply {
            action = LiveBroadcastService.ACTION_START
            putExtra(LiveBroadcastService.EXTRA_SOURCE_MODE, mode.name)
            putExtra(LiveBroadcastService.EXTRA_MOUNT, selectedMount)
            putExtra(LiveBroadcastService.EXTRA_TALKOVER_ENABLED, talkoverActive)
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
