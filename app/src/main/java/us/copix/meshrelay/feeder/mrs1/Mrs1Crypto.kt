package us.copix.meshrelay.feeder.mrs1

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** MRS1 secure-session primitives, matching the Go feeder's mrs1 package. */
internal object Mrs1Crypto {
    const val SEC_VERSION: Byte = 1
    const val HELLO: Byte = 0x40
    const val HELLO_REPLY: Byte = 0x41
    const val AUTH: Byte = 0x42
    const val AUTH_REPLY: Byte = 0x43
    const val DATA: Byte = 0x44
    const val RETRY: Byte = 0x45
    const val HEARTBEAT: Byte = 0x02
    const val JOIN: Byte = 0x03
    const val AUDIO_OPUS: Byte = 0x10
    const val HELLO_LEN = 115

    private val rng = SecureRandom()

    data class Ephemeral(val secret: ByteArray, val public: ByteArray)

    fun ephemeral(): Ephemeral {
        val gen = X25519KeyPairGenerator()
        gen.init(X25519KeyGenerationParameters(rng))
        val pair = gen.generateKeyPair()
        val secret = (pair.private as X25519PrivateKeyParameters).encoded
        val public = (pair.public as X25519PublicKeyParameters).encoded
        return Ephemeral(secret, public)
    }

    fun shared(secret: ByteArray, remotePublic: ByteArray): ByteArray {
        val agree = X25519Agreement()
        agree.init(X25519PrivateKeyParameters(secret, 0))
        val out = ByteArray(32)
        agree.calculateAgreement(X25519PublicKeyParameters(remotePublic, 0), out, 0)
        return out
    }

    fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun hashPassword(password: String): String {
        val raw = sha256(password.toByteArray(Charsets.UTF_8))
        return raw.joinToString("") { "%02x".format(it) }
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun extract(ikm: ByteArray): ByteArray = hmac("MRS1".toByteArray(), ikm)

    fun expand(prk: ByteArray, label: String, th: ByteArray): ByteArray {
        val info = label.toByteArray(Charsets.UTF_8) + th + byteArrayOf(1)
        return hmac(prk, info)
    }

    fun salt(serverPub: ByteArray, username: String): ByteArray =
        sha256("MRS1-salt".toByteArray(), serverPub, username.toByteArray(Charsets.UTF_8))

    data class Verifier(val clientKey: ByteArray, val storedKey: ByteArray, val serverKey: ByteArray)

    fun verifier(password: String, serverPub: ByteArray, username: String): Verifier {
        val spec = PBEKeySpec(
            hashPassword(password).toCharArray(),
            salt(serverPub, username),
            100_000,
            256,
        )
        val salted = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        val clientKey = hmac(salted, "Client Key".toByteArray())
        val storedKey = sha256(clientKey)
        val serverKey = hmac(salted, "Server Key".toByteArray())
        return Verifier(clientKey, storedKey, serverKey)
    }

    fun clientProof(v: Verifier, authMessage: ByteArray): ByteArray {
        val sig = hmac(v.storedKey, authMessage)
        return ByteArray(32) { i -> (v.clientKey[i].toInt() xor sig[i].toInt()).toByte() }
    }

    fun serverSignature(v: Verifier, authMessage: ByteArray): ByteArray = hmac(v.serverKey, authMessage)

    fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    fun open(key: ByteArray, nonce: ByteArray, cipherText: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(cipherText)
    }

    fun nonce(counter: Int): ByteArray {
        val n = ByteArray(12)
        n[8] = (counter ushr 24).toByte()
        n[9] = (counter ushr 16).toByte()
        n[10] = (counter ushr 8).toByte()
        n[11] = counter.toByte()
        return n
    }

    fun sealData(key: ByteArray, session: Int, counter: Int, inner: ByteArray): ByteArray {
        val header = ByteArray(9)
        header[0] = DATA
        putInt(header, 1, session)
        putInt(header, 5, counter)
        return header + seal(key, nonce(counter), inner, header)
    }

    fun putStr(dest: ByteArray, value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val len = ByteArray(2)
        len[0] = (bytes.size ushr 8).toByte()
        len[1] = bytes.size.toByte()
        return dest + len + bytes
    }

    fun putInt(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value ushr 24).toByte()
        dest[offset + 1] = (value ushr 16).toByte()
        dest[offset + 2] = (value ushr 8).toByte()
        dest[offset + 3] = value.toByte()
    }

    fun u16(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xff) shl 8) or (b[offset + 1].toInt() and 0xff)

    fun u32(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xff) shl 24) or
            ((b[offset + 1].toInt() and 0xff) shl 16) or
            ((b[offset + 2].toInt() and 0xff) shl 8) or
            (b[offset + 3].toInt() and 0xff)
}
