package com.radiopizzo.tx

enum class AudioSourceMode {
    MIC,
    PLAYLIST
}

data class PlaylistTrack(
    val uri: String,
    val title: String
)

data class StreamConfig(
    val host: String,
    val port: Int,
    val mount: String,
    val password: String,
    val useTls: Boolean,
    val sourceMode: AudioSourceMode = AudioSourceMode.MIC,
    val playlist: List<PlaylistTrack> = emptyList(),
    val loopPlaylist: Boolean = false,
    val user: String = "source",
    val sampleRate: Int = 44100,
    val bitRate: Int = 128_000
)
