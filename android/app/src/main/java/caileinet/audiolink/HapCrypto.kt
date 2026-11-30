package caileinet.audiolink

import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AirPlay 2 / HomeKit 配对所需密码学原语：
 * SRP6a（3072 位、SHA-512，HAP transient 配对）、HKDF-SHA512、
 * ChaCha20-Poly1305（Android API 28+ 原生）、X25519 / Ed25519（BouncyCastle 底层 API）、TLV8。
 * 公式与 owntone/ap2-receiver 的 HAP 实现逐条对齐。
 */
object HapCrypto {

    private val rng = SecureRandom()

    private fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (p in parts) md.update(p)
        return md.digest()
    }

    /** RFC 5869 HKDF-SHA512，输出不超过 64 字节 */
    fun hkdf(salt: String, ikm: ByteArray, info: String, len: Int = 32): ByteArray {
        require(len in 1..64) { "HKDF-SHA512 单块输出长度须在 1..64，收到 $len" }
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(salt.toByteArray(Charsets.US_ASCII), "HmacSHA512"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA512"))
        mac.update(info.toByteArray(Charsets.US_ASCII))
        mac.update(1.toByte())
        return mac.doFinal().copyOf(len)
    }

    /** 返回 密文+16字节tag */
    fun chachaEncrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray?, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("ChaCha20-Poly1305")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(plain)
    }

    /** 输入 密文+16字节tag */
    fun chachaDecrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray?, cipherAndTag: ByteArray): ByteArray {
        val c = Cipher.getInstance("ChaCha20-Poly1305")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(cipherAndTag)
    }

    /** 配对消息 nonce：4 字节 0 + 8 字节 ASCII 标签（如 "PV-Msg02"） */
    fun msgNonce(tag: String): ByteArray = ByteArray(4) + tag.toByteArray(Charsets.US_ASCII)

    /** HAP 帧 nonce：4 字节 0 + 8 字节小端计数器 */
    fun counterNonce(counter: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0..7) n[4 + i] = ((counter ushr (8 * i)) and 0xFF).toByte()
        return n
    }

    fun x25519KeyPair(): Pair<ByteArray, ByteArray> {
        val sk = ByteArray(32)
        val pk = ByteArray(32)
        X25519.generatePrivateKey(rng, sk)
        X25519.generatePublicKey(sk, 0, pk, 0)
        return sk to pk
    }

    fun x25519Shared(sk: ByteArray, peerPk: ByteArray): ByteArray {
        val out = ByteArray(32)
        X25519.scalarMult(sk, 0, peerPk, 0, out, 0)
        return out
    }

    fun ed25519KeyPair(): Pair<ByteArray, ByteArray> {
        val sk = ByteArray(32)
        val pk = ByteArray(32)
        Ed25519.generatePrivateKey(rng, sk)
        Ed25519.generatePublicKey(sk, 0, pk, 0)
        return sk to pk
    }

    fun ed25519Sign(sk: ByteArray, msg: ByteArray): ByteArray {
        val sig = ByteArray(64)
        Ed25519.sign(sk, 0, msg, 0, msg.size, sig, 0)
        return sig
    }

    // ------------------------------ TLV8 ------------------------------

    fun tlvEncode(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ArrayList<Byte>()
        for ((tag, value) in items) {
            var off = 0
            while (value.size - off > 255) {
                out.add(tag.toByte())
                out.add(255.toByte())
                for (i in 0 until 255) out.add(value[off + i])
                off += 255
            }
            val left = value.size - off
            out.add(tag.toByte())
            out.add(left.toByte())
            for (i in 0 until left) out.add(value[off + i])
        }
        return out.toByteArray()
    }

    fun tlvDecode(data: ByteArray): Map<Int, ByteArray> {
        val res = LinkedHashMap<Int, ByteArray>()
        var ptr = 0
        while (ptr + 1 < data.size) {
            val tag = data[ptr].toInt() and 0xFF
            val len = data[ptr + 1].toInt() and 0xFF
            ptr += 2
            if (ptr + len > data.size) break
            val value = data.copyOfRange(ptr, ptr + len)
            res[tag] = (res[tag] ?: ByteArray(0)) + value
            ptr += len
        }
        return res
    }

    // ------------------------------ SRP6a 客户端 ------------------------------

    /** RFC 5054 3072 位 MODP 群 */
    private const val N_HEX =
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
        "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
        "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
        "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
        "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9" +
        "DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
        "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B" +
        "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31" +
        "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"

    private fun minimalBytes(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
    }

    private fun pad(n: BigInteger, len: Int): ByteArray {
        val b = minimalBytes(n)
        if (b.size >= len) return b
        return ByteArray(len - b.size) + b
    }

    /**
     * HAP transient 配对客户端：用户名 "Pair-Setup"，PIN "3939"。
     * 用法：startAuth() 取 A → processChallenge(salt, B) 取客户端证明 M1 →
     * verifySession(服务器证明) → sessionKey 即 64 字节共享密钥。
     */
    class SrpClient {
        private val n = BigInteger(1, hexToBytes(N_HEX))
        private val g = BigInteger.valueOf(5)
        private val nLen = 384
        private val a = BigInteger(256, rng)
        private val pubA = g.modPow(a, n)
        private val bytesA = minimalBytes(pubA)
        private var k: ByteArray = ByteArray(0)
        private var hamk: ByteArray = ByteArray(0)
        var sessionKey: ByteArray = ByteArray(0)
            private set

        fun startAuth(): ByteArray = bytesA

        fun processChallenge(salt: ByteArray, bytesB: ByteArray): ByteArray {
            val b = BigInteger(1, bytesB)
            // SRP 要求 B mod n != 0（B 为 n 的倍数同样非法），仅判 B!=0 不够
            require(b.mod(n).signum() != 0) { "SRP 服务器公钥模 n 为 0" }
            val kNum = BigInteger(1, sha512(pad(n, nLen), pad(g, nLen)))
            val u = BigInteger(1, sha512(pad(pubA, nLen), pad(b, nLen)))
            require(u.signum() != 0) { "SRP u 为 0" }
            val inner = sha512("Pair-Setup:3939".toByteArray(Charsets.US_ASCII))
            val x = BigInteger(1, sha512(salt, inner))
            val v = g.modPow(x, n)
            val base = b.subtract(kNum.multiply(v)).mod(n)
            val s = base.modPow(a.add(u.multiply(x)), n)
            k = sha512(minimalBytes(s))
            sessionKey = k
            val hN = sha512(minimalBytes(n))
            val hG = sha512(minimalBytes(g))
            val hXor = ByteArray(hN.size) { (hN[it].toInt() xor hG[it].toInt()).toByte() }
            val hI = sha512("Pair-Setup".toByteArray(Charsets.US_ASCII))
            val m = sha512(hXor, hI, salt, bytesA, bytesB, k)
            hamk = sha512(bytesA, m, k)
            return m
        }

        fun verifySession(serverProof: ByteArray): Boolean =
            serverProof.size == hamk.size && MessageDigest.isEqual(serverProof, hamk)
    }

    fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
        return out
    }
}