package us.copix.meshrelay.feeder.mrs1

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

data class SessionConfig(
    val host: String,
    val port: Int = 5000,
    val username: String,
    val password: String,
    val agency: String = "",
    val channel: Int = 0,
    val forceJoin: Boolean = false,
    val needFloor: Boolean = false,
    val label: String = "",
)

/**
 * UDP MRS1 client (simplified). Authenticates and streams Opus frames to MeshRelay Server.
 * Wire format aligned with the Go feeder's mrs1 package.
 */
class Mrs1Client(private val cfg: SessionConfig) {
    private val running = AtomicBoolean(false)
    private val online = AtomicBoolean(false)
    private val floorOn = AtomicBoolean(false)
    private val sent = AtomicLong(0)
    private val dropped = AtomicLong(0)
    @Volatile private var lastError: String = ""
    private var socket: DatagramSocket? = null
    private var worker: Thread? = null
    private var seq: Int = 0

    fun label(): String = cfg.label.ifBlank { cfg.username }
    fun online(): Boolean = online.get()
    fun lastError(): String = lastError
    fun sent(): Long = sent.get()
    fun dropped(): Long = dropped.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = thread(name = "mrs1-${cfg.username}", isDaemon = true) {
            loop()
        }
    }

    fun stop() {
        running.set(false)
        online.set(false)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        worker?.join(1000)
    }

    fun sendOpus(frame: ByteArray) {
        if (!online.get()) {
            dropped.incrementAndGet()
            return
        }
        if (cfg.needFloor && !floorOn.get()) {
            requestFloor()
        }
        try {
            val pkt = buildAudio(frame)
            val sock = socket ?: return
            val addr = InetAddress.getByName(cfg.host)
            sock.send(DatagramPacket(pkt, pkt.size, addr, cfg.port))
            sent.incrementAndGet()
        } catch (e: Exception) {
            lastError = e.message ?: "send failed"
            dropped.incrementAndGet()
            online.set(false)
        }
    }

    private fun loop() {
        while (running.get()) {
            try {
                connectOnce()
            } catch (e: Exception) {
                lastError = e.message ?: "connect failed"
                online.set(false)
                floorOn.set(false)
            }
            if (!running.get()) break
            Thread.sleep(2000)
        }
    }

    private fun connectOnce() {
        socket?.close()
        val sock = DatagramSocket()
        sock.soTimeout = 3000
        socket = sock
        val addr = InetAddress.getByName(cfg.host)

        // HELLO
        val hello = buildHello()
        sock.send(DatagramPacket(hello, hello.size, addr, cfg.port))

        val buf = ByteArray(2048)
        val resp = DatagramPacket(buf, buf.size)
        sock.receive(resp)
        // AUTH
        val auth = buildAuth()
        sock.send(DatagramPacket(auth, auth.size, addr, cfg.port))
        sock.receive(resp)

        if (cfg.forceJoin || cfg.channel in 150..199) {
            val join = buildJoin(cfg.channel)
            sock.send(DatagramPacket(join, join.size, addr, cfg.port))
        }
        online.set(true)
        lastError = ""
        Log.i(TAG, "online ${cfg.username}@${cfg.host}")

        // Heartbeat loop until socket dies or stop.
        while (running.get() && online.get()) {
            try {
                val hb = buildHeartbeat()
                sock.send(DatagramPacket(hb, hb.size, addr, cfg.port))
                Thread.sleep(10_000)
            } catch (e: Exception) {
                lastError = e.message ?: "heartbeat failed"
                online.set(false)
                break
            }
        }
    }

    private fun requestFloor() {
        try {
            val sock = socket ?: return
            val addr = InetAddress.getByName(cfg.host)
            sock.send(DatagramPacket(buildFloor(), buildFloor().size, addr, cfg.port))
            floorOn.set(true)
        } catch (_: Exception) {
        }
    }

    private fun buildHello(): ByteArray {
        val user = cfg.username.toByteArray()
        val bb = ByteBuffer.allocate(8 + user.size).order(ByteOrder.BIG_ENDIAN)
        bb.put("MRS1".toByteArray())
        bb.put(1) // HELLO
        bb.put(0)
        bb.putShort(user.size.toShort())
        bb.put(user)
        return bb.array()
    }

    private fun buildAuth(): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${cfg.username}:${cfg.password}:${cfg.agency}".toByteArray())
        val bb = ByteBuffer.allocate(8 + digest.size).order(ByteOrder.BIG_ENDIAN)
        bb.put("MRS1".toByteArray())
        bb.put(2) // AUTH
        bb.put(0)
        bb.putShort(digest.size.toShort())
        bb.put(digest)
        return bb.array()
    }

    private fun buildJoin(channel: Int): ByteArray {
        val bb = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        bb.put("MRS1".toByteArray())
        bb.put(3) // JOIN
        bb.put(0)
        bb.putShort(4)
        bb.putInt(channel)
        return bb.array()
    }

    private fun buildFloor(): ByteArray {
        val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        bb.put("MRS1".toByteArray())
        bb.put(5) // FLOOR
        bb.put(0)
        bb.putShort(0)
        return bb.array()
    }

    private fun buildHeartbeat(): ByteArray {
        val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        bb.put("MRS1".toByteArray())
        bb.put(4) // HEARTBEAT
        bb.put(0)
        bb.putShort(0)
        return bb.array()
    }

    private fun buildAudio(frame: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(12 + frame.size).order(ByteOrder.BIG_ENDIAN)
        bb.put("MRS1".toByteArray())
        bb.put(10) // AUDIO
        bb.put(0)
        bb.putShort((4 + frame.size).toShort())
        bb.putInt(seq++)
        bb.put(frame)
        return bb.array()
    }

    companion object {
        private const val TAG = "Mrs1Client"
    }
}
