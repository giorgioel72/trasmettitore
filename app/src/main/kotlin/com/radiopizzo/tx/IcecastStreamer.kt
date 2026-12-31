package com.radiopizzo.tx

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.util.Base64
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

class IcecastStreamer(
    private val context: Context,
    private val config: StreamConfig,
    private val onStatus: (String, Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val talkoverEnabled = AtomicBoolean(false)
    private var workerThread: Thread? = null

    // Buffer FIFO continuo per la voce (evita buchi e "a tratti" tra chunk disallineati)
    private val micBufferCapacity = (config.sampleRate * 2).coerceAtLeast(16384)
    private val micRing = ShortArray(micBufferCapacity)
    private var micWritePos = 0
    private var micReadPos = 0
    private var micAvailable = 0
    private val micLock = Object()

    private var micCaptureThread: Thread? = null
    private var talkRecorder: AudioRecord? = null
    private var currentDuckGain = 1.0f

    fun start() {
        if (running.getAndSet(true)) return
        workerThread = Thread({ streamLoop() }, "IcecastTxThread").apply { start() }
    }

    fun stop() {
        running.set(false)
        talkoverEnabled.set(false)
        stopTalkoverCapture()
        workerThread?.interrupt()
        workerThread = null
    }

    fun setTalkoverEnabled(enabled: Boolean) {
        talkoverEnabled.set(enabled)
        if (enabled && running.get() && config.sourceMode == AudioSourceMode.PLAYLIST) {
            startTalkoverCapture()
        } else if (!enabled) {
            stopTalkoverCapture()
        }
    }

    fun isTalkoverEnabled(): Boolean = talkoverEnabled.get()

    private fun clearMicBuffer() {
        synchronized(micLock) {
            micWritePos = 0
            micReadPos = 0
            micAvailable = 0
        }
    }

    private fun writeMicSamples(data: ShortArray, length: Int) {
        if (length <= 0) return
        synchronized(micLock) {
            for (i in 0 until length) {
                micRing[micWritePos] = data[i]
                micWritePos = (micWritePos + 1) % micBufferCapacity
                if (micAvailable < micBufferCapacity) {
                    micAvailable++
                } else {
                    // Sovrascrivi il campione più vecchio per mantenere bassa la latenza
                    micReadPos = (micReadPos + 1) % micBufferCapacity
                }
            }
        }
    }

    private fun readMicSamples(dest: ShortArray, count: Int): Int {
        synchronized(micLock) {
            val toRead = minOf(count, micAvailable)
            for (i in 0 until toRead) {
                dest[i] = micRing[micReadPos]
                micReadPos = (micReadPos + 1) % micBufferCapacity
            }
            micAvailable -= toRead
            for (i in toRead until count) {
                dest[i] = 0
            }
            return toRead
        }
    }

    private fun startTalkoverCapture() {
        if (micCaptureThread?.isAlive == true) return
        clearMicBuffer()

        val minBuf = AudioRecord.getMinBufferSize(
            config.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return

        val safeBuf = maxOf(minBuf, config.sampleRate / 5)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            config.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            safeBuf * 3
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        talkRecorder = recorder
        recorder.startRecording()

        micCaptureThread = Thread({
            val buf = ByteArray(safeBuf)
            val shortTmp = ShortArray(safeBuf / 2)
            while (running.get() && talkoverEnabled.get() && !Thread.currentThread().isInterrupted) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 1) {
                    val sampleCount = read / 2
                    val shortBuf = ByteBuffer.wrap(buf, 0, sampleCount * 2)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                    shortBuf.get(shortTmp, 0, sampleCount)
                    writeMicSamples(shortTmp, sampleCount)
                }
            }
        }, "MicTalkoverThread").apply { start() }
    }

    private fun stopTalkoverCapture() {
        try { micCaptureThread?.interrupt() } catch (_: Exception) {}
        micCaptureThread = null
        try { talkRecorder?.stop() } catch (_: Exception) {}
        try { talkRecorder?.release() } catch (_: Exception) {}
        talkRecorder = null
        clearMicBuffer()
    }

    private fun streamLoop() {
        val codecFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            config.sampleRate,
            2
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(codecFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        var recorder: AudioRecord? = null
        var socket: Socket? = null
        var hadError = false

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
                append("Host: ${config.host}\r\n")
                append("Authorization: Basic $authToken\r\n")
                append("Content-Type: audio/aac\r\n")
                append("User-Agent: RadioPizzoTX/1.0\r\n")
                append("ice-name: Radio Pizzo Calabra TX\r\n")
                append("ice-public: 0\r\n")
                append("ice-audio-info: ice-samplerate=${config.sampleRate};ice-bitrate=${config.bitRate / 1000};ice-channels=2\r\n")
                append("\r\n")
            }

            out.write(headers.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val responseLine = reader.readLine() ?: ""
            if (!responseLine.contains("200") && !responseLine.contains("OK")) {
                hadError = true
                onStatus("Icecast rifiutato: ${responseLine.ifBlank { "risposta vuota" }}", -1)
                return
            }

            encoder.start()

            if (config.sourceMode == AudioSourceMode.MIC) {
                val minBuf = AudioRecord.getMinBufferSize(
                    config.sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) {
                    hadError = true
                    onStatus("Errore buffer AudioRecord", -1)
                    return
                }
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    config.sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                recorder.startRecording()
                onStatus("In onda (MIC) su $mountPath", -1)

                val pcmBuffer = ByteArray(minBuf)
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val readBytes = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                    if (readBytes > 0) {
                        val stereoPcm = monoToStereo16(pcmBuffer.copyOf(readBytes))
                        feedEncoderAndFlush(encoder, out, stereoPcm, stereoPcm.size)
                    }
                }
            } else {
                if (config.playlist.isEmpty()) {
                    hadError = true
                    onStatus("Playlist vuota", -1)
                    return
                }
                if (talkoverEnabled.get()) {
                    startTalkoverCapture()
                }
                do {
                    for ((idx, track) in config.playlist.withIndex()) {
                        if (!running.get()) break
                        val suffix = if (talkoverEnabled.get()) " [TALK]" else ""
                        onStatus("In onda (${idx + 1}/${config.playlist.size}): ${track.title}$suffix", idx)
                        streamSingleTrack(Uri.parse(track.uri), encoder, out, idx, track.title)
                    }
                } while (running.get() && config.loopPlaylist)

                if (running.get()) {
                    onStatus("Playlist completata", -1)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                hadError = true
                onStatus("Errore stream: ${e.message ?: e.javaClass.simpleName}", -1)
            }
        } finally {
            running.set(false)
            stopTalkoverCapture()
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            if (!hadError) {
                onStatus("Disconnesso", -1)
            }
        }
    }

    private fun streamSingleTrack(
        uri: Uri,
        encoder: MediaCodec,
        out: BufferedOutputStream,
        trackIndex: Int,
        trackTitle: String
    ) {
        val bytesPerSecond = config.sampleRate * 4.0
        val startNs = System.nanoTime()
        var totalPcmBytesSent = 0L
        var lastTalkState = talkoverEnabled.get()

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Impossibile aprire il file audio")
            afd.use {
                extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) {
                throw IllegalStateException("Traccia audio non trovata")
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            val srcRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val srcChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            var inputEos = false
            var outputEos = false
            val info = MediaCodec.BufferInfo()

            while (running.get() && !outputEos) {
                val talkActive = talkoverEnabled.get()
                if (talkActive != lastTalkState) {
                    lastTalkState = talkActive
                    val suffix = if (talkActive) " [TALK]" else ""
                    onStatus("In onda (${trackIndex + 1}/${config.playlist.size}): $trackTitle$suffix", trackIndex)
                }

                if (!inputEos) {
                    val inIdx = decoder.dequeueInputBuffer(5000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val pts = extractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 5000)
                if (outIdx >= 0) {
                    val outBuf = decoder.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val rawPcm = ByteArray(info.size)
                        outBuf.get(rawPcm)

                        val monoPcm = downmixToMono16(rawPcm, srcChannels)
                        val resampledPcm = resampleLinear16(monoPcm, srcRate, config.sampleRate)
                        val mixedMonoPcm = mixMusicWithTalkover(resampledPcm, talkActive)
                        val stereoPcm = monoToStereo16(mixedMonoPcm)

                        val expectedElapsedNs = ((totalPcmBytesSent / bytesPerSecond) * 1_000_000_000.0).toLong()
                        val actualElapsedNs = System.nanoTime() - startNs
                        val sleepNs = expectedElapsedNs - actualElapsedNs
                        if (sleepNs > 5_000_000L) {
                            Thread.sleep(sleepNs / 1_000_000L)
                        }

                        feedEncoderAndFlush(encoder, out, stereoPcm, stereoPcm.size)
                        totalPcmBytesSent += stereoPcm.size
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputEos = true
                    }
                }
            }
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    private fun mixMusicWithTalkover(
        musicMonoPcm: ByteArray,
        talkActive: Boolean,
        duckTarget: Float = 0.28f,
        micGain: Float = 1.35f
    ): ByteArray {
        val musicBuf = ByteBuffer.wrap(musicMonoPcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = musicBuf.remaining()
        val outBuf = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)

        val targetGain = if (talkActive) duckTarget else 1.0f
        val step = 0.008f

        val voiceSamples = if (talkActive) ShortArray(count) else null
        if (talkActive && voiceSamples != null) {
            readMicSamples(voiceSamples, count)
        }

        for (i in 0 until count) {
            if (currentDuckGain < targetGain) {
                currentDuckGain = (currentDuckGain + step).coerceAtMost(targetGain)
            } else if (currentDuckGain > targetGain) {
                currentDuckGain = (currentDuckGain - step).coerceAtLeast(targetGain)
            }

            val m = musicBuf.get(i) * currentDuckGain
            val voiceSample = if (voiceSamples != null) voiceSamples[i] * micGain else 0f
            val mixed = (m + voiceSample).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            outBuf.putShort(mixed)
        }

        return outBuf.array()
    }

    private fun downmixToMono16(pcm: ByteArray, channels: Int): ByteArray {
        if (channels <= 1) return pcm
        val shortBuf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = shortBuf.remaining() / channels
        val out = ByteArrayOutputStream(frames * 2)
        val outBuf = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += shortBuf.get(i * channels + c).toInt()
            outBuf.putShort((sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        out.write(outBuf.array())
        return out.toByteArray()
    }

    private fun resampleLinear16(monoPcm: ByteArray, srcRate: Int, dstRate: Int): ByteArray {
        if (srcRate == dstRate || monoPcm.size < 4) return monoPcm
        val srcBuf = ByteBuffer.wrap(monoPcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val srcSamples = srcBuf.remaining()
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val dstSamples = (srcSamples / ratio).toInt().coerceAtLeast(1)
        val outBuf = ByteBuffer.allocate(dstSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until dstSamples) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, srcSamples - 1)
            val idx1 = (idx0 + 1).coerceAtMost(srcSamples - 1)
            val frac = pos - idx0
            val s0 = srcBuf.get(idx0).toDouble()
            val s1 = srcBuf.get(idx1).toDouble()
            outBuf.putShort((s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        return outBuf.array()
    }

    private fun monoToStereo16(monoPcm: ByteArray): ByteArray {
        val srcBuf = ByteBuffer.wrap(monoPcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = srcBuf.remaining()
        val outBuf = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            val sample = srcBuf.get(i)
            outBuf.putShort(sample)
            outBuf.putShort(sample)
        }
        return outBuf.array()
    }

    private fun feedEncoderAndFlush(encoder: MediaCodec, out: BufferedOutputStream, pcmData: ByteArray, length: Int) {
        var offset = 0
        val info = MediaCodec.BufferInfo()
        while (offset < length && running.get()) {
            val inIndex = encoder.dequeueInputBuffer(5000)
            if (inIndex >= 0) {
                val inBuf: ByteBuffer? = encoder.getInputBuffer(inIndex)
                inBuf?.clear()
                val toCopy = minOf(length - offset, inBuf?.remaining() ?: 0)
                if (toCopy > 0) {
                    inBuf?.put(pcmData, offset, toCopy)
                    encoder.queueInputBuffer(inIndex, 0, toCopy, System.nanoTime() / 1000, 0)
                    offset += toCopy
                }
            }
            drainEncoder(encoder, out, info)
        }
        drainEncoder(encoder, out, info)
    }

    private fun drainEncoder(encoder: MediaCodec, out: BufferedOutputStream, bufferInfo: MediaCodec.BufferInfo) {
        var outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
        while (outIndex >= 0) {
            val outBuf = encoder.getOutputBuffer(outIndex)
            if (outBuf != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                val frame = ByteArray(bufferInfo.size)
                outBuf.get(frame)
                out.write(wrapAdts(frame, config.sampleRate, 2))
                out.flush()
            }
            encoder.releaseOutputBuffer(outIndex, false)
            outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
        }
    }

    private fun openSocket(): Socket {
        return if (config.useTls) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            factory.createSocket().apply { connect(InetSocketAddress(config.host, config.port), 10_000) }
        } else {
            Socket().apply { connect(InetSocketAddress(config.host, config.port), 10_000) }
        }
    }

    private fun wrapAdts(aacData: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val freqIdx = when (sampleRate) {
            48000 -> 3; 44100 -> 4; 32000 -> 5; 24000 -> 6; 22050 -> 7; 16000 -> 8; else -> 4
        }
        val profile = 2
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
