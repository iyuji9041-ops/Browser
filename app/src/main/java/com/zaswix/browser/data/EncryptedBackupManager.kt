package com.zaswix.browser.data

import android.content.Context
import android.net.Uri
import com.zaswix.browser.model.SearchEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class DecodedBackupPayload(
    val bookmarks: List<BookmarkItem>,
    val preferences: PrivacyPreferences,
    val logins: List<SavedLogin>,
)

data class BackupExportSummary(
    val bookmarksCount: Int,
    val siteSettingsCount: Int,
    val loginsCount: Int,
)

data class BackupImportSummary(
    val bookmarksImported: Int,
    val siteSettingsRestored: Int,
    val loginsImported: Int,
    val loginsSkippedVaultUnreadable: Boolean = false,
)

class InvalidBackupException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Exports and imports a single passphrase-encrypted Zaswix backup archive (.zsbk) containing
 * bookmarks, app preferences, per-site settings, and optionally saved passwords.
 * Encryption uses PBKDF2WithHmacSHA256 (600,000 iterations default, random 16-byte salt) + AES-256-GCM
 * (random 12-byte IV, authenticated header). Never logs keys, passphrases, or decrypted logins,
 * and never writes plaintext credentials to disk.
 */
object EncryptedBackupManager {

    private val MAGIC = byteArrayOf('Z'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(), 'X'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), 0x01, 0x00)
    private const val HEADER_SIZE_BYTES = 8 + 4 + 16 + 12
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    internal const val DEFAULT_KDF_ITERATIONS = 600_000
    private const val MIN_KDF_ITERATIONS = 100_000
    private const val MAX_KDF_ITERATIONS = 2_000_000
    private const val MAX_BACKUP_FILE_BYTES = 32L * 1024L * 1024L

    suspend fun exportToUri(
        context: Context,
        targetUri: Uri,
        passphrase: String,
        includePasswords: Boolean,
        bookmarkRepository: BookmarkRepository,
        preferencesStore: BrowserPreferences,
        passwordVault: PasswordVaultRepository,
    ): Result<BackupExportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPassphrase = passphrase
            if (cleanPassphrase.isEmpty()) {
                throw InvalidBackupException("Passphrase cannot be empty")
            }
            val bookmarks = bookmarkRepository.snapshotBookmarks()
            val prefs = preferencesStore.preferencesFlow.first()
            val logins = if (includePasswords && passwordVault.vaultState.value != VaultState.UNREADABLE) {
                passwordVault.loadAll()
                passwordVault.logins.value
            } else {
                emptyList()
            }

            val jsonText = encodeBackupJson(
                bookmarks = bookmarks,
                preferences = prefs,
                logins = logins,
            )
            val plainBytes = jsonText.toByteArray(StandardCharsets.UTF_8)
            val encryptedBlob = try {
                encryptPayload(plainBytes, cleanPassphrase).getOrThrow()
            } finally {
                Arrays.fill(plainBytes, 0.toByte())
            }

            context.applicationContext.contentResolver.openOutputStream(targetUri)?.use { stream ->
                stream.write(encryptedBlob)
                stream.flush()
            } ?: error("Unable to open backup destination")

            BackupExportSummary(
                bookmarksCount = bookmarks.size,
                siteSettingsCount = prefs.siteSettingsByHost.size,
                loginsCount = logins.size,
            )
        }
    }

    suspend fun importFromUri(
        context: Context,
        sourceUri: Uri,
        passphrase: String,
        bookmarkRepository: BookmarkRepository,
        preferencesStore: BrowserPreferences,
        passwordVault: PasswordVaultRepository,
    ): Result<BackupImportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val encryptedBytes = context.applicationContext.contentResolver.openInputStream(sourceUri)?.use { stream ->
                readBytesCapped(stream, MAX_BACKUP_FILE_BYTES)
            } ?: error("Unable to open selected backup file")

            val plainBytes = decryptPayload(encryptedBytes, passphrase).getOrThrow()
            val decoded = try {
                val jsonText = String(plainBytes, StandardCharsets.UTF_8)
                decodeBackupJson(jsonText)
            } finally {
                Arrays.fill(plainBytes, 0.toByte())
            }

            val bookmarksImported = bookmarkRepository.mergeBookmarks(decoded.bookmarks)
            preferencesStore.restoreFromBackup(decoded.preferences)

            var loginsImported = 0
            var loginsSkippedUnreadable = false
            if (decoded.logins.isNotEmpty()) {
                val loginResult = passwordVault.importLogins(decoded.logins)
                if (loginResult.isSuccess) {
                    loginsImported = loginResult.getOrDefault(0)
                } else {
                    loginsSkippedUnreadable = true
                }
            }

            BackupImportSummary(
                bookmarksImported = bookmarksImported,
                siteSettingsRestored = decoded.preferences.siteSettingsByHost.size,
                loginsImported = loginsImported,
                loginsSkippedVaultUnreadable = loginsSkippedUnreadable,
            )
        }
    }

    fun encryptPayload(
        plaintextBytes: ByteArray,
        passphrase: String,
        iterations: Int = DEFAULT_KDF_ITERATIONS,
    ): Result<ByteArray> = runCatching {
        if (passphrase.isEmpty()) {
            throw InvalidBackupException("Passphrase cannot be empty")
        }
        val safeIterations = iterations.coerceIn(MIN_KDF_ITERATIONS, MAX_KDF_ITERATIONS)
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }

        val header = ByteBuffer.allocate(HEADER_SIZE_BYTES)
            .put(MAGIC)
            .putInt(safeIterations)
            .put(salt)
            .put(iv)
            .array()

        val keyBytes = deriveAesKey(passphrase, salt, safeIterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            cipher.updateAAD(header)
            val cipherBytes = cipher.doFinal(plaintextBytes)
            ByteBuffer.allocate(header.size + cipherBytes.size)
                .put(header)
                .put(cipherBytes)
                .array()
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    fun decryptPayload(
        blob: ByteArray,
        passphrase: String,
    ): Result<ByteArray> = runCatching {
        if (passphrase.isEmpty()) {
            throw InvalidBackupException("Passphrase cannot be empty")
        }
        if (blob.size <= HEADER_SIZE_BYTES + 16) {
            throw InvalidBackupException("Incorrect passphrase or corrupted backup file")
        }
        val buf = ByteBuffer.wrap(blob)
        val magic = ByteArray(MAGIC.size)
        buf.get(magic)
        if (!magic.contentEquals(MAGIC)) {
            throw InvalidBackupException("Unsupported or corrupted backup file")
        }
        val iterations = buf.int
        if (iterations !in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS) {
            throw InvalidBackupException("Unsupported backup KDF parameters")
        }
        val salt = ByteArray(SALT_BYTES)
        buf.get(salt)
        val iv = ByteArray(IV_BYTES)
        buf.get(iv)

        val header = blob.copyOfRange(0, HEADER_SIZE_BYTES)
        val cipherBytes = blob.copyOfRange(HEADER_SIZE_BYTES, blob.size)
        val keyBytes = deriveAesKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            cipher.updateAAD(header)
            cipher.doFinal(cipherBytes)
        } catch (e: Throwable) {
            throw InvalidBackupException("Incorrect passphrase or corrupted backup file", e)
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    fun encodeBackupJson(
        bookmarks: List<BookmarkItem>,
        preferences: PrivacyPreferences,
        logins: List<SavedLogin>,
    ): String {
        val prefsJson = JSONObject()
            .put("searchEngineId", preferences.searchEngine.id)
            .put("httpsOnlyEnabled", preferences.httpsOnlyEnabled)
            .put("dohEnabled", preferences.dohEnabled)
            .put("dohMode", preferences.dohMode.id)
            .put("dohProvider", preferences.dohProvider.id)
            .put("dohCustomUrl", preferences.dohCustomUrl)
            .put("darkReaderEnabled", preferences.darkReaderEnabled)
            .put("searchSuggestionsEnabled", preferences.searchSuggestionsEnabled)
            .put("passwordSavingEnabled", preferences.passwordSavingEnabled)
            .put("mediaDownloadButtonEnabled", preferences.mediaDownloadButtonEnabled)
            .put("mediaButtonAfterPlaybackOnly", preferences.mediaButtonAfterPlaybackOnly)
            .put("autoplayPolicy", preferences.autoplayPolicy.id)
            .put("backgroundPlaybackEnabled", preferences.backgroundPlaybackEnabled)
            .put("textSizePercent", preferences.textSizePercent)

        val bookmarksArray = JSONArray()
        bookmarks.forEach { item ->
            bookmarksArray.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("url", item.url)
                    .put("folder", item.folder.ifBlank { BookmarkRepository.DEFAULT_FOLDER })
                    .put("createdAt", item.createdAt),
            )
        }

        val loginsArray = JSONArray()
        logins.forEach { item ->
            loginsArray.put(
                JSONObject()
                    .put("id", item.id)
                    .put("origin", item.origin)
                    .put("formActionOrigin", item.formActionOrigin ?: JSONObject.NULL)
                    .put("httpRealm", item.httpRealm ?: JSONObject.NULL)
                    .put("username", item.username)
                    .put("password", item.password)
                    .put("createdAt", item.createdAt)
                    .put("updatedAt", item.updatedAt),
            )
        }

        return JSONObject()
            .put("schema", "zaswix_encrypted_backup_v1")
            .put("createdAt", System.currentTimeMillis())
            .put("preferences", prefsJson)
            .put("siteSettings", JSONObject(BrowserPreferences.encodeSiteSettingsMap(preferences.siteSettingsByHost)))
            .put("bookmarks", bookmarksArray)
            .put("logins", loginsArray)
            .toString()
    }

    fun decodeBackupJson(rawJson: String): DecodedBackupPayload {
        val root = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: throw InvalidBackupException("Backup contents are invalid")
        if (root.optString("schema") != "zaswix_encrypted_backup_v1") {
            throw InvalidBackupException("Unsupported backup schema version")
        }

        val prefsObj = root.optJSONObject("preferences") ?: JSONObject()
        val siteSettingsObj = root.optJSONObject("siteSettings")
        val siteSettings = if (siteSettingsObj != null) {
            BrowserPreferences.parseSiteSettingsMap(siteSettingsObj.toString())
        } else {
            emptyMap()
        }

        val restoredDohEnabled = prefsObj.optBoolean("dohEnabled", false)
        val restoredDohMode = DohMode.fromId(prefsObj.optString("dohMode").takeIf { it.isNotBlank() })
            ?: if (restoredDohEnabled) DohMode.FIRST else DohMode.OFF
        val restoredDohProvider = DohProvider.fromId(prefsObj.optString("dohProvider").takeIf { it.isNotBlank() })
        val restoredDohCustom = BrowserPreferences.sanitizeDohUrl(prefsObj.optString("dohCustomUrl"))

        val preferences = PrivacyPreferences(
            searchEngine = SearchEngine.fromId(prefsObj.optString("searchEngineId")),
            httpsOnlyEnabled = prefsObj.optBoolean("httpsOnlyEnabled", true),
            dohEnabled = restoredDohMode != DohMode.OFF,
            dohMode = restoredDohMode,
            dohProvider = restoredDohProvider,
            dohCustomUrl = restoredDohCustom,
            darkReaderEnabled = prefsObj.optBoolean("darkReaderEnabled", false),
            searchSuggestionsEnabled = prefsObj.optBoolean("searchSuggestionsEnabled", true),
            passwordSavingEnabled = prefsObj.optBoolean("passwordSavingEnabled", true),
            mediaDownloadButtonEnabled = prefsObj.optBoolean("mediaDownloadButtonEnabled", true),
            mediaButtonAfterPlaybackOnly = prefsObj.optBoolean("mediaButtonAfterPlaybackOnly", false),
            autoplayPolicy = AutoplayPolicy.fromId(prefsObj.optString("autoplayPolicy")),
            backgroundPlaybackEnabled = prefsObj.optBoolean("backgroundPlaybackEnabled", true),
            textSizePercent = prefsObj.optInt("textSizePercent", 100).coerceIn(75, 200),
            siteSettingsByHost = siteSettings,
        )

        val bookmarksArray = root.optJSONArray("bookmarks") ?: JSONArray()
        val bookmarks = buildList {
            for (i in 0 until bookmarksArray.length()) {
                val obj = bookmarksArray.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isEmpty()) continue
                add(
                    BookmarkItem(
                        id = obj.optString("id").trim().ifEmpty { UUID.randomUUID().toString() },
                        title = obj.optString("title").trim().ifEmpty { url },
                        url = url,
                        folder = obj.optString("folder").trim().ifEmpty { BookmarkRepository.DEFAULT_FOLDER },
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                    ),
                )
            }
        }

        val loginsArray = root.optJSONArray("logins") ?: JSONArray()
        val logins = buildList {
            for (i in 0 until loginsArray.length()) {
                val obj = loginsArray.optJSONObject(i) ?: continue
                val origin = obj.optString("origin").trim()
                val password = obj.optString("password")
                if (origin.isEmpty() || password.isEmpty()) continue
                add(
                    SavedLogin(
                        id = obj.optString("id").trim().ifEmpty { UUID.randomUUID().toString() },
                        origin = origin,
                        formActionOrigin = obj.optString("formActionOrigin").takeIf {
                            it.isNotEmpty() && !obj.isNull("formActionOrigin")
                        },
                        httpRealm = obj.optString("httpRealm").takeIf {
                            it.isNotEmpty() && !obj.isNull("httpRealm")
                        },
                        username = obj.optString("username"),
                        password = password,
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                    ),
                )
            }
        }

        return DecodedBackupPayload(
            bookmarks = bookmarks,
            preferences = preferences,
            logins = logins,
        )
    }

    private fun deriveAesKey(
        passphrase: String,
        salt: ByteArray,
        iterations: Int,
    ): ByteArray {
        val chars = passphrase.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            Arrays.fill(chars, '\u0000')
            spec.clearPassword()
        }
    }

    private fun readBytesCapped(stream: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n == -1) break
            total += n
            if (total > maxBytes) {
                throw InvalidBackupException("Backup file exceeds maximum supported size")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
