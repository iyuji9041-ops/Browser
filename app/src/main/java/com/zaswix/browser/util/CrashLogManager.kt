package com.zaswix.browser.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class AppCrashMetadata(
    val appVersion: String,
    val geckoviewVersion: String,
    val androidVersion: String,
    val deviceModel: String,
)

/**
 * Installs a default uncaught exception handler that captures sanitized crash reports
 * into filesDir/crash_logs (max 5 retained files). Never records URLs, page titles,
 * search queries, usernames, or passwords.
 */
object CrashLogManager {

    private const val CRASH_LOGS_DIR = "crash_logs"
    internal const val MAX_CRASH_LOGS = 5

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writeCrashReport(
                    logsDir = logsDir(appContext),
                    metadata = collectMetadata(appContext),
                    threadName = thread.name,
                    throwable = throwable,
                )
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            }
        }
        installed = true
    }

    fun readLatestCrashReport(context: Context): String? {
        val dir = logsDir(context.applicationContext)
        if (!dir.exists()) return null
        val latest = dir.listFiles { file -> file.isFile && file.name.endsWith(".log") }
            ?.maxByOrNull { it.lastModified() }
            ?: return null
        return runCatching { latest.readText().takeIf { it.isNotBlank() } }.getOrNull()
    }

    fun clearCrashLogs(context: Context) {
        val dir = logsDir(context.applicationContext)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            runCatching { file.delete() }
        }
    }

    internal fun writeCrashReport(
        logsDir: File,
        metadata: AppCrashMetadata,
        threadName: String,
        throwable: Throwable,
        nowMs: Long = System.currentTimeMillis(),
    ): File {
        logsDir.mkdirs()
        val report = formatCrashReport(metadata, threadName, throwable, nowMs)
        val outFile = File(logsDir, "crash_$nowMs.log")
        outFile.writeText(report)
        runCatching { outFile.setLastModified(nowMs) }
        pruneOldLogs(logsDir, MAX_CRASH_LOGS)
        return outFile
    }

    internal fun pruneOldLogs(logsDir: File, maxCount: Int = MAX_CRASH_LOGS) {
        val files = logsDir.listFiles { file -> file.isFile && file.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: return
        if (files.size <= maxCount) return
        files.drop(maxCount).forEach { obsolete ->
            runCatching { obsolete.delete() }
        }
    }

    internal fun formatCrashReport(
        metadata: AppCrashMetadata,
        threadName: String,
        throwable: Throwable,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val stackSw = StringWriter()
        throwable.printStackTrace(PrintWriter(stackSw))
        val sanitizedStack = sanitizeText(stackSw.toString())

        return buildString {
            appendLine("Zaswix Browser Crash Report")
            appendLine("Timestamp: ${isoFormat.format(Date(nowMs))}")
            appendLine("App Version: ${metadata.appVersion}")
            appendLine("GeckoView Version: ${metadata.geckoviewVersion}")
            appendLine("Android: ${metadata.androidVersion}")
            appendLine("Device: ${metadata.deviceModel}")
            appendLine("Thread: ${sanitizeText(threadName)}")
            appendLine("---")
            append(sanitizedStack)
        }
    }

    /**
     * Strips URLs, query parameters, page titles, usernames, passwords, and tokens from
     * exception messages before writing to disk or sharing.
     */
    internal fun sanitizeText(raw: String): String {
        var cleaned = raw
            .replace(Regex("(?:https?|file|content|javascript)://[^\\s\"'<>\\)\\]]+", RegexOption.IGNORE_CASE), "[redacted-url]")
            .replace(Regex("(?:about|data):[^\\s\"'<>\\)\\]]+", RegexOption.IGNORE_CASE), "[redacted-uri]")
            .replace(
                Regex(
                    "(?i)\\b(password|passwd|pwd|username|user_name|login|query|search|title|url|uri|token|cookie|authorization|secret|referer)=[^\\s,;\\)\\]]+",
                ),
                "$1=[redacted]",
            )
            .replace(
                Regex(
                    "(?i)\\b(password|passwd|pwd|username|authorization|cookie)\\s*:\\s*[^\\r\\n,;]+",
                ),
                "$1: [redacted]",
            )
        if (cleaned.length > 24_000) {
            cleaned = cleaned.take(24_000) + "\n... [truncated]"
        }
        return cleaned
    }

    internal fun logsDir(context: Context): File = File(context.filesDir, CRASH_LOGS_DIR)

    private fun collectMetadata(context: Context): AppCrashMetadata {
        val appVer = runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName ?: "1.0"} ($code)"
        }.getOrDefault("unknown")

        val gvVer = runCatching {
            val cls = Class.forName("org.mozilla.geckoview.BuildConfig")
            val ver = cls.getField("MOZ_APP_VERSION").get(null)?.toString().orEmpty()
            val buildId = runCatching { cls.getField("MOZ_APP_BUILDID").get(null)?.toString() }.getOrNull().orEmpty()
            if (ver.isNotBlank() && buildId.isNotBlank()) "$ver ($buildId)" else ver.ifBlank { "unknown" }
        }.getOrDefault("unknown")

        val androidVer = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val device = "${Build.MANUFACTURER} ${Build.MODEL}" + if (abi.isNotBlank()) " [$abi]" else ""

        return AppCrashMetadata(
            appVersion = appVer,
            geckoviewVersion = gvVer,
            androidVersion = androidVer,
            deviceModel = device,
        )
    }
}
