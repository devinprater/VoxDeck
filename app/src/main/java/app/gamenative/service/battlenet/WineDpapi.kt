package app.gamenative.service.battlenet

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A blob Wine's CryptUnprotectData accepts, made without Wine. Ported from DroidDeck's WineDpapi.
 * Wine's DPAPI derives its 3DES key from a SHA-1 of the Windows user name (with its NUL), a fixed
 * secret, the blob's salt and the caller's entropy, then expands that hash the way CryptDeriveKey
 * does (ipad/opad) when the key is longer than the hash. The fingerprint is the SHA-1 of the
 * plaintext. Only Wine reads these blobs.
 */
internal object WineDpapi {
    private val MAGIC = "Wine Crypt32 ok\u0000".toByteArray(Charsets.US_ASCII)
    private val SECRET = "I'm hunting wabbits".toByteArray(Charsets.US_ASCII)
    private const val CALG_3DES = 0x6603
    private const val CALG_SHA1 = 0x8004
    private const val KEY_BITS = 168
    private const val HASH_BITS = 160
    private val random = SecureRandom()

    fun protect(plain: ByteArray, entropy: ByteArray?, user: String, salt: ByteArray = ByteArray(16).also { random.nextBytes(it) }): ByteArray {
        val key = key(user, salt, entropy)
        val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DESede"), IvParameterSpec(ByteArray(8)))
        val encrypted = cipher.doFinal(plain)
        val fingerprint = MessageDigest.getInstance("SHA-1").digest(plain)
        val out = ByteArrayOutputStream()
        fun dword(v: Int) {
            for (i in 0 until 4) out.write(v ushr (8 * i) and 0xFF)
        }
        fun blob(b: ByteArray) {
            dword(b.size)
            out.write(b)
        }
        dword(1)
        out.write(MAGIC)
        dword(1)
        out.write(MAGIC)
        dword(0)
        blob(ByteArray(2))
        dword(CALG_3DES)
        dword(KEY_BITS)
        blob(MAGIC)
        dword(0)
        dword(CALG_SHA1)
        dword(HASH_BITS)
        blob(salt)
        blob(encrypted)
        blob(fingerprint)
        return out.toByteArray()
    }

    internal fun key(user: String, salt: ByteArray, entropy: ByteArray?): ByteArray {
        val sha = MessageDigest.getInstance("SHA-1")
        if (user.isNotEmpty()) sha.update(user.toByteArray(Charsets.US_ASCII) + 0)
        sha.update(SECRET)
        sha.update(salt)
        if (entropy != null) sha.update(entropy)
        val hash = sha.digest()
        fun pad(fill: Int): ByteArray {
            val block = ByteArray(64) { fill.toByte() }
            for (i in hash.indices) block[i] = (block[i].toInt() xor hash[i].toInt()).toByte()
            return MessageDigest.getInstance("SHA-1").digest(block)
        }
        return (pad(0x36) + pad(0x5c)).copyOf(24)
    }
}
