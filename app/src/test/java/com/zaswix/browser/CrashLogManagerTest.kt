package com.zaswix.browser

import com.zaswix.browser.util.AppCrashMetadata
import com.zaswix.browser.util.CrashLogManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CrashLogManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `keeps at most 5 newest crash logs`() {
        val dir = tempFolder.newFolder("crash_logs")
        val meta = AppCrashMetadata("1.0.0 (1)", "161.0", "Android 15 (API 35)", "Pixel 9 [arm64-v8a]")
        for (i in 1..7) {
            CrashLogManager.writeCrashReport(
                logsDir = dir,
                metadata = meta,
                threadName = "main",
                throwable = IllegalStateException("Boom $i"),
                nowMs = 1_000L * i,
            )
        }

        val remaining = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertEquals(5, remaining.size)
        assertEquals(
            listOf("crash_3000.log", "crash_4000.log", "crash_5000.log", "crash_6000.log", "crash_7000.log"),
            remaining.map { it.name },
        )
    }

    @Test
    fun `sanitizes URLs, queries, titles, usernames, and passwords from crash report`() {
        val meta = AppCrashMetadata("1.0.0 (1)", "161.0", "Android 15 (API 35)", "TestDevice")
        val sensitiveError = RuntimeException(
            "Failed loading https://secret.example.com/login?token=abc password=myPass123 username=alice title=BankPortal query=medical_history",
        )
        val report = CrashLogManager.formatCrashReport(
            metadata = meta,
            threadName = "main",
            throwable = sensitiveError,
            nowMs = 1_700_000_000_000L,
        )

        assertTrue(report.contains("App Version: 1.0.0 (1)"))
        assertTrue(report.contains("GeckoView Version: 161.0"))
        assertTrue(report.contains("Android: Android 15 (API 35)"))
        assertTrue(report.contains("Device: TestDevice"))
        assertTrue(report.contains("RuntimeException"))

        assertFalse(report.contains("https://secret.example.com"))
        assertFalse(report.contains("myPass123"))
        assertFalse(report.contains("alice"))
        assertFalse(report.contains("BankPortal"))
        assertFalse(report.contains("medical_history"))
        assertTrue(report.contains("[redacted-url]"))
        assertTrue(report.contains("[redacted]"))
    }
}
