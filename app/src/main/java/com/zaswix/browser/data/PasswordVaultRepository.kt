package com.zaswix.browser.data

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SavedLogin(
    val id: String = UUID.randomUUID().toString(),
    val origin: String,
    val formActionOrigin: String? = null,
    val httpRealm: String? = null,
    val username: String,
    val password: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * Local password vault encrypted at rest with a hardware-backed (where supported) Android Keystore
 * AES-256-GCM key. Only the IV + authenticated ciphertext is ever written to disk (zaswix_vault.enc);
 * no plaintext credentials are stored in files, preferences, or logs.
 */
class PasswordVaultRepository(context: Context) {

    private val vaultFile = AtomicFile(File(context.applicationContext.filesDir, VAULT_FILE_NAME))
    private val mutex = Mutex()

    private val _logins = MutableStateFlow<List<SavedLogin>>(emptyList())
    val logins: StateFlow<List<SavedLogin>> = _logins.asStateFlow()

    suspend fun loadAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            _logins.value = readEncryptedLoginsLocked()
        }
    }

    suspend fun findMatchingLogins(domainOrOrigin: String): List<SavedLogin> = withContext(Dispatchers.IO) {
        val targetHost = normalizeHost(domainOrOrigin)
        if (targetHost.isEmpty()) return@withContext emptyList()
        mutex.withLock {
            if (_logins.value.isEmpty() && vaultFile.baseFile.exists()) {
                _logins.value = readEncryptedLoginsLocked()
            }
            _logins.value.filter { entry ->
                val entryHost = normalizeHost(entry.origin)
                entryHost.equals(targetHost, ignoreCase = true) ||
                    entryHost.endsWith(".$targetHost", ignoreCase = true) ||
                    targetHost.endsWith(".$entryHost", ignoreCase = true)
            }
        }
    }

    suspend fun upsertLogin(
        id: String?,
        origin: String,
        formActionOrigin: String?,
        httpRealm: String?,
        username: String,
        password: String,
    ): SavedLogin = withContext(Dispatchers.IO) {
        val cleanOrigin = origin.trim()
        val cleanUser = username.trim()
        val now = System.currentTimeMillis()
        mutex.withLock {
            val current = _logins.value
            val existingIndex = current.indexOfFirst { existing ->
                (!id.isNullOrBlank() && existing.id == id) ||
                    (
                        normalizeHost(existing.origin).equals(normalizeHost(cleanOrigin), ignoreCase = true) &&
                            existing.username.equals(cleanUser, ignoreCase = true)
                        )
            }
            val saved = if (existingIndex >= 0) {
                val existing = current[existingIndex]
                existing.copy(
                    origin = cleanOrigin.ifBlank { existing.origin },
                    formActionOrigin = formActionOrigin ?: existing.formActionOrigin,
                    httpRealm = httpRealm ?: existing.httpRealm,
                    username = cleanUser,
                    password = password,
                    updatedAt = now,
                )
            } else {
                SavedLogin(
                    id = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                    origin = cleanOrigin,
                    formActionOrigin = formActionOrigin,
                    httpRealm = httpRealm,
                    username = cleanUser,
                    password = password,
                    createdAt = now,
                    updatedAt = now,
                )
            }
            val next = if (existingIndex >= 0) {
                current.toMutableList().apply { set(existingIndex, saved) }
            } else {
                listOf(saved) + current
            }
            _logins.value = next
            writeEncryptedLoginsLocked(next)
            saved
        }
    }

    suspend fun updateLogin(
        id: String,
        username: String,
        password: String,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _logins.value
            val index = current.indexOfFirst { it.id == id }
            if (index == -1) return@withLock
            val updated = current[index].copy(
                username = username.trim(),
                password = password,
                updatedAt = System.currentTimeMillis(),
            )
            val next = current.toMutableList().apply { set(index, updated) }
            _logins.value = next
            writeEncryptedLoginsLocked(next)
        }
    }

    suspend fun deleteLogin(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = _logins.value.filterNot { it.id == id }
            _logins.value = next
            writeEncryptedLoginsLocked(next)
        }
    }

    private fun readEncryptedLoginsLocked(): List<SavedLogin> {
        if (!vaultFile.baseFile.exists()) return emptyList()
        return runCatching {
            val payload = vaultFile.readFully()
            if (payload.size <= GCM_IV_LENGTH_BYTES + 4) return emptyList()

            val buffer = ByteBuffer.wrap(payload)
            val ivLength = buffer.int
            if (ivLength <= 0 || ivLength > 32 || payload.size <= 4 + ivLength) {
                return emptyList()
            }
            val iv = ByteArray(ivLength)
            buffer.get(iv)
            val ciphertext = ByteArray(buffer.remaining())
            buffer.get(ciphertext)

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateSecretKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv),
            )
            val plaintextBytes = cipher.doFinal(ciphertext)
            val json = JSONArray(String(plaintextBytes, StandardCharsets.UTF_8))
            buildList {
                for (i in 0 until json.length()) {
                    val obj = json.optJSONObject(i) ?: continue
                    val origin = obj.optString("origin").trim()
                    val password = obj.optString("password")
                    if (origin.isEmpty() || password.isEmpty()) continue
                    add(
                        SavedLogin(
                            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                            origin = origin,
                            formActionOrigin = obj.optString("formActionOrigin").takeIf { it.isNotBlank() },
                            httpRealm = obj.optString("httpRealm").takeIf { it.isNotBlank() },
                            username = obj.optString("username"),
                            password = password,
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeEncryptedLoginsLocked(items: List<SavedLogin>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("origin", item.origin)
                    .put("formActionOrigin", item.formActionOrigin.orEmpty())
                    .put("httpRealm", item.httpRealm.orEmpty())
                    .put("username", item.username)
                    .put("password", item.password)
                    .put("createdAt", item.createdAt)
                    .put("updatedAt", item.updatedAt),
            )
        }

        val plaintext = array.toString().toByteArray(StandardCharsets.UTF_8)
        runCatching {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            // Let Android Keystore generate a fresh random 12-byte IV on every write for GCM safety.
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)

            val outputBytes = ByteBuffer.allocate(4 + iv.size + ciphertext.size)
                .putInt(iv.size)
                .put(iv)
                .put(ciphertext)
                .array()

            val stream = vaultFile.startWrite()
            try {
                stream.write(outputBytes)
                stream.flush()
                vaultFile.finishWrite(stream)
            } catch (e: Throwable) {
                vaultFile.failWrite(stream)
                throw e
            }
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "zaswix_password_vault_aes_gcm"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val VAULT_FILE_NAME = "zaswix_vault.enc"

        fun normalizeHost(originOrDomain: String): String {
            val trimmed = originOrDomain.trim()
            if (trimmed.isEmpty()) return ""
            val parsedHost = runCatching { Uri.parse(trimmed).host }.getOrNull()
            return (parsedHost?.takeIf { it.isNotBlank() } ?: trimmed)
                .lowercase()
                .removePrefix("www.")
        }
    }
}
