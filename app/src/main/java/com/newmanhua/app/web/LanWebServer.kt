package com.newmanhua.app.web

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.newmanhua.app.App
import com.newmanhua.app.MainActivity
import com.newmanhua.app.ai.Enhancer
import com.newmanhua.app.ai.GenQueue
import com.newmanhua.app.ai.analyzeNovel
import com.newmanhua.app.ai.analyzeStyleFromImages
import com.newmanhua.app.ai.fetchModels
import com.newmanhua.app.ai.generateAssetImage
import com.newmanhua.app.ai.generatePageImage
import com.newmanhua.app.ai.generatePagesBatch
import com.newmanhua.app.ai.reextractAsset
import com.newmanhua.app.ai.regenerateDescs
import com.newmanhua.app.ai.splitSentences
import com.newmanhua.app.ai.suggestNames
import com.newmanhua.app.ai.testProvider
import com.newmanhua.app.data.AppJson
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.model.StoreData
import com.newmanhua.app.worker.GenerationService
import com.newmanhua.app.worker.TaskMonitor
import com.newmanhua.app.worker.TaskRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * 手机内嵌局域网 Web 服务：App 启动后由用户点「电脑访问」按钮手动开启，
 * 手机浏览器与同 WiFi 电脑浏览器均可访问；所有项目、图片、配置均读写手机本地 Store / ImageRepo，
 * 电脑端只作为浏览器界面，不落盘任何业务数据。
 */
object LanWebServer {
    private const val DEFAULT_PORT = 8899
    private const val MAX_PORT_TRY = 12
    private const val CHANNEL_ID = "newmanhua_lan_web"
    private const val NOTIF_ID = 2002
    const val ACTION_STOP = "com.newmanhua.app.STOP_LAN_WEB"

    private var ctx: Context? = null
    private var server: ServerSocket? = null
    private var pool = Executors.newCachedThreadPool()
    private val slots = Semaphore(8)
    @Volatile var running: Boolean = false
        private set
    @Volatile var port: Int = DEFAULT_PORT
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var requests: Long = 0
        private set
    private var htmlCache: String = ""

    /** 手机端地址（本机回环） */
    fun localUrl(): String = "http://127.0.0.1:$port/"

    /** 电脑/同网设备地址（局域网 IP） */
    fun lanUrl(context: Context? = ctx): String {
        val ip = lanIp(context) ?: "127.0.0.1"
        return "http://$ip:$port/"
    }

    fun lanIp(context: Context?): String? {
        val c = context ?: return null
        // 1) 优先从当前 WiFi 的 LinkProperties 取 IPv4，避免 VPN/热点网卡混淆
        runCatching {
            val cm = c.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = net?.let { cm?.getNetworkCapabilities(it) }
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val ip = cm?.getLinkProperties(net)?.linkAddresses
                    ?.mapNotNull { it.address as? java.net.Inet4Address }
                    ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                if (ip != null) return ip.hostAddress
            }
        }
        // 2) 回退遍历网卡：排除虚拟/VPN/回环接口，优先 wlan0
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter {
                    it.isUp && !it.isLoopback && !it.isVirtual &&
                        !it.name.startsWith("tun") && !it.name.startsWith("ppp") &&
                        !it.name.contains("vpn", ignoreCase = true)
                }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { addr -> !addr.isLoopbackAddress && addr is java.net.Inet4Address && addr.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }

    @Synchronized
    fun start(context: Context): Boolean {
        if (running) return true
        ctx = context.applicationContext
        htmlCache = runCatching {
            ctx!!.assets.open("web/index.html").bufferedReader().use { it.readText() }
        }.getOrDefault("<h1>Web 页面资源缺失</h1>")
        pool = Executors.newCachedThreadPool()
        var sock: ServerSocket? = null
        for (p in DEFAULT_PORT until DEFAULT_PORT + MAX_PORT_TRY) {
            sock = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), p))
                }
            }.getOrNull()
            if (sock != null) { port = p; break }
        }
        if (sock == null) return false
        server = sock
        running = true
        lastError = ""
        requests = 0
        // 先启动监听循环，再启前台服务；前台服务启动失败（权限/保活限制）不影响本机与局域网 HTTP 访问
        pool.execute {
            while (running) {
                try {
                    val client = sock.accept()
                    if (!slots.tryAcquire()) { client.close(); continue }
                    pool.execute {
                        try { handle(client) } catch (e: Exception) {
                            lastError = e.message?.take(160).orEmpty()
                        } finally {
                            slots.release()
                            runCatching { client.close() }
                        }
                    }
                } catch (e: Exception) {
                    if (!running) break
                    lastError = e.message?.take(160).orEmpty()
                }
            }
        }
        runCatching {
            val intent = Intent(ctx, WebServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx!!.startForegroundService(intent)
            else ctx!!.startService(intent)
        }.onFailure { lastError = "前台服务启动失败：${it.message?.take(120)}" }
        // WiFi 切换导致局域网 IP 变化时刷新前台服务通知里的地址，避免旧地址失效
        pool.execute {
            var last = lanUrl()
            while (running) {
                try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
                if (!running) break
                val cur = lanUrl()
                if (cur != last) {
                    last = cur
                    ctx?.let { c -> runCatching {
                        c.getSystemService(NotificationManager::class.java)
                            .notify(NOTIF_ID, buildNotification(c))
                    } }
                }
            }
        }
        return true
    }

    /** 本机回环自检：确认监听循环与 HTTP 响应格式确实可用，便于界面直接反馈故障 */
    fun selfCheck(): String {
        if (!running) return "服务未开启"
        return runCatching {
            val conn = URL("http://127.0.0.1:$port/api/status").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            val code = conn.responseCode
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            if (code == 200 && body.contains("\"ok\":true")) "本机自检通过（已处理 $requests 次请求）"
            else "本机自检异常：HTTP $code"
        }.getOrElse { "本机自检失败：${it.message?.take(100)}" }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        runCatching { server?.close() }
        server = null
        runCatching { pool.shutdownNow() }
        ctx?.let { runCatching { it.stopService(Intent(it, WebServerService::class.java)) } }
    }

    private fun handle(socket: Socket) {
        requests++
        socket.soTimeout = 45_000
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val (method, path, query, headers, body) = readRequest(input) ?: return
        if (method == "OPTIONS") {
            send(output, 204, "text/plain", ByteArray(0), cors = true)
            return
        }
        try {
            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    send(output, 200, "text/html; charset=utf-8", htmlCache.toByteArray(Charsets.UTF_8))

                method == "GET" && path == "/api/state" ->
                    sendJson(output, stateJson(query["v"]?.toIntOrNull()))

                method == "GET" && path == "/api/status" ->
                    sendJson(output, "{\"ok\":true,\"v\":${Store.version.intValue},${tasksJson().removePrefix("{").removeSuffix("}")}}")

                method == "GET" && path == "/api/tasks" ->
                    sendJson(output, tasksJson())

                method == "GET" && path.startsWith("/files/") -> {
                    val file = ImageRepo.abs(path)
                    if (file == null) send(output, 404, "text/plain", "file not found".toByteArray())
                    else sendFile(output, file, headers["if-none-match"])
                }

                method == "POST" && path == "/api/upload" ->
                    sendJson(output, handleUpload(query, body))

                method == "POST" && path == "/api/action" ->
                    sendJson(output, handleAction(body))

                method == "POST" && path == "/api/names" ->
                    sendJson(output, handleNames(body))

                method == "POST" && path == "/api/split" ->
                    sendJson(output, handleSplit(body))

                else -> send(output, 404, "text/plain; charset=utf-8", "not found".toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            sendJson(output, "{\"ok\":false,\"error\":${Json.encodeToString(e.message?.take(240) ?: "Internal error")}}")
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val head = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var sep = -1
        while (head.size() < 65536) {
            val n = input.read(buf)
            if (n <= 0) return null
            head.write(buf, 0, n)
            val bytes = head.toByteArray()
            sep = indexOf(bytes, "\r\n\r\n".toByteArray())
            if (sep >= 0) break
        }
        if (sep < 0) return null
        val all = head.toByteArray()
        val headText = String(all, 0, sep, Charsets.ISO_8859_1)
        val lines = headText.split("\r\n")
        val first = lines.firstOrNull()?.split(" ") ?: return null
        if (first.size < 2) return null
        val method = first[0].uppercase()
        val target = first[1]
        val qIdx = target.indexOf('?')
        val rawPath = if (qIdx >= 0) target.substring(0, qIdx) else target
        val path = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
        val query = mutableMapOf<String, String>()
        if (qIdx >= 0) {
            for (pair in target.substring(qIdx + 1).split("&")) {
                val i = pair.indexOf('=')
                if (i > 0) {
                    val k = runCatching { URLDecoder.decode(pair.substring(0, i), "UTF-8") }.getOrDefault(pair.substring(0, i))
                    val v = runCatching { URLDecoder.decode(pair.substring(i + 1), "UTF-8") }.getOrDefault(pair.substring(i + 1))
                    query[k] = v
                }
            }
        }
        val headers = mutableMapOf<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 32 * 1024 * 1024) ?: 0
        val extra = all.copyOfRange(sep + 4, all.size)
        val body = ByteArrayOutputStream(extra.size + len).apply { write(extra) }
        var remain = len - extra.size
        while (remain > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remain))
            if (n <= 0) break
            body.write(buf, 0, n)
            remain -= n
        }
        return Request(method, path, query, headers, body.toByteArray())
    }

    private fun indexOf(data: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun sendJson(output: OutputStream, json: String) =
        send(output, 200, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8), cors = true)

    /** 图片流式传输 + ETag 条件请求：不整张读入内存，未变更图片只回 304，避免轮询反复全量传图 */
    private fun sendFile(output: OutputStream, file: File, ifNoneMatch: String?) {
        val etag = "\"${file.lastModified()}-${file.length()}\""
        if (etag == ifNoneMatch || ifNoneMatch == "*") {
            send(output, 304, "text/plain", ByteArray(0), cacheControl = "no-cache", etag = etag)
            return
        }
        val mime = if (file.extension.equals("png", true)) "image/png" else "image/jpeg"
        val head = StringBuilder("HTTP/1.1 200 OK\r\n")
            .append("Content-Type: $mime\r\n")
            .append("Content-Length: ${file.length()}\r\n")
            .append("Cache-Control: no-cache\r\n")
            .append("ETag: $etag\r\n")
            .append("Connection: close\r\n")
            .append("\r\n")
        output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        file.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    private fun send(
        output: OutputStream, code: Int, contentType: String, body: ByteArray,
        cors: Boolean = false, cacheControl: String? = null, etag: String? = null,
    ) {
        val sb = StringBuilder("HTTP/1.1 $code ${reason(code)}\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Cache-Control: ${cacheControl ?: "no-store"}\r\n")
        if (etag != null) sb.append("ETag: $etag\r\n")
        sb.append("Connection: close\r\n")
        if (cors) sb.append("Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 304 -> "Not Modified"; 400 -> "Bad Request"
        404 -> "Not Found"; else -> "Error"
    }

    /** 结构化脱敏：拷贝 providers 并清空 apiKey 后序列化，绝不原地修改内存中的真实密钥 */
    private fun safeStoreJson(): String {
        val d = Store.data
        val safe = d.copy(providers = d.providers.map { it.copy(apiKey = "") }.toMutableList())
        return AppJson.encodeToString(StoreData.serializer(), safe)
    }

    /** 全库状态按 Store.version 增量返回：版本未变只回任务进度，不重复序列化传输整库；
     * 全量返回时脱敏 apiKey，保证电脑端只读业务数据，不泄露服务商密钥 */
    private fun stateJson(clientVersion: Int?): String {
        val v = Store.version.intValue
        val taskPart = tasksJson().removePrefix("{").removeSuffix("}")
        if (clientVersion != null && clientVersion == v)
            return "{\"ok\":true,\"v\":$v,\"unchanged\":true,$taskPart}"
        val safe = safeStoreJson()
        // 序列化期间若发生写入，保守回退版本号，避免客户端误判 unchanged 漏掉更新
        val stableV = if (Store.version.intValue == v) v else minOf(v, clientVersion ?: v)
        return "{\"ok\":true,\"v\":$stableV,\"unchanged\":false," +
            "\"server\":{\"port\":$port,\"lanUrl\":${Json.encodeToString(lanUrl())}}," +
            "\"store\":$safe,$taskPart}"
    }

    private fun recJson(r: TaskRecord): String =
        "{\"name\":${Json.encodeToString(r.name)},\"status\":${Json.encodeToString(r.status)}," +
            "\"progress\":${Json.encodeToString(r.progress)},\"error\":${Json.encodeToString(r.error)}," +
            "\"endedAt\":${r.endedAt}}"

    private fun tasksJson(): String {
        val active = TaskMonitor.active.map(::recJson).joinToString(",")
        val history = TaskMonitor.history.take(20).map(::recJson).joinToString(",")
        return "{\"active\":[$active],\"history\":[$history]," +
            "\"queued\":${GenQueue.queued},\"running\":${GenQueue.running},\"paused\":${GenQueue.paused}}"
    }

    private fun handleUpload(query: Map<String, String>, body: ByteArray): String {
        if (body.isEmpty() || body.size > 20 * 1024 * 1024) return "{\"ok\":false,\"error\":\"图片为空或超过 20MB\"}"
        val name = query["name"] ?: "upload"
        val ref = ImageRepo.save(body, "uploads", "pc_${name.substringBeforeLast('.').take(24)}")
        return "{\"ok\":true,\"ref\":${Json.encodeToString(ref)}}"
    }

    private fun bodyObj(body: ByteArray): JsonObject? =
        runCatching { Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject }.getOrNull()

    /** AI 起名同步返回候选四字书名，供电脑端弹窗直接选择 */
    private fun handleNames(body: ByteArray): String {
        val pid = bodyObj(body)?.get("projectId")?.jsonPrimitive?.content
        return runCatching {
            val names = runBlocking { suggestNames(pid) }
            "{\"ok\":true,\"names\":${Json.encodeToString(names)}}"
        }.getOrElse { "{\"ok\":false,\"error\":${Json.encodeToString(friendlyError(it.message.orEmpty()))}}" }
    }

    /** 智能断句同步返回预览文本，不自动落盘 */
    private fun handleSplit(body: ByteArray): String {
        val text = bodyObj(body)?.get("text")?.jsonPrimitive?.content.orEmpty()
        if (text.isBlank()) return "{\"ok\":false,\"error\":\"请先导入或粘贴小说正文\"}"
        return runCatching {
            val (out, msg) = runBlocking { splitSentences(text, 24, ::taskProgress) }
            "{\"ok\":true,\"text\":${Json.encodeToString(out)},\"msg\":${Json.encodeToString(msg)}}"
        }.getOrElse { "{\"ok\":false,\"error\":${Json.encodeToString(friendlyError(it.message.orEmpty()))}}" }
    }

    private fun handleAction(body: ByteArray): String {
        val obj = runCatching { Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject }.getOrNull()
            ?: return "{\"ok\":false,\"error\":\"无效 JSON\"}"
        val action = obj["action"]?.jsonPrimitive?.content ?: return "{\"ok\":false,\"error\":\"缺少 action\"}"
        fun str(key: String): String? = obj[key]?.jsonPrimitive?.content
        fun bool(key: String, default: Boolean = false): Boolean = obj[key]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: default
        return when (action) {
            "selectProject" -> runBlocking(Dispatchers.IO) {
                val pid = str("id")
                Store.update(immediate = true) { it.activeProjectId = pid.orEmpty() }
                "{\"ok\":true}"
            }
            "newProject" -> runBlocking(Dispatchers.IO) {
                val p = Store.newProject(str("name")?.take(80)?.ifBlank { "未命名漫画故事" } ?: "未命名漫画故事", str("novelText").orEmpty())
                "{\"ok\":true,\"id\":${Json.encodeToString(p.id)}}"
            }
            "saveNovel" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId"); val text = str("text").orEmpty()
                Store.update(immediate = true) { d -> d.project(pid)?.novelText = text }
                "{\"ok\":true}"
            }
            "renameProject" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId"); val name = str("name")?.trim().orEmpty()
                if (name.isEmpty()) return@runBlocking "{\"ok\":false,\"error\":\"项目名不能为空\"}"
                Store.update(immediate = true) { it.project(pid)?.name = name.take(80) }
                "{\"ok\":true}"
            }
            "clearProjectData" -> runBlocking(Dispatchers.IO) {
                Store.clearProjectData(str("projectId"))
                "{\"ok\":true}"
            }
            "analyze" -> {
                val pid = str("projectId")
                launchTask("解析小说（电脑端）") { analyzeNovel(pid.orEmpty(), ::taskProgress) }
                "{\"ok\":true,\"started\":true}"
            }
            "generatePage" -> {
                val pid = str("projectId"); val pageId = str("pageId")
                launchTask("重生成单页（电脑端）") { generatePageImage(pageId.orEmpty(), ::taskProgress, pid) }
                "{\"ok\":true,\"started\":true}"
            }
            "generatePages" -> {
                val pid = str("projectId"); val force = bool("force")
                val ids = Store.data.project(pid)?.data?.pages?.map { it.id }.orEmpty()
                launchTask("批量生图（电脑端）") { generatePagesBatch(ids, ::taskProgress, { _, _, _ -> }, pid, force) }
                "{\"ok\":true,\"started\":true}"
            }
            "generateAsset" -> {
                val pid = str("projectId"); val aid = str("assetId")
                launchTask("重生成资产图（电脑端）") { generateAssetImage(aid.orEmpty(), ::taskProgress, pid) }
                "{\"ok\":true,\"started\":true}"
            }
            "generateAssets" -> {
                val pid = str("projectId")
                launchTask("批量生成资产图（电脑端）") {
                    val d = Store.data
                    val dd = d.project(pid)?.data
                    val pages = dd?.pages.orEmpty()
                    val all = (dd?.characters.orEmpty().map { "角色" to it } +
                        dd?.scenes.orEmpty().map { "场景" to it } +
                        dd?.props.orEmpty().map { "道具" to it })
                    val eligible = all.filter { (type, a) ->
                        if (!a.image.isNullOrBlank() || a.status == "generating") false
                        else {
                            val minRefs = if (type == "场景") 5 else 2
                            val refs = pages.count { pg ->
                                if (type == "角色") pg.panels.any { a.id in it.characters }
                                else pg.panels.any { it.scene.trim() == a.name.trim() }
                            }
                            refs >= minRefs
                        }
                    }.map { it.second.id }
                    if (eligible.isEmpty()) throw IllegalStateException("没有符合门槛且未出图的资产（场景≥5页、其他≥2页）")
                    coroutineScope {
                        GenQueue.beginBatch(eligible.size)
                        try {
                            eligible.map { aid -> async {
                                var started = false
                                try {
                                    GenQueue.gate()
                                    started = true
                                    generateAssetImage(aid, ::taskProgress, pid)
                                } finally {
                                    if (started) GenQueue.taskFinished()
                                }
                            } }.forEach { it.await() }
                        } finally { GenQueue.endBatch() }
                    }
                }
                "{\"ok\":true,\"started\":true}"
            }
            "setProjectRatio" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId"); val ratio = str("ratio")
                if (ratio !in setOf("", "3:4", "2:3", "1:1", "4:3", "9:16"))
                    return@runBlocking "{\"ok\":false,\"error\":\"不支持的画幅\"}"
                Store.update(immediate = true) { it.project(pid)?.imageRatio = ratio.orEmpty() }
                "{\"ok\":true}"
            }
            "setAssetImage" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId"); val aid = str("assetId"); val field = str("field"); val ref = str("ref")
                Store.update(immediate = true) { d ->
                    val a = d.project(pid)?.data?.let { it.characters + it.scenes + it.props }?.find { it.id == aid }
                    if (a != null && ref != null) when (field) {
                        "image" -> a.image = ref
                        "refImage" -> a.refImage = ref
                    }
                }
                "{\"ok\":true}"
            }
            "setAssetPrompt" -> runBlocking(Dispatchers.IO) {
                val aid = str("assetId"); val prompt = str("prompt").orEmpty()
                Store.update(immediate = true) { d ->
                    d.projects.forEach { p ->
                        p.data?.let { it.characters + it.scenes + it.props }?.find { it.id == aid }?.let {
                            it.prompt = prompt; it.anchor = prompt
                        }
                    }
                }
                "{\"ok\":true}"
            }
            "setStyleRef" -> runBlocking(Dispatchers.IO) {
                val sid = str("styleId"); val ref = str("ref")
                Store.update(immediate = true) { d -> d.styles.find { it.id == sid }?.refImage = ref }
                "{\"ok\":true}"
            }
            "setSetting" -> runBlocking(Dispatchers.IO) {
                val key = str("key"); val value = str("value"); val pid = str("projectId")
                val allowed = setOf("imageRatio", "styleId", "pageModel", "assetModel", "wmName", "wmDisclaimer",
                    "wmNameEnabled", "wmDisclaimerEnabled", "wmPosition", "wmFontSize", "wmOpacity",
                    "wmAll", "wmFrom", "wmTo", "providerId", "chatModel", "analyzeModel", "styleModel",
                    "refModel", "reextModel", "imageModel", "maxPanels", "style", "imageSize",
                    "maxTokens", "taskConcurrent", "dialogueStyle", "layoutStyle")
                if (key !in allowed || value == null) return@runBlocking "{\"ok\":false,\"error\":\"不允许的设置项\"}"
                Store.update(immediate = true) { d ->
                    val s = d.settings
                    when (key) {
                        "imageRatio" -> if (value in setOf("3:4", "2:3", "1:1", "4:3", "9:16")) s.imageRatio = value
                        "wmNameEnabled" -> s.wmNameEnabled = value.toBoolean()
                        "wmDisclaimerEnabled" -> s.wmDisclaimerEnabled = value.toBoolean()
                        "wmName" -> s.wmName = value
                        "wmDisclaimer" -> s.wmDisclaimer = value
                        "wmPosition" -> if (value in setOf("left", "center", "right")) s.wmPosition = value
                        "wmFontSize" -> value.toIntOrNull()?.let { s.wmFontSize = it.coerceIn(8, 40) }
                        "wmOpacity" -> value.toFloatOrNull()?.let { s.wmOpacity = it.coerceIn(0.1f, 1f) }
                        "wmAll" -> s.wmAll = value.toBoolean()
                        "wmFrom" -> value.toIntOrNull()?.let { s.wmFrom = it.coerceAtLeast(1) }
                        "wmTo" -> value.toIntOrNull()?.let { s.wmTo = it.coerceAtLeast(1) }
                        "styleId" -> s.styleId = value
                        "pageModel" -> s.pageModel = value
                        "assetModel" -> s.assetModel = value
                        "providerId" -> s.providerId = value
                        "chatModel" -> s.chatModel = value
                        "analyzeModel" -> s.analyzeModel = value
                        "styleModel" -> s.styleModel = value
                        "refModel" -> s.refModel = value
                        "reextModel" -> s.reextModel = value
                        "imageModel" -> s.imageModel = value
                        "maxPanels" -> value.toIntOrNull()?.let { s.maxPanels = it.coerceIn(1, 8) }
                        "style" -> s.style = value
                        "imageSize" -> if (value in setOf("1K", "2K", "4K")) s.imageSize = value
                        "maxTokens" -> value.toIntOrNull()?.let { s.maxTokens = it.coerceIn(1024, 131072) }
                        "taskConcurrent" -> value.toIntOrNull()?.let { s.taskConcurrent = it.coerceIn(1, 8) }
                        "dialogueStyle" -> if (value in setOf("有花纹", "无花纹")) d.project(pid)?.dialogueStyle = value
                        "layoutStyle" -> if (value in setOf("适当斜切", "完全正切")) d.project(pid)?.layoutStyle = value
                    }
                }
                "{\"ok\":true}"
            }
            "queuePause" -> {
                GenQueue.paused = !GenQueue.paused
                "{\"ok\":true,\"paused\":${GenQueue.paused}}"
            }
            "queueCancel" -> {
                GenQueue.cancelRequested = true
                "{\"ok\":true}"
            }
            "deleteProject" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId")
                val target = Store.data.project(pid) ?: return@runBlocking "{\"ok\":false,\"error\":\"项目不存在\"}"
                Store.deleteProject(target.id)
                if (Store.data.activeProjectId == target.id) {
                    Store.update(immediate = true) { d ->
                        d.activeProjectId = d.projects.firstOrNull()?.id.orEmpty()
                    }
                }
                "{\"ok\":true}"
            }
            "reextractAsset" -> {
                val pid = str("projectId"); val aid = str("assetId")
                launchTask("重提取资产（电脑端）") { reextractAsset(aid.orEmpty(), ::taskProgress, pid) }
                "{\"ok\":true,\"started\":true}"
            }
            "reextractAssets" -> {
                val pid = str("projectId")
                launchTask("批量重提取资产（电脑端）") {
                    val dd = Store.data.project(pid)?.data
                    val ids = (dd?.characters.orEmpty() + dd?.scenes.orEmpty() + dd?.props.orEmpty()).map { it.id }
                    for ((i, aid) in ids.withIndex()) {
                        taskProgress("重提取 ${i + 1}/${ids.size}")
                        runCatching { reextractAsset(aid, ::taskProgress, pid) }
                    }
                }
                "{\"ok\":true,\"started\":true}"
            }
            "regenerateDescriptions" -> {
                val pid = str("projectId"); val clear = bool("clearOverride")
                launchTask("重生成描述词（电脑端）") { regenerateDescs(pid.orEmpty(), clear, ::taskProgress) }
                "{\"ok\":true,\"started\":true}"
            }
            "enhancePages" -> {
                val pid = str("projectId")
                launchTask("批量超清增强（电脑端）") {
                    Enhancer.enhanceAllPages(::taskProgress, { _, _, _ -> }, pid)
                }
                "{\"ok\":true,\"started\":true}"
            }
            "deleteAllPageImages" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId")
                var n = 0
                Store.update(immediate = true) { d ->
                    d.project(pid)?.data?.pages?.forEach { pg ->
                        if (!pg.image.isNullOrBlank()) { ImageRepo.delete(pg.image); pg.image = null; n++ }
                        pg.panels.forEach { pn ->
                            if (!pn.image.isNullOrBlank()) { ImageRepo.delete(pn.image); pn.image = null }
                        }
                        pg.status = "idle"; pg.error = null
                    }
                }
                "{\"ok\":true,\"count\":$n}"
            }
            "deletePages" -> runBlocking(Dispatchers.IO) {
                val pid = str("projectId"); val from = str("from")?.toIntOrNull() ?: 1
                val to = str("to")?.toIntOrNull() ?: Int.MAX_VALUE
                var n = 0
                Store.update(immediate = true) { d ->
                    val pages = d.project(pid)?.data?.pages ?: return@update
                    val victims = pages.mapIndexedNotNull { i, pg ->
                        val no = i + 1
                        if (no in from..to) no to pg else null
                    }.sortedByDescending { it.first }
                    for ((_, pg) in victims) {
                        pg.image?.let { ImageRepo.delete(it) }
                        pg.panels.forEach { pn -> pn.image?.let { ImageRepo.delete(it) } }
                        pages.remove(pg); n++
                    }
                }
                "{\"ok\":true,\"count\":$n}"
            }
            "deleteExportedImages" -> {
                val pid = str("projectId")
                val projName = Store.data.project(pid)?.name.orEmpty()
                val tree = Store.data.settings.exportDirUri
                if (tree.isBlank() || projName.isBlank())
                    "{\"ok\":false,\"error\":\"请先在手机 App 选择导出文件夹后再删除\"}"
                else {
                    val c = ctx ?: return@handleAction "{\"ok\":false,\"error\":\"服务未就绪\"}"
                    launchTask("一键删除已导出图片（电脑端）") {
                        val n = com.newmanhua.app.export.AlbumExporter.deleteExportedImages(
                            c, android.net.Uri.parse(tree), projName,
                        )
                        taskProgress(if (n > 0) "已删除 $n 张导出图片" else "未找到可删除的导出图片")
                    }
                    "{\"ok\":true,\"started\":true}"
                }
            }
            "addBannedWord" -> runBlocking(Dispatchers.IO) {
                val w = str("word")?.trim().orEmpty()
                if (w.isEmpty()) return@runBlocking "{\"ok\":false,\"error\":\"请输入违禁词\"}"
                Store.update(immediate = true) { d -> if (w !in d.bannedWords) d.bannedWords.add(w) }
                "{\"ok\":true}"
            }
            "removeBannedWord" -> runBlocking(Dispatchers.IO) {
                val w = str("word").orEmpty()
                Store.update(immediate = true) { d -> d.bannedWords.remove(w) }
                "{\"ok\":true}"
            }
            "saveStyle" -> runBlocking(Dispatchers.IO) {
                val sid = str("id")?.takeIf { it.isNotBlank() } ?: "st_${System.currentTimeMillis()}"
                val name = str("name")?.trim()?.ifBlank { "新画风" } ?: "新画风"
                val category = str("category")?.ifBlank { "用户" } ?: "用户"
                val prompt = str("prompt").orEmpty()
                val desc = str("description").orEmpty()
                val enabled = bool("enabled", true)
                Store.update(immediate = true) { d ->
                    val s = d.styles.find { it.id == sid }
                    if (s == null) d.styles.add(com.newmanhua.app.model.Style(
                        id = sid, name = name, category = category, prompt = prompt,
                        description = desc, enabled = enabled,
                    )) else {
                        s.name = name; s.category = category; s.prompt = prompt
                        s.description = desc; s.enabled = enabled
                    }
                }
                "{\"ok\":true,\"id\":$sid}"
            }
            "deleteStyle" -> runBlocking(Dispatchers.IO) {
                val sid = str("styleId").orEmpty()
                Store.update(immediate = true) { d ->
                    d.styles.find { it.id == sid }?.let { s ->
                        s.refImage?.let { ImageRepo.delete(it) }
                        d.styles.remove(s)
                    }
                    if (d.settings.styleId == sid) d.settings.styleId = ""
                }
                "{\"ok\":true}"
            }
            "clearStyleRef" -> runBlocking(Dispatchers.IO) {
                val sid = str("styleId").orEmpty()
                Store.update(immediate = true) { d ->
                    d.styles.find { it.id == sid }?.let { s ->
                        s.refImage?.let { ImageRepo.delete(it) }; s.refImage = null
                    }
                }
                "{\"ok\":true}"
            }
            "analyzeStyle" -> {
                val refs = obj["refs"] as? kotlinx.serialization.json.JsonArray
                val files = refs?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    ?.mapNotNull { ImageRepo.abs(it) }
                    ?.mapNotNull { f -> runCatching { f.readBytes() }.getOrNull() }.orEmpty()
                if (files.isEmpty()) "{\"ok\":false,\"error\":\"请先选择 1~6 张参考图并上传到手机\"}"
                else launchTask("图解析画风（电脑端）") {
                    val (name, prompt, negative) = analyzeStyleFromImages(files.take(6), ::taskProgress)
                    Store.update(immediate = true) { d ->
                        d.styles.add(com.newmanhua.app.model.Style(
                            id = "st_${System.currentTimeMillis()}", name = name,
                            category = "用户", prompt = prompt, negative = negative,
                        ))
                    }
                }.let { "{\"ok\":true,\"started\":true}" }
            }
            "setProviderEnabled" -> runBlocking(Dispatchers.IO) {
                val id = str("id").orEmpty(); val on = bool("enabled", true)
                Store.update(immediate = true) { d -> d.providers.find { it.id == id }?.enabled = on }
                "{\"ok\":true}"
            }
            "setProviderModelEnabled" -> runBlocking(Dispatchers.IO) {
                val id = str("id").orEmpty(); val model = str("model").orEmpty(); val on = bool("enabled", true)
                Store.update(immediate = true) { d ->
                    d.providers.find { it.id == id }?.modelEnabled?.set(model, on)
                }
                "{\"ok\":true}"
            }
            "deleteProvider" -> runBlocking(Dispatchers.IO) {
                val id = str("id").orEmpty()
                Store.update(immediate = true) { d -> d.providers.removeAll { it.id == id } }
                "{\"ok\":true}"
            }
            "restoreBuiltin" -> runBlocking(Dispatchers.IO) {
                val msg = Store.restoreBuiltin()
                "{\"ok\":true,\"message\":${Json.encodeToString(msg)}}"
            }
            "importConfig" -> runBlocking(Dispatchers.IO) {
                val text = str("text").orEmpty()
                val msg = Store.importWebConfig(text)
                "{\"ok\":true,\"message\":${Json.encodeToString(msg)}}"
            }
            "testProvider" -> {
                val id = str("id").orEmpty()
                val p = Store.data.providers.find { it.id == id }
                    ?: return@handleAction "{\"ok\":false,\"error\":\"服务商不存在\"}"
                launchTask("测试服务商连通性（电脑端）") { taskProgress(testProvider(p)) }
                "{\"ok\":true,\"started\":true}"
            }
            "fetchModels" -> {
                val id = str("id").orEmpty()
                val p = Store.data.providers.find { it.id == id }
                    ?: return@handleAction "{\"ok\":false,\"error\":\"服务商不存在\"}"
                launchTask("拉取模型列表（电脑端）") {
                    val (img, chat) = fetchModels(p)
                    Store.update(immediate = true) { d ->
                        d.providers.find { it.id == id }?.let { cur ->
                            cur.imageModels.clear(); cur.imageModels.addAll(img)
                            cur.chatModels.clear(); cur.chatModels.addAll(chat)
                        }
                    }
                    taskProgress("已拉取 ${p.name}：图像 ${img.size} / 文本 ${chat.size}")
                }
                "{\"ok\":true,\"started\":true}"
            }
            "cleanOrphanImages" -> runBlocking(Dispatchers.IO) {
                val n = Store.gcImages()
                "{\"ok\":true,\"count\":$n}"
            }
            else -> "{\"ok\":false,\"error\":\"未知操作：$action\"}"
        }
    }

    private fun taskProgress(text: String) {
        TaskMonitor.report(text)
    }

    private fun launchTask(name: String, block: suspend () -> Unit) {
        val c = ctx ?: return
        App.taskScope.launch {
            val taskId = TaskMonitor.start(name)
            withContext(TaskMonitor.taskContext(taskId)) {
                GenerationService.acquire(c, name)
                var ok = true
                var msg = ""
                try { block()                 } catch (e: Exception) {
                    ok = false; msg = friendlyError(e.message.orEmpty()).take(160)
                } finally {
                    TaskMonitor.finish(taskId, ok, msg)
                    GenerationService.release(c)
                }
            }
        }
    }

    private data class Request(
        val method: String, val path: String, val query: Map<String, String>,
        val headers: Map<String, String>, val body: ByteArray,
    )

    fun buildNotification(context: Context): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "电脑访问服务", NotificationManager.IMPORTANCE_LOW)
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            context, 1, Intent(context, WebServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val ip = lanIp(context)
        val text = if (ip == null) "仅本机可用，连接 WiFi 后电脑地址自动更新"
                   else "电脑浏览器打开 http://$ip:$port/"
        return Notification.Builder(context, CHANNEL_ID)
            .setContentTitle("漫画故事 · 电脑访问已开启")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止服务", stop)
            .build()
    }
}

/** 前台服务：保持局域网 Web 服务在切后台/锁屏时持续可用 */
class WebServerService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == LanWebServer.ACTION_STOP) {
            LanWebServer.stop()
            return START_NOT_STICKY
        }
        val notification = LanWebServer.buildNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, 2002, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            @Suppress("DEPRECATION") startForeground(2002, notification)
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        LanWebServer.stop()
        super.onDestroy()
    }
}

/** 服务端任务异常中文化，避免把英文堆栈直接显示在电脑端执行记录里 */
private fun friendlyError(msg: String): String = when {
    msg.contains("is not a descendant of", ignoreCase = true) ->
        "系统文件夹授权校验失败，请重新点「选择文件夹」授权目标目录后重试"
    msg.contains("Cleartext HTTP traffic", ignoreCase = true) ->
        "系统拦截了明文 HTTP，请确认已更新到最新版"
    msg.contains("Query不可干预", ignoreCase = true) || msg.contains("Query 不可干预", ignoreCase = true) ->
        "平台内容风控拦截，请换全新词重试，不要同义改写连投"
    msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) || msg.contains("超时", ignoreCase = true) ->
        "请求超时，请检查网络或稍后重试"
    msg.contains("Permission Denial", ignoreCase = true) ->
        "系统权限不足，请重新选择文件夹或检查存储权限"
    else -> msg
}
