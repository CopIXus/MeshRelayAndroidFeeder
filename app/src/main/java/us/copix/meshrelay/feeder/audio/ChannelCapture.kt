package us.copix.meshrelay.feeder.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Rolling float capture buffers per channel, exported as 16-bit WAV.
 * Analog channels store mono PCM; DMR sites store interleaved I/Q (stereo).
 */
class ChannelCapture {
    private val buffers = ConcurrentHashMap<String, Ring>()

    fun ensure(id: String, sampleRate: Int, channels: Int, capacitySecs: Int = 90) {
        val key = id
        val want = sampleRate.coerceAtLeast(1) * channels.coerceIn(1, 2) * capacitySecs.coerceIn(5, 180)
        val cur = buffers[key]
        if (cur != null && cur.sampleRate == sampleRate && cur.channels == channels && cur.capacity >= want) return
        buffers[key] = Ring(sampleRate, channels, want)
    }

    fun pushMono(id: String, pcm: FloatArray) {
        if (pcm.isEmpty()) return
        buffers[id]?.push(pcm)
    }

    fun pushIq(id: String, iq: FloatArray) {
        if (iq.size < 2) return
        buffers[id]?.push(iq)
    }

    fun toWav(id: String, secs: Int): ByteArray? {
        val ring = buffers[id] ?: return null
        return ring.toWav(secs.coerceIn(1, 180))
    }

    fun has(id: String): Boolean = buffers.containsKey(id)

    private class Ring(
        val sampleRate: Int,
        val channels: Int,
        val capacity: Int,
    ) {
        private val data = FloatArray(capacity)
        private var write = 0
        private var filled = 0
        private val lock = Any()

        fun push(samples: FloatArray) {
            synchronized(lock) {
                var i = 0
                while (i < samples.size) {
                    data[write] = samples[i]
                    write = (write + 1) % capacity
                    if (filled < capacity) filled++
                    i++
                }
            }
        }

        fun toWav(secs: Int): ByteArray {
            val framesWant = sampleRate * secs * channels
            val take: FloatArray
            synchronized(lock) {
                val n = minOf(framesWant, filled)
                take = FloatArray(n)
                val start = if (filled < capacity) 0 else write
                for (i in 0 until n) {
                    take[i] = data[(start + (filled - n) + i) % capacity]
                }
            }
            return encodeWav(take, sampleRate, channels)
        }
    }

    companion object {
        fun encodeWav(samples: FloatArray, sampleRate: Int, channels: Int): ByteArray {
            val dataBytes = samples.size * 2
            val out = ByteArrayOutputStream(44 + dataBytes)
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray())
            hdr.putInt(36 + dataBytes)
            hdr.put("WAVE".toByteArray())
            hdr.put("fmt ".toByteArray())
            hdr.putInt(16)
            hdr.putShort(1) // PCM
            hdr.putShort(channels.toShort())
            hdr.putInt(sampleRate)
            hdr.putInt(sampleRate * channels * 2)
            hdr.putShort((channels * 2).toShort())
            hdr.putShort(16)
            hdr.put("data".toByteArray())
            hdr.putInt(dataBytes)
            out.write(hdr.array())
            val pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                pcm.putShort(v)
            }
            out.write(pcm.array())
            return out.toByteArray()
        }
    }
}
