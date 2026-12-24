package com.newmanhua.app.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.newmanhua.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 通过 GitHub Releases 检查并下载新版本 APK。
 * CI 每次构建发布 tag = v0.1.<versionCode> 的签名 release APK，
 * 客户端解析 tag 末段与 BuildConfig.VERSION_CODE 比较。
 */
object Updater {
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/lwl7972/newmanhua-android/releases/latest"

    data class UpdateInfo(
        val versionName: String,
        val versionCode: Int,
        val apkUrl: String,
        val size: Long,
        val notes: String,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private const val PREFS = "newmanhua_update"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val THROTTLE_MS = 24L * 60 * 60 * 1000

    /** 静默检查 24 小时节流（国内网络 GitHub API 易超时，避免每次冷启动都等待）；手动检查不受限 */
    suspend fun check(context: Context, silent: Boolean = true): UpdateInfo? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (silent && now - prefs.getLong(KEY_LAST_CHECK, 0L) < THROTTLE_MS) return@withContext null
        try {
            val info = fetchLatestRelease()
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            if (info.versionCode > BuildConfig.VERSION_CODE) info else null
        } catch (e: Exception) {
            // 失败按 6 小时后重试节流，避免频繁冷启动卡在连接超时
            prefs.edit().putLong(KEY_LAST_CHECK, now - (THROTTLE_MS - 6L * 60 * 60 * 1000)).apply()
            throw e
        }
    }

    private fun fetchLatestRelease(): UpdateInfo {
        val req = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "newmanhua-android")
            .build()
        val text = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("检查更新失败 HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(text).jsonObject
        val tag = root["tag_name"]?.jsonPrimitive?.content.orEmpty()
        val code = tag.removePrefix("v").substringAfterLast('.').toIntOrNull()
            ?: Regex("(\\d+)$").find(tag)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw IllegalStateException("版本号格式异常：$tag")
        val apks = root["assets"]?.jsonArray?.mapNotNull { a ->
            a.jsonObject.let { obj ->
                val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                if (name.endsWith(".apk", ignoreCase = true)) obj to name else null
            }
        }.orEmpty()
        // Release 可能附带多个安装包，优先选择与本应用命名一致的 newmanhua-v*.apk
        val (asset, _) = apks.firstOrNull { (_, name) ->
            Regex("^newmanhua-v\\d+.*\\.apk$", RegexOption.IGNORE_CASE).matches(name)
        } ?: apks.firstOrNull() ?: throw IllegalStateException("最新版本暂无 APK 安装包")
        val url = asset["browser_download_url"]?.jsonPrimitive?.content
            ?: throw IllegalStateException("缺少安装包下载地址")
        val size = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L
        val notes = root["body"]?.jsonPrimitive?.content?.trim().orEmpty()
        return UpdateInfo(tag.removePrefix("v"), code, url, size, notes)
    }

    suspend fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.getExternalFilesDir(null), "update").apply { mkdirs() }
        val target = File(dir, "newmanhua-${info.versionName}.apk")
        if (target.exists() && info.size > 0 && target.length() == info.size && isApk(target)) {
            withContext(Dispatchers.Main) { onProgress(100) }
            return@withContext target
        }

        val tmp = File(dir, "download.apk.tmp")
        if (tmp.exists()) tmp.delete()
        val req = Request.Builder().url(info.apkUrl).header("User-Agent", "newmanhua-android").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("下载失败 HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("下载内容为空")
            val total = body.contentLength().let { if (it > 0) it else info.size }
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                withContext(Dispatchers.Main) { onProgress(pct) }
                            }
                        }
                    }
                }
            }
        }
        if (!isApk(tmp)) {
            tmp.delete()
            throw IllegalStateException("下载的不是有效 APK，请稍后重试")
        }
        if (info.size > 0 && tmp.length() != info.size) {
            tmp.delete()
            throw IllegalStateException("安装包大小不匹配，请重试")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) throw IllegalStateException("保存安装包失败")
        withContext(Dispatchers.Main) { onProgress(100) }
        target
    }

    private fun isApk(file: File): Boolean = file.inputStream().use { s ->
        val head = ByteArray(2)
        s.read(head) == 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
