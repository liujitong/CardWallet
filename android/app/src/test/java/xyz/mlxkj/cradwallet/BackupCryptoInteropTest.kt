package xyz.mlxkj.cradwallet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.backup.BackupCrypto
import java.io.File

/**
 * 跨端互操作：证明 Android 与 PC 端的 `CWBACKUP3` 实现能互相读懂对方的文件。
 *
 * 这不是「同一份代码自己跟自己对」的自娱自乐——PC 端是 Python( cryptography )，
 * 与这里的 javax.crypto 是两套独立实现。只有真的交换过文件才能说兼容。
 *
 * 两个方向：
 *  * **导出**（本测试的默认行为）：把 `interop-plain.db` 加密后写到
 *    `app/build/interop/android-generated.cwbackup`，供 PC 侧 pytest 解密比对。
 *  * **导入**：若 `resources/pc-generated.cwbackup` 存在（由
 *    `pc/tools/interop_fixture.py prepare` 生成），则解密并与明文逐字节比对。
 *
 * 明文夹具由同一个 Python 工具生成，内容是确定的（固定 schema + 固定几行），
 * 所以「逐字节相等」是个有效断言。
 */
class BackupCryptoInteropTest {

    private val password = "interop-test-password"
    private val plainName = "interop-plain.db"
    private val pcGeneratedName = "pc-generated.cwbackup"

    private fun resource(name: String): File? {
        val url = javaClass.classLoader?.getResource(name) ?: return null
        // 用 toURI() 而不是 url.path——路径含空格或中文时 url.path 会带 %20 之类
        // 的转义，直接 File() 会找不到文件。
        val file = try {
            File(url.toURI())
        } catch (e: Exception) {
            File(url.path)
        }
        return file.takeIf { it.exists() }
    }

    private fun exportDir(): File =
        File(File(System.getProperty("user.dir"), "build"), "interop").apply { mkdirs() }

    @Test
    fun exportsAndroidBackupForPcSideToDecrypt() {
        val plain = resource(plainName)
        assumeTrue("缺少明文夹具 $plainName，先跑 pc/tools/interop_fixture.py prepare", plain != null)

        val target = File(exportDir(), "android-generated.cwbackup")
        BackupCrypto.encrypt(plain!!, target, password.toCharArray())

        assertTrue("导出的备份为空", target.length() > 0)
        // 头 9 字节必须是 magic，且明文内容不能出现在密文里
        val bytes = target.readBytes()
        assertArrayEquals(
            "CWBACKUP3".toByteArray(Charsets.US_ASCII),
            bytes.copyOfRange(0, 9)
        )
        val asLatin1 = bytes.toString(Charsets.ISO_8859_1)
        assertTrue("密文里泄漏了明文", !asLatin1.contains("interop-marker"))

        println("INTEROP_EXPORT=${target.absolutePath}")
    }

    @Test
    fun exportsBackupWithNonDefaultIterationCount() {
        // 迭代次数写在文件头里，PC 侧应当按文件里记的值算，而不是硬编码 210000。
        // 这里生成一份「非默认参数」的文件，逼 PC 侧真的去读头。
        val plain = resource(plainName)
        assumeTrue("缺少明文夹具 $plainName", plain != null)

        val custom = File(exportDir(), "android-generated-custom-kdf.cwbackup")
        val bytes = buildBackupWithIterations(plain!!, password, iterations = 150_000)
        custom.writeBytes(bytes)

        assertEquals(150_000, readIterations(bytes))
        println("INTEROP_EXPORT_CUSTOM=${custom.absolutePath}")
    }

    @Test
    fun decryptsBackupProducedByPcSide() {
        val encrypted = resource(pcGeneratedName)
        val plain = resource(plainName)
        assumeTrue("缺少 $pcGeneratedName，先跑 pc/tools/interop_fixture.py prepare",
            encrypted != null && plain != null)

        val restored = File.createTempFile("interop-restored", ".db")
        try {
            BackupCrypto.decrypt(encrypted!!, restored, password.toCharArray())
            assertArrayEquals(
                "PC 端产出的备份解密后与明文不一致",
                plain!!.readBytes(),
                restored.readBytes()
            )
        } finally {
            restored.delete()
        }
    }

    // ------------------------------------------------------------------
    // 下面两个 helper 复刻 BackupCrypto 的写头方式，只为了造出「非默认迭代次数」
    // 的文件。BackupCrypto 本身不暴露这个参数，所以这里手写一遍——手写的部分
    // 恰好也当成对格式的一种交叉确认：如果 PC 侧能读懂，说明格式理解一致。

    private fun buildBackupWithIterations(
        plain: File,
        password: String,
        iterations: Int
    ): ByteArray {
        val magic = "CWBACKUP3".toByteArray(Charsets.US_ASCII)
        val salt = ByteArray(16) { it.toByte() }
        val iv = ByteArray(12) { (it + 1).toByte() }
        val key = deriveKey(password, salt, iterations)

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.GCMParameterSpec(128, iv)
            )
            updateAAD(magic)
        }
        val ciphertext = cipher.doFinal(plain.readBytes())
        return magic +
            byteArrayOf(
                (iterations ushr 24).toByte(), (iterations ushr 16).toByte(),
                (iterations ushr 8).toByte(), iterations.toByte()
            ) + salt + iv + ciphertext
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun readIterations(bytes: ByteArray): Int =
        ((bytes[9].toInt() and 0xFF) shl 24) or
            ((bytes[10].toInt() and 0xFF) shl 16) or
            ((bytes[11].toInt() and 0xFF) shl 8) or
            (bytes[12].toInt() and 0xFF)
}
