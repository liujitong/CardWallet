package xyz.mlxkj.cradwallet.data.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 可由 Android 与后续 PC 客户端共同实现的加密备份格式。 */
object BackupCrypto {
    private val MAGIC = "CWBACKUP3".toByteArray(Charsets.US_ASCII)
    private const val ITERATIONS = 210_000
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12

    fun encrypt(database: File, output: File, password: CharArray) {
        require(password.size >= 8) { "备份密码至少需要8位" }
        val (salt, iv) = freshSaltAndIv()
        val key = derive(password, salt, ITERATIONS)
        try {
            DataOutputStream(output.outputStream().buffered()).use { header ->
                writeHeader(header, salt, iv)
                val cipher = gcm(Cipher.ENCRYPT_MODE, key, iv)
                CipherOutputStream(header, cipher).use { encrypted ->
                    database.inputStream().buffered().use { it.copyTo(encrypted) }
                }
            }
        } finally {
            key.encoded.fill(0)
        }
    }

    fun decrypt(input: File, database: File, password: CharArray) {
        require(password.size >= 8) { "备份密码至少需要8位" }
        DataInputStream(input.inputStream().buffered()).use { source ->
            val (key, iv) = readHeader(source, password)
            try {
                CipherInputStream(source, gcm(Cipher.DECRYPT_MODE, key, iv)).use { decrypted ->
                    database.outputStream().buffered().use { decrypted.copyTo(it) }
                }
            } catch (e: Exception) {
                database.delete()
                throw IllegalArgumentException("备份密码错误或文件已损坏", e)
            } finally {
                key.encoded.fill(0)
            }
        }
    }

    /**
     * 内存版加密，供**增量段**使用。
     *
     * 与文件版严格同格式（同样的 magic、迭代数、salt、IV、AAD），只是不落盘。
     * 段很小（最多 500 条变更），为它建临时文件纯属浪费；而两条路径共用
     * [writeHeader] / [readHeader]，格式不会各自漂移。
     */
    fun encryptBytes(plain: ByteArray, password: CharArray): ByteArray {
        require(password.size >= 8) { "备份密码至少需要8位" }
        val (salt, iv) = freshSaltAndIv()
        val key = derive(password, salt, ITERATIONS)
        try {
            val body = ByteArrayOutputStream()
            DataOutputStream(body).use { header ->
                writeHeader(header, salt, iv)
                val cipher = gcm(Cipher.ENCRYPT_MODE, key, iv)
                CipherOutputStream(header, cipher).use { it.write(plain) }
            }
            return body.toByteArray()
        } finally {
            key.encoded.fill(0)
        }
    }

    fun decryptBytes(blob: ByteArray, password: CharArray): ByteArray {
        require(password.size >= 8) { "备份密码至少需要8位" }
        val source = DataInputStream(ByteArrayInputStream(blob))
        val (key, iv) = readHeader(source, password)
        try {
            CipherInputStream(source, gcm(Cipher.DECRYPT_MODE, key, iv)).use { decrypted ->
                return decrypted.readBytes()
            }
        } catch (e: Exception) {
            // 文案与文件版一致：**不区分「密码错」与「被篡改」**，
            // 因为对攻击者来说这两条信息本身就是一次预言机。
            throw IllegalArgumentException("备份密码错误或文件已损坏", e)
        } finally {
            key.encoded.fill(0)
        }
    }

    // ------------------------------------------------------------ 内部

    private fun freshSaltAndIv(): Pair<ByteArray, ByteArray> {
        val random = SecureRandom()
        return ByteArray(SALT_SIZE).also(random::nextBytes) to
            ByteArray(IV_SIZE).also(random::nextBytes)
    }

    private fun writeHeader(out: DataOutputStream, salt: ByteArray, iv: ByteArray) {
        out.write(MAGIC); out.writeInt(ITERATIONS); out.write(salt); out.write(iv); out.flush()
    }

    private fun readHeader(source: DataInputStream, password: CharArray): Pair<SecretKeySpec, ByteArray> {
        val magic = ByteArray(MAGIC.size).also(source::readFully)
        require(magic.contentEquals(MAGIC)) { "不是 CardWallet 3.0 加密备份" }
        val iterations = source.readInt()
        require(iterations in 100_000..1_000_000) { "备份加密参数无效" }
        val salt = ByteArray(SALT_SIZE).also(source::readFully)
        val iv = ByteArray(IV_SIZE).also(source::readFully)
        return derive(password, salt, iterations) to iv
    }

    private fun gcm(mode: Int, key: SecretKeySpec, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, iv)); updateAAD(MAGIC)
        }

    private fun derive(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }
}
