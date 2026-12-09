package com.example.englishoverlay.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.englishoverlay.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * 应用内更新：仓库公开后从 GitHub Releases 拉最新版。
 *
 * 约定：每次推送 main，workflow 自动构建并创建 Release，
 * tag 形如 v16 或 v16.0-v5.2（首个数字即 versionCode），附件为 APK。
 * 这里只做检查/下载/拉起安装，不改任何业务逻辑；所有失败都转成
 * 中文提示由调用方展示，绝不抛未捕获异常拖垮主流程。
 */
object AppUpdater {

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/s91867285-bit/EnglishOverlayAssistant/releases/latest"

    /** 当前版本（与主界面副标题共用）。 */
    val currentVersionCode: Int get() = BuildConfig.VERSION_CODE
    val currentVersionName: String get() = BuildConfig.VERSION_NAME

    data class ReleaseInfo(
        val versionCode: Int,
        val tagName: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long
    )

    sealed class CheckResult {
        /** 已是最新（latestTag 为线上最新 tag，可能为空）。 */
        data class UpToDate(val latestTag: String?) : CheckResult()

        /** 有新版可下载。 */
        data class UpdateAvailable(val info: ReleaseInfo) : CheckResult()

        /** 检查失败，message 为可直接展示的中文提示。 */
        data class Failed(val message: String) : CheckResult()
    }

    /** 下载/安装阶段的可展示错误。 */
    class UpdateException(message: String) : IOException(message)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var downloadCall: Call? = null

    /**
     * tag → versionCode：取首个数字段。
     * v16 → 16；v16.0-v5.2 → 16；16 → 16。解析不出返回 null。
     */
    internal fun parseVersionCode(tagName: String): Int? {
        val trimmed = tagName.trim().removePrefix("v").removePrefix("V")
        val firstNumber = Regex("""\d+""").find(trimmed)?.value ?: return null
        // 只认开头就是数字的 tag，避免把 v5.2 这类纯 versionName 误当 versionCode 时
        // 还能靠大小比较兜底（5 < 当前 versionCode，不会误报更新）。
        if (!trimmed.startsWith(firstNumber)) return null
        return firstNumber.toIntOrNull()
    }

    /** 后台检查最新 Release；不阻塞主流程，失败返回 Failed 不抛异常。 */
    suspend fun checkForUpdate(): CheckResult = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(LATEST_RELEASE_URL)
                .header("User-Agent", "EnglishOverlayAssistant/$currentVersionName (Android)")
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 404 ->
                        return@withContext CheckResult.Failed(
                            "尚未发布任何版本，暂时无法检查更新"
                        )
                    !response.isSuccessful ->
                        return@withContext CheckResult.Failed(
                            "检查更新失败（服务器返回 ${response.code}），请稍后再试"
                        )
                }
                val body = response.body?.string()
                if (body.isNullOrBlank()) {
                    return@withContext CheckResult.Failed("检查更新失败：服务器返回为空，请稍后再试")
                }
                val json = runCatching { JSONObject(body) }.getOrNull()
                    ?: return@withContext CheckResult.Failed("检查更新失败：版本信息无法解析，请稍后再试")

                val tagName = json.optString("tag_name").trim()
                val remoteCode = parseVersionCode(tagName)
                    ?: return@withContext CheckResult.Failed(
                        "检查更新失败：最新版本标记「$tagName」无法识别"
                    )
                if (remoteCode <= currentVersionCode) {
                    return@withContext CheckResult.UpToDate(tagName.ifBlank { null })
                }

                // 有新版才要求 APK 附件齐全
                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                var apkName = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkName = name
                            apkUrl = asset.optString("browser_download_url")
                            apkSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                }
                if (apkUrl.isBlank()) {
                    return@withContext CheckResult.Failed(
                        "新版 $tagName 已发布，但缺少 APK 安装包，请稍后再试"
                    )
                }
                CheckResult.UpdateAvailable(
                    ReleaseInfo(
                        versionCode = remoteCode,
                        tagName = tagName,
                        notes = json.optString("body").trim(),
                        apkUrl = apkUrl,
                        apkName = apkName.ifBlank { "EnglishOverlayAssistant-$tagName.apk" },
                        apkSize = apkSize
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CheckResult.Failed("检查更新失败：网络不可用或连接超时，请检查网络后重试")
        }
    }

    /**
     * 下载 APK 到 cacheDir/updates/，进度经 [onProgress] 回报
     * （回调在 IO 线程，调用方自行切主线程刷 UI）。
     * 取消：协程取消或调用 [cancelDownload] 都会中断并清理临时文件。
     * 成功返回校验过大小的 APK 文件；失败抛 [UpdateException]（中文提示）。
     */
    suspend fun downloadApk(
        context: Context,
        info: ReleaseInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "update-v${info.versionCode}.apk")
        val temp = File(dir, "update-v${info.versionCode}.apk.tmp")
        // 清理旧版本残留，避免缓存越积越大
        dir.listFiles()?.forEach { old ->
            if (old != target && old != temp) runCatching { old.delete() }
        }
        if (temp.exists()) runCatching { temp.delete() }

        val request = Request.Builder()
            .url(info.apkUrl)
            .header("User-Agent", "EnglishOverlayAssistant/$currentVersionName (Android)")
            .build()
        val call = client.newCall(request)
        downloadCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw UpdateException("下载失败（服务器返回 ${response.code}），请稍后再试")
                }
                val body = response.body
                    ?: throw UpdateException("下载失败：服务器返回为空，请稍后再试")
                val total = when {
                    body.contentLength() > 0 -> body.contentLength()
                    info.apkSize > 0 -> info.apkSize
                    else -> -1L
                }
                var downloaded = 0L
                body.byteStream().use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                        output.flush()
                    }
                }
                if (downloaded <= 0L || !temp.exists() || temp.length() <= 0L) {
                    throw UpdateException("下载失败：安装包为空，请重新下载")
                }
                if (info.apkSize > 0 && temp.length() != info.apkSize) {
                    throw UpdateException("下载不完整（大小不一致），请重新下载")
                }
                if (target.exists()) runCatching { target.delete() }
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    runCatching { temp.delete() }
                }
                if (!target.exists() || target.length() <= 0L) {
                    throw UpdateException("下载失败：安装包保存失败，请重新下载")
                }
                target
            }
        } catch (e: CancellationException) {
            runCatching { temp.delete() }
            throw e
        } catch (e: UpdateException) {
            runCatching { temp.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { temp.delete() }
            if (call.isCanceled()) throw CancellationException("下载已取消")
            throw UpdateException("下载中断：网络不可用或连接超时，请检查网络后重试")
        } finally {
            if (downloadCall === call) downloadCall = null
        }
    }

    /** 取消进行中的下载（无下载时无副作用）。 */
    fun cancelDownload() {
        runCatching { downloadCall?.cancel() }
    }

    /** 是否已获「安装未知应用」授权（Android 8 以下无需此授权）。 */
    fun canInstallPackages(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return runCatching { context.packageManager.canRequestPackageInstalls() }
            .getOrDefault(false)
    }

    /** 跳转系统「安装未知应用」设置页（本应用专属页）。 */
    fun openInstallPermissionSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /**
     * 用 FileProvider 拉起系统安装器覆盖安装（签名一致，数据保留）。
     * 调用前应先确认 [canInstallPackages]；失败抛 [UpdateException]。
     */
    fun installApk(context: Context, apkFile: File) {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            throw UpdateException("安装包不存在或为空，请重新下载更新")
        }
        val uri = try {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
        } catch (e: Exception) {
            throw UpdateException("无法打开安装包：${e.message}")
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            throw UpdateException("无法拉起系统安装器：${e.message}")
        }
    }
}
