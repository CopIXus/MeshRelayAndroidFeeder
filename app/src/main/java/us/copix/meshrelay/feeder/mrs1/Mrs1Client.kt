package us.copix.meshrelay.feeder.mrs1

import android.util.Log
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.AUDIO_OPUS
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.AUTH
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.AUTH_REPLY
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.HEARTBEAT
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.HELLO
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.HELLO_LEN
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.HELLO_REPLY
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.JOIN
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.RETRY
import us.copix.meshrelay.feeder.mrs1.Mrs1Crypto.SEC_VERSION
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
 * Secure MRS1 client. Signs in with the same handshake as the Linux feeder,
 * then sends Opus inside encrypted session packets.
 */
class Mrs1Client(private val cfg: SessionConfig) {
    private val running = AtomicBoolean(false)
    private val online = AtomicBoolean(false)
    private val sent = AtomicLong(0)
    private val dropped = AtomicLong(0)
    private val sendCtr = AtomicInteger(0)
    @Volatile private var lastError: String = ""
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var address: InetAddress? = null
    @Volatile private var sessionId: Int = 0
    @Volatile private var c2sKey: ByteArray? = null
    private var worker: Thread? = null
    private val sendLock = Any()

    fun label(): String = cfg.label.ifBlank { cfg.username }
    fun online(): Boolean = online.get()
    fun lastError(): String = lastError
    fun sent(): Long = sent.get()
    fun dropped(): Long = dropped.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = thread(name = "mrs1-${cfg.username}", isDaemon = true) { loop() }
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
        if (frame.isEmpty()) return
        if (!online.get()) {
            dropped.incrementAndGet()
            return
        }
        try {
            sendInner(opusPacket(frame))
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
                safeLog("${cfg.username} ${lastError}")
            }
            if (!running.get()) break
            Thread.sleep(2000)
        }
    }

    private fun connectOnce() {
        openSession()
        online.set(true)
        lastError = ""
        safeLog("online ${cfg.username}@${cfg.host} sid=$sessionId")
        // UDP sends still "succeed" after MeshRelay restarts, so refresh the
        // session on a slow staggered cadence. Stay online across a successful
        // refresh so the console does not flicker "not connected".
        var nextRefreshAt = System.currentTimeMillis() + refreshIntervalMs()
        while (running.get() && online.get()) {
            try {
                sendInner(heartbeatPacket())
                Thread.sleep(10_000)
                if (System.currentTimeMillis() >= nextRefreshAt) {
                    openSession()
                    nextRefreshAt = System.currentTimeMillis() + refreshIntervalMs()
                    safeLog("refreshed ${cfg.username} sid=$sessionId")
                }
            } catch (e: Exception) {
                lastError = e.message ?: "heartbeat failed"
                online.set(false)
                break
            }
        }
    }

    /** Full HELLO/AUTH on a new socket; swaps keys under [sendLock]. */
    private fun openSession() {
        val sock = DatagramSocket()
        sock.soTimeout = 1500
        address = InetAddress.getByName(cfg.host)
        val session = handshake(sock)
        synchronized(sendLock) {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = sock
            sessionId = session.id
            c2sKey = session.c2s
            sendCtr.set(0)
        }
        if (cfg.forceJoin || cfg.channel in 150..199) {
            sendInner(joinPacket(cfg.channel))
        }
        lastError = ""
    }

    /** ~4 min + 0–2 min jitter so ~30 feeds do not re-auth as one wave. */
    private fun refreshIntervalMs(): Long {
        val jitter = (cfg.username.hashCode().toLong() and 0x7fffffffL) % 120_000L
        return REAUTH_EVERY_MS + jitter
    }

    private data class SignedIn(val id: Int, val c2s: ByteArray)

    private fun handshake(sock: DatagramSocket): SignedIn {
        val eph = Mrs1Crypto.ephemeral()
        val cNonce = Mrs1Crypto.random(16)
        var cookie = ByteArray(16)
        var reply: ByteArray? = null
        val buf = ByteArray(2048)
        for (attempt in 0 until 3) {
            val hello = ByteArray(HELLO_LEN)
            hello[0] = HELLO
            hello[1] = SEC_VERSION
            eph.public.copyInto(hello, 2)
            cNonce.copyInto(hello, 34)
            cookie.copyInto(hello, 50)
            sendRaw(sock, hello)
            val pkt = try {
                recv(sock, buf)
            } catch (_: Exception) {
                continue
            }
            if (pkt.size >= 18 && pkt[0] == RETRY && pkt[1] == SEC_VERSION) {
                cookie = pkt.copyOfRange(2, 18)
            } else if (pkt.size == HELLO_LEN && pkt[0] == HELLO_REPLY && pkt[1] == SEC_VERSION) {
                reply = pkt
                break
            }
        }
        val rep = reply ?: throw IllegalStateException("Poll timed out")
        val slot = rep[2]
        val eS = rep.copyOfRange(3, 35)
        val serverPub = rep.copyOfRange(35, 67)
        val sNonce = rep.copyOfRange(67, 83)
        val tag = rep.copyOfRange(83, 115)
        val dhEE = Mrs1Crypto.shared(eph.secret, eS)
        val dhES = Mrs1Crypto.shared(eph.secret, serverPub)
        val th1 = Mrs1Crypto.sha256("MRS1-th1".toByteArray(), eph.public, cNonce, eS, serverPub, sNonce)
        val prk = Mrs1Crypto.extract(dhEE + dhES)
        val tagKey = Mrs1Crypto.expand(prk, "MRS1 hs tag", th1)
        val expect = Mrs1Crypto.hmac(tagKey, th1)
        if (!expect.contentEquals(tag)) throw IllegalStateException("hello tag verify failed")

        val verifier = Mrs1Crypto.verifier(cfg.password, serverPub, cfg.username)
        val authMessage = Mrs1Crypto.sha256("MRS1-auth".toByteArray(), th1, cfg.username.toByteArray())
        val proof = Mrs1Crypto.clientProof(verifier, authMessage)
        var plain = ByteArray(0)
        plain = Mrs1Crypto.putStr(plain, cfg.username)
        plain = Mrs1Crypto.putStr(plain, cfg.agency)
        plain += byteArrayOf(0)
        plain += proof
        plain = Mrs1Crypto.putStr(plain, CLIENT_NAME)
        val hsNonce = Mrs1Crypto.random(12)
        val hsC2S = Mrs1Crypto.expand(prk, "MRS1 hs c2s", th1)
        val ct = Mrs1Crypto.seal(hsC2S, hsNonce, plain, th1)
        val auth = byteArrayOf(AUTH, SEC_VERSION, slot) + eph.public + cNonce + hsNonce + ct
        sendRaw(sock, auth)
        sock.soTimeout = 3000
        val ar = recv(sock, buf)
        if (ar.size < 2 + 12 + 16 || ar[0] != AUTH_REPLY || ar[1] != SEC_VERSION) {
            throw IllegalStateException("bad auth reply")
        }
        val ctHash = Mrs1Crypto.sha256(ct)
        val th3 = Mrs1Crypto.sha256("MRS1-th3".toByteArray(), th1, hsNonce, ctHash)
        val hsS2C = Mrs1Crypto.expand(prk, "MRS1 hs s2c", th1)
        val body = Mrs1Crypto.open(hsS2C, ar.copyOfRange(2, 14), ar.copyOfRange(14, ar.size), th3)
        if (body.size < 39) throw IllegalStateException("auth reply too short")
        val status = body[0].toInt() and 0xff
        val msgLen = Mrs1Crypto.u16(body, 37)
        val msg = if (39 + msgLen <= body.size) {
            body.copyOfRange(39, 39 + msgLen).toString(Charsets.UTF_8)
        } else {
            ""
        }
        if (status != 1) throw IllegalStateException(msg.ifBlank { "sign-in refused" })
        val sig = body.copyOfRange(5, 37)
        if (!Mrs1Crypto.serverSignature(verifier, authMessage).contentEquals(sig)) {
            throw IllegalStateException("server signature verify failed")
        }
        val sid = Mrs1Crypto.u32(body, 1)
        val c2s = Mrs1Crypto.expand(prk, "MRS1 data c2s", th3)
        return SignedIn(sid, c2s)
    }

    private fun sendInner(inner: ByteArray) {
        val key = c2sKey ?: throw IllegalStateException("not signed in")
        val ctr = sendCtr.incrementAndGet()
        val pkt = Mrs1Crypto.sealData(key, sessionId, ctr, inner)
        val sock = socket ?: throw IllegalStateException("socket closed")
        val addr = address ?: throw IllegalStateException("no address")
        synchronized(sendLock) {
            sock.send(DatagramPacket(pkt, pkt.size, addr, cfg.port))
        }
    }

    private fun sendRaw(sock: DatagramSocket, bytes: ByteArray) {
        val addr = address ?: throw IllegalStateException("no address")
        sock.send(DatagramPacket(bytes, bytes.size, addr, cfg.port))
    }

    private fun recv(sock: DatagramSocket, buf: ByteArray): ByteArray {
        val pkt = DatagramPacket(buf, buf.size)
        sock.receive(pkt)
        return buf.copyOf(pkt.length)
    }

    private fun heartbeatPacket(): ByteArray = Mrs1Crypto.putStr(byteArrayOf(HEARTBEAT), cfg.username)

    private fun joinPacket(channel: Int): ByteArray {
        val body = Mrs1Crypto.putStr(byteArrayOf(JOIN), cfg.username)
        val ch = ByteArray(4)
        Mrs1Crypto.putInt(ch, 0, channel)
        return body + ch
    }

    private fun opusPacket(opus: ByteArray): ByteArray {
        val head = Mrs1Crypto.putStr(byteArrayOf(AUDIO_OPUS), cfg.username)
        val len = ByteArray(4)
        Mrs1Crypto.putInt(len, 0, opus.size)
        return head + len + opus
    }

    private fun safeLog(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "Mrs1Client"
        private const val CLIENT_NAME = "MeshRelayAndroidFeeder"
        /** Base interval between quiet session refreshes (plus per-user jitter). */
        private const val REAUTH_EVERY_MS = 240_000L
    }
}
