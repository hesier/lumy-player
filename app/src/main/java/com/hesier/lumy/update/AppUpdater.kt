package com.hesier.lumy.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as SystemSettings
import androidx.core.content.FileProvider
import com.hesier.lumy.BuildConfig
import com.hesier.lumy.LumyApp
import com.hesier.lumy.net.UpdateClient
import com.hesier.lumy.net.UpdateInfo
import com.hesier.lumy.ui.widget.attempt
import com.hesier.lumy.util.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

enum class InstallResult {
    /** 系统安装界面已打开 */
    STARTED,
    /** 还没允许安装未知应用，已打开对应的设置页 */
    NEEDS_PERMISSION,
    /** 没有安装界面或设置页（部分电视系统砍掉了），只能让用户自己下载安装 */
    UNAVAILABLE,
}

/** 从 GitHub Release 检查、下载和安装新版本；Android 不允许静默安装，最后一步由用户在系统界面确认 */
object AppUpdater {
    private const val TAG = "LumyUpdate"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val REPO = "hesier/lumy-player"
    const val RELEASES_URL = "https://github.com/$REPO/releases/latest"
    private const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L

    private val app get() = LumyApp.instance
    private val client by lazy { UpdateClient(app.plex.http, REPO) }

    /** Latest detected update newer than the installed build, persisted across restarts. */
    val available: UpdateInfo?
        get() {
            val raw = app.settings.availableUpdate ?: return null
            val info = runCatching { UpdateInfo.fromJson(raw) }.getOrNull()
            if (info == null || info.versionCode <= BuildConfig.VERSION_CODE) {
                app.settings.availableUpdate = null
                return null
            }
            return info
        }

    /** Un-skipped update that should be surfaced via non-intrusive badges. */
    val pendingUpdate: UpdateInfo?
        get() = available?.takeIf { it.versionCode != app.settings.skippedUpdate }

    val hasUpdateBadge: Boolean
        get() = pendingUpdate != null

    suspend fun testMirrors(addresses: String) = client.testMirrors(addresses)

    /** 有新版本时返回它；已是最新时顺便清掉之前下载的安装包 */
    suspend fun check(): UpdateInfo? {
        val info = client.latest(app.settings.updateMirror)
        app.settings.lastUpdateCheck = System.currentTimeMillis()
        val newer = info.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
        // Always replace cached info so newer releases supersede an older un-installed update.
        app.settings.availableUpdate = newer?.toJson()
        if (newer == null) withContext(Dispatchers.IO) { updateDir().deleteRecursively() }
        return newer
    }

    /**
     * 启动时的自动检查：距上次检查不到一天就跳过，失败不提示，忽略过的版本不再提示。
     * debug 包包名不同，装上的会是另一个 app，所以不自动检查
     */
    suspend fun autoCheck(): UpdateInfo? {
        val settings = app.settings
        if (BuildConfig.DEBUG || !settings.autoCheckUpdates) return null
        // 用 abs：系统时间被往回调过时也能重新检查
        if (abs(System.currentTimeMillis() - settings.lastUpdateCheck) < CHECK_INTERVAL_MS) return pendingUpdate
        attempt { check() }
        return pendingUpdate
    }

    suspend fun download(info: UpdateInfo, onProgress: (Long, Long) -> Unit): File =
        client.download(info, app.settings.updateMirror, File(updateDir(), "lumy-${info.versionName}.apk"), onProgress)

    internal fun canInstall(activity: Activity): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()

    fun install(activity: Activity, apk: File): InstallResult {
        val canInstall = canInstall(activity)
        DebugLog.i(TAG, "install sdk=${Build.VERSION.SDK_INT} canRequestPackageInstalls=$canInstall")
        if (!canInstall) {
            val perApp = Intent(SystemSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            if (activity.tryStart("unknown_sources_app", perApp) == StartAttempt.STARTED) {
                return InstallResult.NEEDS_PERMISSION
            }
            // Fall back to the unscoped list when OEM TV ROMs strip or restrict the per-app settings page.
            val allApps = Intent(SystemSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            if (activity.tryStart("unknown_sources_list", allApps) == StartAttempt.STARTED) {
                return InstallResult.NEEDS_PERMISSION
            }
            // If both settings entries are unavailable, fall through and let the system installer handle it.
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.update", apk)
            // Some TV installers only handle ACTION_VIEW with an explicit APK MIME type.
            val viewIntent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            when (activity.tryStart("view_apk", viewIntent)) {
                StartAttempt.STARTED -> return InstallResult.STARTED
                StartAttempt.DENIED -> return InstallResult.UNAVAILABLE
                StartAttempt.NOT_FOUND -> {
                    val fallback = Intent(Intent.ACTION_INSTALL_PACKAGE)
                        .setData(uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    return activity.startInstaller("install_package", fallback)
                }
            }
        }
        // 7.0 以前只能给 file://，安装器是另一个进程，要让它能进目录、读文件
        apk.parentFile?.setExecutable(true, false)
        apk.setReadable(true, false)
        val legacyIntent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(apk), APK_MIME)
        return activity.startInstaller("view_apk_legacy", legacyIntent)
    }

    private fun Activity.startInstaller(label: String, intent: Intent): InstallResult {
        return if (tryStart(label, intent) == StartAttempt.STARTED) {
            InstallResult.STARTED
        } else {
            InstallResult.UNAVAILABLE
        }
    }

    /** 当前界面语言的更新说明，去掉 Markdown 标记 */
    fun notes(info: UpdateInfo): String {
        val key = if (app.uiLocale().language == "zh") "zh" else "en"
        val text = info.notes[key] ?: info.notes["en"] ?: return ""
        val lines = text.lines()
        // 标题后面的空行去掉，标题和它下面的条目挨在一起
        return lines.filterIndexed { i, line -> !(line.isBlank() && i > 0 && lines[i - 1].startsWith("#")) }
            .joinToString("\n") { line ->
                line.replace(Regex("^#+\\s*"), "")
                    .replace(Regex("^- "), "• ")
                    .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
                    .replace("**", "")
                    .replace("`", "")
            }.trim()
    }

    private fun updateDir() = File(app.cacheDir, "update")

    private enum class StartAttempt { STARTED, NOT_FOUND, DENIED }

    private fun Activity.tryStart(label: String, intent: Intent): StartAttempt = try {
        startActivity(intent)
        DebugLog.i(TAG, "started $label")
        StartAttempt.STARTED
    } catch (e: ActivityNotFoundException) {
        DebugLog.i(TAG, "$label unavailable: ${e.javaClass.simpleName}")
        StartAttempt.NOT_FOUND
    } catch (e: SecurityException) {
        DebugLog.i(TAG, "$label denied: ${e.javaClass.simpleName}: ${e.message}")
        StartAttempt.DENIED
    }
}
