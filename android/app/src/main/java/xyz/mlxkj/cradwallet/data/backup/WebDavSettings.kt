package xyz.mlxkj.cradwallet.data.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

data class WebDavSettings(
    val serverUrl: String = DEFAULT_URL,
    val username: String = "",
    val appPassword: String = "",
    val backupPassword: String = "",
    val remoteFolder: String = DEFAULT_FOLDER
) {
    val configured get() = username.isNotBlank() && appPassword.isNotBlank() && backupPassword.length >= 8
    companion object {
        const val DEFAULT_URL = "https://dav.jianguoyun.com/dav/"
        const val DEFAULT_FOLDER = "CardWallet/Backups"
    }
}

/** 非敏感字段直接落盘；两个密码由 Android Keystore 的不可导出密钥加密后保存。 */
@Singleton
class WebDavSettingsStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("card_wallet_webdav", Context.MODE_PRIVATE)
    private val secrets = KeystoreSecrets()
    private val _settings = MutableStateFlow(load())
    val settings = _settings.asStateFlow()
    val current get() = _settings.value

    fun save(value: WebDavSettings) {
        val normalized = value.copy(
            serverUrl = value.serverUrl.trim().ifBlank { WebDavSettings.DEFAULT_URL },
            username = value.username.trim(),
            remoteFolder = value.remoteFolder.trim().trim('/').ifBlank { WebDavSettings.DEFAULT_FOLDER }
        )
        prefs.edit().putString("server", normalized.serverUrl).putString("username", normalized.username)
            .putString("folder", normalized.remoteFolder)
            .putString("app_password", secrets.encrypt(normalized.appPassword))
            .putString("backup_password", secrets.encrypt(normalized.backupPassword)).apply()
        _settings.value = normalized
    }

    private fun load() = WebDavSettings(
        serverUrl = prefs.getString("server", WebDavSettings.DEFAULT_URL).orEmpty(),
        username = prefs.getString("username", "").orEmpty(),
        appPassword = secrets.decrypt(prefs.getString("app_password", "").orEmpty()),
        backupPassword = secrets.decrypt(prefs.getString("backup_password", "").orEmpty()),
        remoteFolder = prefs.getString("folder", WebDavSettings.DEFAULT_FOLDER).orEmpty()
    )
}

private class KeystoreSecrets {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(): SecretKey = (store.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator
        .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }

    fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
        }.getOrElse { throw IllegalStateException("无法安全保存密码，请重试", it) }
    }

    fun decrypt(value: String): String {
        if (value.isEmpty()) return ""
        return runCatching {
            val bytes = Base64.decode(value, Base64.NO_WRAP); val iv = bytes.copyOfRange(0, 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)))
        }.getOrDefault("")
    }
    companion object { const val ALIAS = "cardwallet_webdav_credentials_v1" }
}
