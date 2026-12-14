package xyz.mlxkj.cradwallet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import xyz.mlxkj.cradwallet.data.backup.BackupCrypto
import java.io.File

class BackupCryptoTest {
    @Test fun encryptedBackupRoundTripsWithoutPlaintextLeak() {
        val source = File.createTempFile("cardwallet-source", ".db")
        val encrypted = File.createTempFile("cardwallet-encrypted", ".cwbackup")
        val restored = File.createTempFile("cardwallet-restored", ".db")
        try {
            val content = "SQLite format 3\u0000private financial data".toByteArray()
            source.writeBytes(content)
            BackupCrypto.encrypt(source, encrypted, "correct horse".toCharArray())
            assertFalse(encrypted.readBytes().toString(Charsets.ISO_8859_1).contains("private financial data"))
            BackupCrypto.decrypt(encrypted, restored, "correct horse".toCharArray())
            assertArrayEquals(content, restored.readBytes())
        } finally { source.delete(); encrypted.delete(); restored.delete() }
    }

    @Test fun wrongPasswordIsRejectedAndLeavesNoDatabase() {
        val source = File.createTempFile("cardwallet-source", ".db")
        val encrypted = File.createTempFile("cardwallet-encrypted", ".cwbackup")
        val restored = File.createTempFile("cardwallet-restored", ".db")
        try {
            source.writeText("SQLite format 3\u0000test")
            BackupCrypto.encrypt(source, encrypted, "right-pass".toCharArray())
            assertThrows(IllegalArgumentException::class.java) {
                BackupCrypto.decrypt(encrypted, restored, "wrong-pass".toCharArray())
            }
            assertFalse(restored.exists())
        } finally { source.delete(); encrypted.delete(); restored.delete() }
    }
}
