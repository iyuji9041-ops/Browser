package com.zaswix.browser

import com.zaswix.browser.data.PasswordVaultRepository
import com.zaswix.browser.data.VaultKeyProvider
import com.zaswix.browser.data.VaultReadOutcome
import com.zaswix.browser.data.VaultState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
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
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PasswordVaultRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testKeyA: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private val testKeyB: SecretKey = SecretKeySpec(ByteArray(32) { (it + 99).toByte() }, "AES")

    @Test
    fun `missing vault file loads as empty ready vault`() = runTest {
        val dir = tempFolder.newFolder("vault_missing")
        val repo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider { testKeyA },
        )

        assertEquals(VaultReadOutcome.Missing, repo.readEncryptedLoginsLocked())
        repo.loadAll()

        assertEquals(VaultState.READY, repo.vaultState.value)
        assertTrue(repo.logins.value.isEmpty())
    }

    @Test
    fun `successful write updates logins and writes last known good copy`() = runTest {
        val dir = tempFolder.newFolder("vault_roundtrip")
        val repo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider { testKeyA },
        )

        val saveResult = repo.upsertLogin(
            id = null,
            origin = "https://example.com",
            formActionOrigin = null,
            httpRealm = null,
            username = "alice",
            password = "s3cr3t-password",
        )
        assertTrue(saveResult.isSuccess)
        assertEquals(1, repo.logins.value.size)

        val primary = File(dir, PasswordVaultRepository.VAULT_FILE_NAME)
        val bak2 = File(dir, PasswordVaultRepository.VAULT_LAST_KNOWN_GOOD_FILE_NAME)
        assertTrue(primary.exists())
        assertTrue(bak2.exists())
        assertArrayEquals(primary.readBytes(), bak2.readBytes())

        val freshRepo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider { testKeyA },
        )
        freshRepo.loadAll()
        assertEquals(VaultState.READY, freshRepo.vaultState.value)
        assertEquals(1, freshRepo.logins.value.size)
        assertEquals("alice", freshRepo.logins.value.first().username)
        assertEquals("s3cr3t-password", freshRepo.logins.value.first().password)
    }

    @Test
    fun `corrupt vault file is preserved in bak, never wiped, and blocks all writes`() = runTest {
        val dir = tempFolder.newFolder("vault_corrupt")
        val vaultFile = File(dir, PasswordVaultRepository.VAULT_FILE_NAME)
        val corruptBytes = "corrupted-ciphertext-payload-1234567890".toByteArray()
        vaultFile.writeBytes(corruptBytes)

        val repo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider { testKeyA },
        )
        repo.loadAll()

        assertEquals(VaultState.UNREADABLE, repo.vaultState.value)
        assertTrue(repo.logins.value.isEmpty())
        assertTrue(vaultFile.exists())
        assertArrayEquals(corruptBytes, vaultFile.readBytes())

        val bakFile = File(dir, PasswordVaultRepository.VAULT_BACKUP_FILE_NAME)
        assertTrue(bakFile.exists())
        assertArrayEquals(corruptBytes, bakFile.readBytes())

        val upsertResult = repo.upsertLogin(
            id = null,
            origin = "https://newsite.org",
            formActionOrigin = null,
            httpRealm = null,
            username = "bob",
            password = "new-password",
        )
        val updateResult = repo.updateLogin("id-1", "bob", "pass2")
        val deleteResult = repo.deleteLogin("id-1")

        assertTrue(upsertResult.isFailure)
        assertTrue(updateResult.isFailure)
        assertTrue(deleteResult.isFailure)
        // Original corrupt vault and .bak must remain untouched.
        assertArrayEquals(corruptBytes, vaultFile.readBytes())
        assertArrayEquals(corruptBytes, bakFile.readBytes())
    }

    @Test
    fun `key mismatch or keystore error sets unreadable, does not overwrite existing bak, and reset preserves bak`() = runTest {
        val dir = tempFolder.newFolder("vault_key_error")
        val writerRepo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider { testKeyA },
        )
        assertTrue(
            writerRepo.upsertLogin(
                id = "id-1",
                origin = "https://example.org",
                formActionOrigin = null,
                httpRealm = null,
                username = "user",
                password = "pw",
            ).isSuccess,
        )

        val vaultFile = File(dir, PasswordVaultRepository.VAULT_FILE_NAME)
        val bakFile = File(dir, PasswordVaultRepository.VAULT_BACKUP_FILE_NAME)
        val existingBakBytes = "earlier-backup-must-stay".toByteArray()
        bakFile.writeBytes(existingBakBytes)

        var activeKey: SecretKey? = testKeyB // Wrong key triggers AEADBadTagException
        val readerRepo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider {
                activeKey ?: throw IllegalStateException("KeyStore unavailable")
            },
        )
        readerRepo.loadAll()

        assertEquals(VaultState.UNREADABLE, readerRepo.vaultState.value)
        assertTrue(vaultFile.exists())
        assertArrayEquals(existingBakBytes, bakFile.readBytes())

        // Retry after key recovers restores logins cleanly.
        activeKey = testKeyA
        readerRepo.loadAll()
        assertEquals(VaultState.READY, readerRepo.vaultState.value)
        assertEquals(1, readerRepo.logins.value.size)

        // Reset deletes only current file, never .bak.
        assertTrue(readerRepo.resetVault().isSuccess)
        assertFalse(vaultFile.exists())
        assertTrue(bakFile.exists())
        assertArrayEquals(existingBakBytes, bakFile.readBytes())
        assertEquals(VaultState.READY, readerRepo.vaultState.value)
    }

    @Test
    fun `write failure does not mutate in-memory logins`() = runTest {
        val dir = tempFolder.newFolder("vault_write_fail")
        var failEncrypt = false
        val repo = PasswordVaultRepository(
            filesDir = dir,
            keyProvider = VaultKeyProvider {
                if (failEncrypt) throw IllegalStateException("KeyStore locked")
                testKeyA
            },
        )
        repo.loadAll()
        assertTrue(
            repo.upsertLogin(
                id = "1",
                origin = "https://one.com",
                formActionOrigin = null,
                httpRealm = null,
                username = "u1",
                password = "p1",
            ).isSuccess,
        )

        failEncrypt = true
        val failedWrite = repo.upsertLogin(
            id = "2",
            origin = "https://two.com",
            formActionOrigin = null,
            httpRealm = null,
            username = "u2",
            password = "p2",
        )
        assertTrue(failedWrite.isFailure)
        assertEquals(1, repo.logins.value.size)
        assertEquals("https://one.com", repo.logins.value.first().origin)
    }
}
