package com.zaswix.browser

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.zaswix.browser.data.AutoplayPolicy
import com.zaswix.browser.data.BookmarkItem
import com.zaswix.browser.data.BookmarkRepository
import com.zaswix.browser.data.BrowserPreferences
import com.zaswix.browser.data.EncryptedBackupManager
import com.zaswix.browser.data.InvalidBackupException
import com.zaswix.browser.data.PasswordVaultRepository
import com.zaswix.browser.data.PrivacyPreferences
import com.zaswix.browser.data.SavedLogin
import com.zaswix.browser.data.SitePermissionSetting
import com.zaswix.browser.data.SiteSettings
import com.zaswix.browser.data.SiteTrackingProtectionLevel
import com.zaswix.browser.model.SearchEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.StandardCharsets
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EncryptedBackupManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `encrypts and decrypts bookmarks, settings, site settings, and saved passwords roundtrip`() {
        val bookmarks = listOf(
            BookmarkItem(id = "b1", title = "Docs", url = "https://kotlinlang.org", folder = "Dev", createdAt = 100L),
        )
        val siteSettings = mapOf(
            "example.com" to SiteSettings(
                host = "example.com",
                location = SitePermissionSetting.ALLOW,
                popups = SitePermissionSetting.ALLOW,
                desktopMode = true,
                javascriptEnabled = false,
                trackingProtection = SiteTrackingProtectionLevel.OFF,
                hideMediaDownloadButton = true,
            ),
        )
        val prefs = PrivacyPreferences(
            searchEngine = SearchEngine.STARTPAGE,
            httpsOnlyEnabled = false,
            dohEnabled = true,
            dohMode = com.zaswix.browser.data.DohMode.FIRST,
            dohProvider = com.zaswix.browser.data.DohProvider.QUAD9,
            dohCustomUrl = "https://dns.example.com/dns-query",
            darkReaderEnabled = true,
            searchSuggestionsEnabled = false,
            passwordSavingEnabled = true,
            mediaDownloadButtonEnabled = false,
            mediaButtonAfterPlaybackOnly = true,
            autoplayPolicy = AutoplayPolicy.BLOCK_ALL,
            backgroundPlaybackEnabled = false,
            siteSettingsByHost = siteSettings,
        )
        val logins = listOf(
            SavedLogin(
                id = "l1",
                origin = "https://example.com",
                username = "alice",
                password = "correct horse battery staple",
                createdAt = 200L,
                updatedAt = 200L,
            ),
        )

        val json = EncryptedBackupManager.encodeBackupJson(bookmarks, prefs, logins)
        val encrypted = EncryptedBackupManager.encryptPayload(
            plaintextBytes = json.toByteArray(StandardCharsets.UTF_8),
            passphrase = "strong-test-passphrase!",
        ).getOrThrow()

        // Encrypted envelope must not contain plaintext secrets.
        val blobText = String(encrypted, StandardCharsets.ISO_8859_1)
        assertFalse(blobText.contains("correct horse battery staple"))
        assertFalse(blobText.contains("kotlinlang.org"))

        val decrypted = EncryptedBackupManager.decryptPayload(encrypted, "strong-test-passphrase!").getOrThrow()
        val decoded = EncryptedBackupManager.decodeBackupJson(String(decrypted, StandardCharsets.UTF_8))

        assertEquals(1, decoded.bookmarks.size)
        assertEquals("https://kotlinlang.org", decoded.bookmarks.first().url)
        assertEquals("Dev", decoded.bookmarks.first().folder)
        assertEquals(SearchEngine.STARTPAGE, decoded.preferences.searchEngine)
        assertFalse(decoded.preferences.httpsOnlyEnabled)
        assertEquals(AutoplayPolicy.BLOCK_ALL, decoded.preferences.autoplayPolicy)
        assertFalse(decoded.preferences.backgroundPlaybackEnabled)
        assertTrue(decoded.preferences.siteSettingsByHost["example.com"]?.hideMediaDownloadButton == true)
        assertEquals(1, decoded.logins.size)
        assertEquals("correct horse battery staple", decoded.logins.first().password)
    }

    @Test
    fun `wrong passphrase and corrupted envelope fail safely without partial mutation`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bookmarkRepo = BookmarkRepository(context)
        val prefsStore = BrowserPreferences(context)
        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val vault = PasswordVaultRepository(
            filesDir = tempFolder.newFolder("vault"),
            keyProvider = com.zaswix.browser.data.VaultKeyProvider { aesKey },
        )

        bookmarkRepo.toggleBookmark("Initial", "https://initial.example.com")

        val json = EncryptedBackupManager.encodeBackupJson(
            bookmarks = listOf(BookmarkItem(title = "New", url = "https://restored.example.com")),
            preferences = PrivacyPreferences(searchEngine = SearchEngine.BRAVE),
            logins = listOf(SavedLogin(origin = "https://a.com", username = "u", password = "p")),
        )
        val encrypted = EncryptedBackupManager.encryptPayload(
            json.toByteArray(StandardCharsets.UTF_8),
            "right-pass",
        ).getOrThrow()

        val wrongResult = EncryptedBackupManager.decryptPayload(encrypted, "wrong-pass")
        assertTrue(wrongResult.isFailure)
        assertTrue(wrongResult.exceptionOrNull() is InvalidBackupException)

        val backupFile = File(tempFolder.root, "bad.zsbk").apply { writeBytes(encrypted) }
        val importRes = EncryptedBackupManager.importFromUri(
            context = context,
            sourceUri = Uri.fromFile(backupFile),
            passphrase = "wrong-pass",
            bookmarkRepository = bookmarkRepo,
            preferencesStore = prefsStore,
            passwordVault = vault,
        )
        assertTrue(importRes.isFailure)
        // Existing bookmark untouched after failed import
        val currentBookmarks = bookmarkRepo.snapshotBookmarks()
        assertEquals(1, currentBookmarks.size)
        assertEquals("https://initial.example.com", currentBookmarks.first().url)
        assertTrue(vault.logins.value.isEmpty())
    }

    @Test
    fun `legacy backup encrypted with 150_000 iterations still decrypts cleanly`() {
        assertEquals(600_000, EncryptedBackupManager.DEFAULT_KDF_ITERATIONS)
        val json = EncryptedBackupManager.encodeBackupJson(
            bookmarks = listOf(BookmarkItem(id = "legacy-1", title = "Legacy", url = "https://legacy.example.com")),
            preferences = PrivacyPreferences(searchEngine = SearchEngine.DUCKDUCKGO),
            logins = listOf(SavedLogin(id = "l-legacy", origin = "https://legacy.example.com", username = "bob", password = "legacy-password")),
        )
        val legacyEncrypted = EncryptedBackupManager.encryptPayload(
            plaintextBytes = json.toByteArray(StandardCharsets.UTF_8),
            passphrase = "legacy-passphrase",
            iterations = 150_000,
        ).getOrThrow()

        val decrypted = EncryptedBackupManager.decryptPayload(legacyEncrypted, "legacy-passphrase").getOrThrow()
        val decoded = EncryptedBackupManager.decodeBackupJson(String(decrypted, StandardCharsets.UTF_8))

        assertEquals(1, decoded.bookmarks.size)
        assertEquals("https://legacy.example.com", decoded.bookmarks.first().url)
        assertEquals("legacy-password", decoded.logins.first().password)
    }
}
