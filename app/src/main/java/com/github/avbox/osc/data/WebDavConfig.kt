package com.github.avbox.osc.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64

import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys

import java.security.KeyStore

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * WebDAV 备份配置。
 *
 * [password] 只保存在内存里，落盘时由 [WebDavStore] 用 Android Keystore 的 AES-GCM 密钥加密。
 */
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val remoteDir: String = KVKeys.WEBDAV_DIR_DEFAULT,
    val autoClean: Boolean = KVKeys.WEBDAV_AUTO_CLEAN_DEFAULT,
) {
    val isConfigured: Boolean
        get() = url.isNotBlank()
}

/** 读写 WebDAV 配置。所有键都以 [KVKeys.WEBDAV_PREFIX] 开头，不随整包备份迁移。 */
object WebDavStore {

    fun load(): WebDavConfig = WebDavConfig(
        url = KV.get<String>(KVKeys.WEBDAV_URL, ""),
        username = KV.get<String>(KVKeys.WEBDAV_USER, ""),
        password = WebDavSecret.reveal(KV.get<String>(KVKeys.WEBDAV_PASSWORD, "")),
        remoteDir = KV.get<String>(KVKeys.WEBDAV_DIR, KVKeys.WEBDAV_DIR_DEFAULT),
        autoClean = KV.get<Boolean>(KVKeys.WEBDAV_AUTO_CLEAN, KVKeys.WEBDAV_AUTO_CLEAN_DEFAULT),
    )

    fun save(config: WebDavConfig) {
        KV.put(KVKeys.WEBDAV_URL, config.url.trim())
        KV.put(KVKeys.WEBDAV_USER, config.username.trim())
        KV.put(KVKeys.WEBDAV_PASSWORD, WebDavSecret.conceal(config.password))
        KV.put(KVKeys.WEBDAV_DIR, normalizeDir(config.remoteDir))
        KV.put(KVKeys.WEBDAV_AUTO_CLEAN, config.autoClean)
        KV.sync()
    }

    fun setAutoClean(enabled: Boolean) {
        KV.put(KVKeys.WEBDAV_AUTO_CLEAN, enabled)
        KV.sync()
    }

    /** 去掉首尾斜杠，空值回落到默认目录。 */
    fun normalizeDir(dir: String): String {
        val trimmed = dir.trim().trim('/')
        return if (trimmed.isEmpty()) KVKeys.WEBDAV_DIR_DEFAULT else trimmed
    }
}

/**
 * 口令加解密。密钥托管在 AndroidKeyStore，不落地；
 * Keystore 不可用时退化为 Base64 存储（仅避免明文直出，不作为安全承诺）。
 */
private object WebDavSecret {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "avbox_webdav_secret"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val PREFIX_CIPHER = "enc1:"
    private const val PREFIX_PLAIN = "raw1:"

    fun conceal(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val payload = ByteArray(iv.size + body.size)
            System.arraycopy(iv, 0, payload, 0, iv.size)
            System.arraycopy(body, 0, payload, iv.size, body.size)
            PREFIX_CIPHER + Base64.encodeToString(payload, Base64.NO_WRAP)
        } catch (e: Throwable) {
            AppLog.e("webdav-secret conceal-failed " + e.message)
            PREFIX_PLAIN + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun reveal(stored: String): String {
        if (stored.isEmpty()) return ""
        return try {
            when {
                stored.startsWith(PREFIX_CIPHER) -> {
                    val payload = Base64.decode(stored.substring(PREFIX_CIPHER.length), Base64.NO_WRAP)
                    if (payload.size <= IV_BYTES) return ""
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        secretKey(),
                        GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES),
                    )
                    String(cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES), Charsets.UTF_8)
                }
                stored.startsWith(PREFIX_PLAIN) ->
                    String(Base64.decode(stored.substring(PREFIX_PLAIN.length), Base64.NO_WRAP), Charsets.UTF_8)
                else -> stored
            }
        } catch (e: Throwable) {
            AppLog.e("webdav-secret reveal-failed " + e.message)
            ""
        }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }
}
