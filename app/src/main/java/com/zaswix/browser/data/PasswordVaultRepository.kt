package com.zaswix.browser.data

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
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
import java.io.FileOutputStream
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

enum class VaultState {
    READY,
    UNREADABLE,
}

sealed interface VaultReadOutcome {
    data object Missing : VaultReadOutcome
    data class Success(val logins: List<SavedLogin>) : VaultReadOutcome
    data class Unreadable(val cause: Throwable) : VaultReadOutcome
}

/**
 * Abstraction over AES-GCM key lookup/creation so unit tests can supply a software key
 * or a failing key provider without requiring AndroidKeyStore.
 */
fun interface VaultKeyProvider {
    fun getOrCreateSecretKey(): SecretKey
}

/**
 * Local password vault encrypted at rest with a hardware-backed (where supported) Android Keystore
 * AES-256-GCM key. Only the IV + authenticated ciphertext is ever written to disk (zaswix_vault.enc);
 * no plaintext credentials are stored in files, preferences, or logs.
 */
class PasswordVaultRepository internal constructor(
    private val filesDir: File,
    private val keyProvider: VaultKeyProvider = defaultAndroidKeyStoreProvider(),
    private val hostExtractor: (String) -> String = ::normalizeHost,
) {
    constructor(context: Context) : this(
        filesDir = context.applicationContext.filesDir,
    )

    private val vaultFile = File(filesDir, VAULT_FILE_NAME)
    private val backupFile = File(filesDir, VAULT_BACKUP_FILE_NAME)
    private val lastKnownGoodFile = File(filesDir, VAULT_LAST_KNOWN_GOOD_FILE_NAME)
    private val mutex = Mutex()
    private var hasAttemptedLoad = false

    private val _logins = MutableStateFlow<List<SavedLogin>>(emptyList())
    val logins: StateFlow<List<SavedLogin>> = _logins.asStateFlow()

    private val _vaultState = MutableStateFlow(VaultState.READY)
    val vaultState: StateFlow<VaultState> = _vaultState.asStateFlow()

    suspend fun loadAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadFromDiskLocked()
        }
    }

    suspend fun findMatchingLogins(domainOrOrigin: String): List<SavedLogin> = withContext(Dispatchers.IO) {
        val targetHost = hostExtractor(domainOrOrigin)
        if (targetHost.isEmpty()) return@withContext emptyList()
        mutex.withLock {
            if (!hasAttemptedLoad || (_logins.value.isEmpty() && vaultFile.exists() && _vaultState.value != VaultState.UNREADABLE)) {
                loadFromDiskLocked()
            }
            if (_vaultState.value == VaultState.UNREADABLE) {
                return@withContext emptyList()
            }
            _logins.value.filter { entry ->
                val entryHost = hostExtractor(entry.origin)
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
    ): Result<SavedLogin> = withContext(Dispatchers.IO) {
        val cleanOrigin = origin.trim()
        val cleanUser = username.trim()
        val now = System.currentTimeMillis()
        mutex.withLock {
            // Ensure disk state is inspected before any write so a corrupt vault can never be overwritten
            // by a write racing ahead of initial loadAll().
            if (!hasAttemptedLoad) {
                loadFromDiskLocked()
            }
            if (_vaultState.value == VaultState.UNREADABLE) {
                return@withContext Result.failure(IllegalStateException("Vault is unreadable; writes are blocked"))
            }

            val current = _logins.value
            val existingIndex = current.indexOfFirst { existing ->
                (!id.isNullOrBlank() && existing.id == id) ||
                    (
                        hostExtractor(existing.origin).equals(hostExtractor(cleanOrigin), ignoreCase = true) &&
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
            val writeResult = writeEncryptedLoginsLocked(next)
            if (writeResult.isFailure) {
                return@withContext Result.failure(
                    writeResult.exceptionOrNull() ?: IllegalStateException("Could not write vault"),
                )
            }
            // Only publish updated in-memory logins after durable encrypted persistence succeeds.
            _logins.value = next
            Result.success(saved)
        }
    }

    suspend fun updateLogin(
        id: String,
        username: String,
        password: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!hasAttemptedLoad) {
                loadFromDiskLocked()
            }
            if (_vaultState.value == VaultState.UNREADABLE) {
                return@withContext Result.failure(IllegalStateException("Vault is unreadable; writes are blocked"))
            }

            val current = _logins.value
            val index = current.indexOfFirst { it.id == id }
            if (index == -1) return@withContext Result.success(Unit)
            val updated = current[index].copy(
                username = username.trim(),
                password = password,
                updatedAt = System.currentTimeMillis(),
            )
            val next = current.toMutableList().apply { set(index, updated) }
            val writeResult = writeEncryptedLoginsLocked(next)
            if (writeResult.isSuccess) {
                _logins.value = next
            }
            writeResult
        }
    }

    suspend fun deleteLogin(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!hasAttemptedLoad) {
                loadFromDiskLocked()
            }
            if (_vaultState.value == VaultState.UNREADABLE) {
                return@withContext Result.failure(IllegalStateException("Vault is unreadable; writes are blocked"))
            }

            val next = _logins.value.filterNot { it.id == id }
            val writeResult = writeEncryptedLoginsLocked(next)
            if (writeResult.isSuccess) {
                _logins.value = next
            }
            writeResult
        }
    }

    /**
     * Deletes ONLY the current vault file so the user can start fresh after an unrecoverable
     * KeyStore/corruption error, while preserving zaswix_vault.enc.bak for forensic/manual recovery.
     */
    suspend fun resetVault(): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                if (vaultFile.exists() && !vaultFile.delete()) {
                    throw IllegalStateException("Failed to delete current vault file")
                }
                hasAttemptedLoad = true
                _logins.value = emptyList()
                _vaultState.value = VaultState.READY
            }
        }
    }

    /**
     * Merges restored logins from an encrypted backup in memory and persists a single atomic
     * Keystore-encrypted write. Never logs or writes plaintext credentials.
     */
    suspend fun importLogins(candidates: List<SavedLogin>): Result<Int> = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext Result.success(0)
        mutex.withLock {
            if (!hasAttemptedLoad) {
                loadFromDiskLocked()
            }
            if (_vaultState.value == VaultState.UNREADABLE) {
                return@withContext Result.failure(IllegalStateException("Vault is unreadable; writes are blocked"))
            }
            val current = _logins.value.toMutableList()
            var changed = 0
            for (candidate in candidates) {
                val origin = candidate.origin.trim()
                if (origin.isEmpty() || candidate.password.isEmpty()) continue
                val cleanUser = candidate.username.trim()
                val existingIndex = current.indexOfFirst {
                    hostExtractor(it.origin) == hostExtractor(origin) && it.username == cleanUser
                }
                if (existingIndex >= 0) {
                    val existing = current[existingIndex]
                    if (existing.password != candidate.password && candidate.updatedAt >= existing.updatedAt) {
                        current[existingIndex] = existing.copy(
                            password = candidate.password,
                            formActionOrigin = candidate.formActionOrigin ?: existing.formActionOrigin,
                            httpRealm = candidate.httpRealm ?: existing.httpRealm,
                            updatedAt = candidate.updatedAt,
                        )
                        changed++
                    }
                } else {
                    current.add(
                        0,
                        candidate.copy(
                            id = candidate.id.ifBlank { UUID.randomUUID().toString() },
                            origin = origin,
                            username = cleanUser,
                        ),
                    )
                    changed++
                }
            }
            if (changed == 0) return@withContext Result.success(0)
            val writeResult = writeEncryptedLoginsLocked(current)
            if (writeResult.isSuccess) {
                _logins.value = current
                Result.success(changed)
            } else {
                Result.failure(writeResult.exceptionOrNull() ?: IllegalStateException("Could not write vault"))
            }
        }
    }

    private fun loadFromDiskLocked() {
        hasAttemptedLoad = true
        when (val outcome = readEncryptedLoginsLocked()) {
            VaultReadOutcome.Missing -> {
                _vaultState.value = VaultState.READY
                _logins.value = emptyList()
            }

            is VaultReadOutcome.Success -> {
                _vaultState.value = VaultState.READY
                _logins.value = outcome.logins
            }

            is VaultReadOutcome.Unreadable -> {
                // Preserve the first unreadable copy in .bak (never overwrite an existing .bak)
                // and lock out all writes until the user retries successfully or explicitly resets.
                preserveCorruptBackupIfAbsent()
                _vaultState.value = VaultState.UNREADABLE
                _logins.value = emptyList()
            }
        }
    }

    private fun preserveCorruptBackupIfAbsent() {
        if (!vaultFile.exists() || backupFile.exists()) return
        runCatching {
            vaultFile.parentFile?.mkdirs()
            val tmpBak = File(filesDir, "$VAULT_BACKUP_FILE_NAME.tmp")
            vaultFile.copyTo(tmpBak, overwrite = true)
            if (!tmpBak.renameTo(backupFile)) {
                vaultFile.copyTo(backupFile, overwrite = false)
                tmpBak.delete()
            }
        }
    }

    internal fun readEncryptedLoginsLocked(): VaultReadOutcome {
        if (!vaultFile.exists()) return VaultReadOutcome.Missing
        return try {
            val payload = vaultFile.readBytes()
            val logins = decryptVaultPayload(payload, keyProvider)
            VaultReadOutcome.Success(logins)
        } catch (error: Throwable) {
            VaultReadOutcome.Unreadable(error)
        }
    }

    private fun writeEncryptedLoginsLocked(items: List<SavedLogin>): Result<Unit> {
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
        return runCatching {
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            // Let Android Keystore generate a fresh random 12-byte IV on every write for GCM safety.
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateSecretKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)

            val outputBytes = ByteBuffer.allocate(4 + iv.size + ciphertext.size)
                .putInt(iv.size)
                .put(iv)
                .put(ciphertext)
                .array()

            // Write atomically via temp file + rename so we control .bak ourselves (AtomicFile uses
            // "<name>.bak" internally and would otherwise overwrite/consume our corrupt-vault backup).
            writeFileAtomically(vaultFile, outputBytes)
            // Keep one last-known-good encrypted copy after every successful primary write.
            runCatching { writeFileAtomically(lastKnownGoodFile, outputBytes) }
            Unit
        }
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { stream ->
            stream.write(bytes)
            stream.flush()
            runCatching { stream.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists() && !target.delete()) {
                tmp.delete()
                throw IllegalStateException("Could not replace target vault file")
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IllegalStateException("Could not rename temp vault file")
            }
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "zaswix_password_vault_aes_gcm"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        internal const val VAULT_FILE_NAME = "zaswix_vault.enc"
        internal const val VAULT_BACKUP_FILE_NAME = "zaswix_vault.enc.bak"
        internal const val VAULT_LAST_KNOWN_GOOD_FILE_NAME = "zaswix_vault.enc.bak2"

        internal fun decryptVaultPayload(
            payload: ByteArray,
            keyProvider: VaultKeyProvider,
        ): List<SavedLogin> {
            if (payload.size <= GCM_IV_LENGTH_BYTES + 4) {
                throw IllegalArgumentException("Vault payload truncated")
            }

            val buffer = ByteBuffer.wrap(payload)
            val ivLength = buffer.int
            if (ivLength <= 0 || ivLength > 32 || payload.size <= 4 + ivLength) {
                throw IllegalArgumentException("Invalid vault IV header")
            }
            val iv = ByteArray(ivLength)
            buffer.get(iv)
            val ciphertext = ByteArray(buffer.remaining())
            buffer.get(ciphertext)

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                keyProvider.getOrCreateSecretKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv),
            )
            val plaintextBytes = cipher.doFinal(ciphertext)
            val json = JSONArray(String(plaintextBytes, StandardCharsets.UTF_8))
            return buildList {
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
        }

        private fun defaultAndroidKeyStoreProvider(): VaultKeyProvider = VaultKeyProvider {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@VaultKeyProvider existing

            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()

            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
                init(spec)
                generateKey()
            }
        }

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
