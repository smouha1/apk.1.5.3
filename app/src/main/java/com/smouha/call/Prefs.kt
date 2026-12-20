package com.smouha.call

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONArray
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persistent preferences with AndroidKeyStore AES-256-GCM encryption for paired session tokens.
 */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("smouha_call", Context.MODE_PRIVATE)

    var deviceId: String
        get() {
            var id = sp.getString("device_id", null)
            if (id.isNullOrBlank()) {
                id = "sm-" + UUID.randomUUID().toString().substring(0, 8)
                sp.edit().putString("device_id", id).apply()
            }
            return id
        }
        set(v) = sp.edit().putString("device_id", v).apply()

    var deviceName: String
        get() = sp.getString("device_name", null)?.takeIf { it.isNotBlank() } ?: "ds60-phone1"
        set(v) = sp.edit().putString("device_name", v.trim().ifEmpty { "ds60-phone1" }).apply()

    var sessionToken: String?
        get() = sessionTokens().firstOrNull()
        set(v) {
            if (v.isNullOrBlank()) {
                sp.edit().remove("session_token").remove("session_tokens").apply()
            } else {
                addSessionToken(v)
            }
        }

    fun sessionTokens(): List<String> {
        val out = LinkedHashSet<String>()
        val rawArr = sp.getString("session_tokens", null)
        if (!rawArr.isNullOrBlank()) {
            val plainJson = decryptIfNeeded(rawArr)
            try {
                val arr = JSONArray(plainJson)
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) out.add(t)
                }
            } catch (_: Exception) {
            }
            // Transparently migrate plaintext JSON array to encrypted form
            if (!rawArr.startsWith(ENC_PREFIX) && out.isNotEmpty()) {
                persistTokenList(out.toList())
            }
        }
        val legacy = sp.getString("session_token", null)?.let { decryptIfNeeded(it).trim() }
        if (!legacy.isNullOrEmpty()) out.add(legacy)
        return out.toList()
    }

    fun addSessionToken(token: String) {
        val clean = token.trim()
        if (clean.isEmpty()) return
        val list = ArrayList<String>()
        list.add(clean)
        for (existing in sessionTokens()) {
            if (existing != clean && list.size < MAX_PAIRED_PCS) {
                list.add(existing)
            }
        }
        persistTokenList(list)
    }

    private fun persistTokenList(list: List<String>) {
        val arr = JSONArray()
        for (t in list) arr.put(t)
        val encryptedArr = encryptValue(arr.toString())
        val encryptedPrimary = list.firstOrNull()?.let { encryptValue(it) }
        sp.edit()
            .putString("session_tokens", encryptedArr)
            .putString("session_token", encryptedPrimary)
            .apply()
    }

    fun hasPairedSession(): Boolean = sessionTokens().isNotEmpty()

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", true)
        set(v) = sp.edit().putBoolean("auto_start", v).apply()

    /** Theme mode: MODE_NIGHT_FOLLOW_SYSTEM | MODE_NIGHT_NO | MODE_NIGHT_YES */
    var themeMode: Int
        get() = sp.getInt("theme_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        set(v) = sp.edit().putInt("theme_mode", v).apply()

    private fun getOrCreateAesKey(): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            keyGen.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptValue(plain: String): String {
        val key = getOrCreateAesKey() ?: return plain
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            plain
        }
    }

    private fun decryptIfNeeded(stored: String): String {
        if (!stored.startsWith(ENC_PREFIX)) return stored
        val key = getOrCreateAesKey() ?: return ""
        return try {
            val raw = Base64.decode(stored.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            if (raw.size <= GCM_IV_LEN) return ""
            val iv = raw.copyOfRange(0, GCM_IV_LEN)
            val ct = raw.copyOfRange(GCM_IV_LEN, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        const val PORT = 8765
        const val VERSION = "1.7.0"
        const val BRAND_TAG = "ds60ashrafamin"
        private const val MAX_PAIRED_PCS = 6
        private const val KEY_ALIAS = "smouha_call_token_aes_v1"
        private const val ENC_PREFIX = "enc:v1:"
        private const val GCM_IV_LEN = 12
    }
}
