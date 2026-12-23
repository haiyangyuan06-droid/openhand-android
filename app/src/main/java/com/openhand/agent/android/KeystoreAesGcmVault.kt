package com.openhand.agent.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.openhand.agent.core.EndpointPolicy
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed per-origin API key vault using native AndroidKeyStore AES-256-GCM (v1.0.4).
 *
 * - Each provider origin (`scheme://host:port`) is encrypted under a distinct preference entry
 *   `origin_key::<origin>` with `origin` bound as GCM Associated Authenticated Data (AAD),
 *   so ciphertext copied across origins fails cryptographic authentication.
 * - Avoids deprecated `androidx.security.crypto` APIs for new writes while keeping a one-time
 *   migration path from v1.0.3 `openhand_secrets_encrypted`.
 * - When AndroidKeyStore is unavailable (e.g. JVM/Robolectric tests), stores keys strictly in
 *   process memory and NEVER falls back to plaintext disk storage.
 */
object KeystoreAesGcmVault {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "openhand_origin_vault_aes256_v2"
    private const val VAULT_PREFS = "openhand_keystore_vault_v2"
    private const val ENTRY_PREFIX = "origin_key::"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_LEN = 12

    private val memoryOnlyFallback = ConcurrentHashMap<String, String>()

    data class WriteResult(
        val persistedToKeystore: Boolean,
        val warning: String? = null
    )

    private fun vaultPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE)

    private fun getOrCreateKey(): Result<SecretKey> = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER)
        ks.load(null)
        val existing = ks.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return@runCatching existing

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        gen.generateKey()
    }

    fun getKeyForOrigin(context: Context, originKey: String): String {
        if (originKey.isBlank()) return ""
        val prefs = vaultPrefs(context)
        val encoded = prefs.getString("$ENTRY_PREFIX$originKey", null)
        if (encoded.isNullOrBlank()) {
            return memoryOnlyFallback[originKey].orEmpty()
        }
        return runCatching {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size <= GCM_IV_LEN) return ""
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val ct = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val key = getOrCreateKey().getOrThrow()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(originKey.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrElse {
            memoryOnlyFallback[originKey].orEmpty()
        }
    }

    fun getKeyForUrl(context: Context, rawUrl: String): String {
        val origin = EndpointPolicy.originKeyOf(rawUrl)
        return getKeyForOrigin(context, origin)
    }

    fun putKeyForOrigin(context: Context, originKey: String, rawApiKey: String): WriteResult {
        if (originKey.isBlank()) {
            return WriteResult(
                persistedToKeystore = false,
                warning = if (rawApiKey.isNotBlank()) "接口地址无效，API Key 未绑定到任何服务商源，未写入存储。" else null
            )
        }
        val clean = rawApiKey.trim()
        val prefs = vaultPrefs(context)
        if (clean.isEmpty()) {
            memoryOnlyFallback.remove(originKey)
            prefs.edit().remove("$ENTRY_PREFIX$originKey").apply()
            return WriteResult(persistedToKeystore = true)
        }

        val keyRes = getOrCreateKey()
        if (keyRes.isFailure) {
            memoryOnlyFallback[originKey] = clean
            val errName = keyRes.exceptionOrNull()?.javaClass?.simpleName ?: "KeystoreUnavailable"
            return WriteResult(
                persistedToKeystore = false,
                warning = "警告：本机 Android Keystore 不可用（$errName），为避免明文泄露仅在当前内存会话保留该服务商密钥。"
            )
        }

        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyRes.getOrThrow())
            cipher.updateAAD(originKey.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            val ct = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            val ok = prefs.edit().putString("$ENTRY_PREFIX$originKey", encoded).commit()
            if (!ok) {
                memoryOnlyFallback[originKey] = clean
                WriteResult(
                    persistedToKeystore = false,
                    warning = "警告：加密存储写入失败，仅保留本次内存会话。"
                )
            } else {
                // Verify round-trip decryption before declaring persisted
                val roundTrip = getKeyForOrigin(context, originKey)
                if (roundTrip == clean) {
                    memoryOnlyFallback.remove(originKey)
                    WriteResult(persistedToKeystore = true)
                } else {
                    memoryOnlyFallback[originKey] = clean
                    WriteResult(
                        persistedToKeystore = false,
                        warning = "警告：密钥回读校验未通过，仅保留本次内存会话。"
                    )
                }
            }
        }.getOrElse { err ->
            memoryOnlyFallback[originKey] = clean
            WriteResult(
                persistedToKeystore = false,
                warning = "警告：Android Keystore 加密异常（${err.javaClass.simpleName}），未落盘明文。"
            )
        }
    }

    fun clearOrigin(context: Context, originKey: String) {
        if (originKey.isBlank()) return
        memoryOnlyFallback.remove(originKey)
        vaultPrefs(context).edit().remove("$ENTRY_PREFIX$originKey").apply()
    }
}
