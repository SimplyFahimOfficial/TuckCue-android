package dev.tuckcue.app.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The stored key exists but cannot be unwrapped. Never "fix" this by creating a new key. */
class VaultUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Small secrets, each encrypted by a non-exportable Android Keystore AES-GCM key. */
class Vault(private val dir: File, private val alias: String = "tuckcue.wrap.v1") {

    /**
     * Returns the secret stored under [name], creating it only when [mayCreate] is true.
     * Pass false when data encrypted with the secret already exists.
     */
    @Synchronized
    fun secret(name: String, mayCreate: Boolean): ByteArray {
        load(name)?.let { return it }
        if (!mayCreate) throw VaultUnavailableException("The encryption key for '$name' is missing")
        return ByteArray(32).also { SecureRandom().nextBytes(it) }.also { store(name, it) }
    }

    /** The value stored under [name], or null if there is none. */
    @Synchronized
    fun load(name: String): ByteArray? {
        val file = File(dir, "$name.key")
        if (!file.exists()) return null
        return try {
            val bytes = file.readBytes()
            Cipher.getInstance(TRANSFORM).run {
                init(Cipher.DECRYPT_MODE, wrappingKey(create = false), GCMParameterSpec(128, bytes, 0, IV_BYTES))
                updateAAD(name.toByteArray())
                doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
            }
        } catch (e: Exception) {
            throw VaultUnavailableException("The encryption key for '$name' cannot be unlocked on this device", e)
        }
    }

    /** Encrypts [value] with the Keystore key and replaces what was stored under [name]. */
    @Synchronized
    fun store(name: String, value: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORM).apply {
            init(Cipher.ENCRYPT_MODE, wrappingKey(create = true))
            updateAAD(name.toByteArray())
        }
        val wrapped = cipher.iv + cipher.doFinal(value)
        dir.mkdirs()
        val part = File(dir, "$name.key.part")
        part.outputStream().use {
            it.write(wrapped)
            it.fd.sync()
        }
        check(part.renameTo(File(dir, "$name.key"))) { "Could not persist key" }
    }

    @Synchronized
    fun delete(name: String) {
        File(dir, "$name.key").delete()
        File(dir, "$name.key.part").delete()
    }

    private fun wrappingKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as SecretKey?)?.let { return it }
        check(create) { "Keystore entry $alias is gone" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            // No user-authentication requirement: alarms and background analysis must open the database.
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
