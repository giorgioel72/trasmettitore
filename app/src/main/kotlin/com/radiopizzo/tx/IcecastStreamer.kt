package com.radiopizzo.tx

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Base64
import java.io.BufferedOutputStream
import java.io.InputStreamReader
import java.io.BufferedReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

data class StreamConfig(
    val host: String,
    val port: Int,
    val mount: String,
    val password: String,
    val useTls: Boolean,
    val user: String = "source",
    val sampleRate: Int = 44100,
    val bitRate: Int = 128_000
)

class IcecastStreamer(
    private val config: StreamConfig,
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    fun start() {
        if (running.getAndSet(true)) return
        workerThread = Thread({ streamLoop() }, "IcecastTxThread").apply { start() }
    }

    fun stop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
    }

    private fun streamLoop() {
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(config.sampleRate, channelConfig, audioFormat)
        if (minBuf <= 0) {
            onStatus("Errore buffer AudioRecord")
            running.set(false)
            return
        }

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            config.sampleRate,
            channelConfig,
            audioFormat,
            minBuf * 2
        )

        val codecFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            config.sampleRate,
            1
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(codecFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        var socket: Socket? = null
        try {
            socket = openSocket()
            val out = BufferedOutputStream(socket.getOutputStream(), 16384)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

            val mountPath = if (config.mount.startsWith("/")) config.mount else "/${config.mount}"
            val authToken = Base64.encodeToString(
                "${config.user}:${config.password}".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )

            val headers = buildString {
                append("SOURCE $mountPath HTTP/1.0\r\n")
                append("Authorization: Basic $authToken\r\n")
                append("Content-Type: audio/aac\r\n")
                append("User-Agent: RadioPizzoTX/1.0\r\n")
                append("ice-name: Radio Pizzo Calabra TX\r\n")
                append("ice-public: 0\r\n")
                append("ice-audio-info: ice-samplerate=${config.sampleRate};ice-bitrate=${config.bitRate / 1000};ice-channels=1\r\n")
                append("\r\n")
            }

            out.write(headers.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val responseLine = reader.readLine() ?: ""
            if (!responseLine.contains("200") && !responseLine.contains("OK")) {
                onStatus("Icecast rifiutato: $responseLine")
                return
            }

            recorder.startRecording()
            codec.start()
            onStatus("In onda su ${config.host}:${config.port}$mountPath")

            val pcmBuffer = ByteArray(minBuf)
            val bufferInfo = MediaCodec.BufferInfo()

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val readBytes = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                if (readBytes > 0) {
                    val inIndex = codec.dequeueInputBuffer(5000)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        inBuf?.clear()
                        val copyLen = minOf(readBytes, inBuf?.remaining() ?: 0)
                        inBuf?.put(pcmBuffer, 0, copyLen)
                        codec.queueInputBuffer(inIndex, 0, copyLen, System.nanoTime() / 1000, 0)
                    }
                }

                var outIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
                while (outIndex >= 0) {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val frame = ByteArray(bufferInfo.size)
                        outBuf.get(frame)
                        val adtsFrame = wrapAdts(frame, config.sampleRate, 1)
                        out.write(adtsFrame)
                        out.flush()
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    outIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onStatus("Errore stream: ${e.message}")
            }
        } finally {
            running.set(false)
            try { recorder.stop() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            onStatus("Disconnesso")
        }
    }

    private fun openSocket(): Socket {
        return if (config.useTls) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket()
            ssl.connect(InetSocketAddress(config.host, config.port), 10_000)
            ssl
        } else {
            Socket().apply { connect(InetSocketAddress(config.host, config.port), 10_000) }
        }
    }

    private fun wrapAdts(aacData: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val freqIdx = when (sampleRate) {
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            22050 -> 7
            16000 -> 8
            else -> 4
        }
        val profile = 2 // AAC-LC
        val frameLength = aacData.size + 7
        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte()
        header[2] = (((profile - 1) shl 6) or (freqIdx shl 2) or (channels shr 2)).toByte()
        header[3] = (((channels and 3) shl 6) or (frameLength shr 11)).toByte()
        header[4] = ((frameLength and 0x7FF) shr 3).toByte()
        header[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        header[6] = 0xFC.toByte()
        return header + aacData
    }
}
