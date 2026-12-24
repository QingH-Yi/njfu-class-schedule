package com.njfu.schedule

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.widget.Toast
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keystore-backed storage. Never downgrade to unencrypted credentials when the device key is unavailable. */
internal object CampusVault {
    private const val alias = "njfu.campus.v1"
    private fun storage(ctx: Context) = ctx.getSharedPreferences("campus_vault", Context.MODE_PRIVATE)
    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    fun save(ctx: Context, name: String, text: String?) {
        if (text == null) {
            storage(ctx).edit().remove(name).apply()
            return
        }
        if (!trySave(ctx, name, text)) {
            storage(ctx).edit().remove(name).apply()
            Toast.makeText(ctx, "设备加密存储不可用，敏感信息仅本次有效", Toast.LENGTH_SHORT).show()
        }
    }

    // Profile edits can be retried. Leave the previous encrypted value intact on failure.
    fun trySave(ctx: Context, name: String, text: String): Boolean =
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(name.toByteArray())
            val bytes = cipher.iv + cipher.doFinal(text.toByteArray())
            storage(ctx).edit().putString(name, Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
            true
        } catch (_: Exception) {
            false
        }

    fun load(ctx: Context, name: String): String? {
        val saved = storage(ctx).getString(name, null) ?: return null
        return runCatching {
            val bytes = Base64.decode(saved, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
        }.getOrNull()
    }
}
