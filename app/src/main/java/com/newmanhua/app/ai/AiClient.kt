package com.newmanhua.app.ai

import com.newmanhua.app.data.AppJson
import com.newmanhua.app.data.ImageRepo
import com.newmanhua.app.data.Store
import com.newmanhua.app.model.ModelCaps
import com.newmanhua.app.model.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit

val RATE_LIMIT_BACKOFF_MS = longArrayOf(30_000, 60_000, 120_000, 240_000, 300_000)

fun isRateLimit(e: Throwable): Boolean =
    Regex("HTTP 429|rate.?limit|tpm/rpm|RateLimit|限流", RegexOption.IGNORE_CASE).containsMatchIn(e.message.orEmpty())

/** 生图超时：非流式通道要等整张图画完再返回，4K 常超过 10 分钟；6 分钟会在出图前就被自己掐断 */
private const val IMAGE_TIMEOUT_MS = 900_000L

private val client = OkHttpClient.Builder()
    .connectTimeout(60, TimeUnit.SECONDS)
    .readTimeout(900, TimeUnit.SECONDS)
    .writeTimeout(900, TimeUnit.SECONDS)
    .build()

/** 生图服务商常把成图放在独立 CDN（如 r2.fycsai.com）。手机上这条域名常被运营商 DNS 污染/解析失败，
 *  报错就是「无法连接 https://r2.xxx/images/...」——生图本身已成功，只是下不回来。
 *  这里给图片下载单独准备一条 DoH 兜底解析：直连失败时用 DNS over HTTPS 拿到真实 IP 再连。 */
private val dohDns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addrs = mutableListOf<InetAddress>()
        val endpoints = listOf(
            "https://doh.pub/dns-query?name=$hostname&type=A",
            "https://1.1.1.1/dns-query?name=$hostname&type=A",
        )
        for (ep in endpoints) {
            try {
                client.newCall(
                    Request.Builder().url(ep).header("Accept", "application/dns-json").build()
                ).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val text = r.body?.string().orEmpty()
                    Regex("\"data\"\\s*:\\s*\"([0-9.]+)\"")
                        .findAll(text).forEach { m -> runCatching { addrs.add(InetAddress.getByName(m.groupValues[1])) } }
                }
            } catch (_: Exception) {
            }
            if (addrs.isNotEmpty()) break
        }
        if (addrs.isEmpty()) throw java.net.UnknownHostException(hostname)
        return addrs
    }
}

private val clientDoh = client.newBuilder().dns(dohDns).build()

/** 生成已成功但取不回来：调用方据此改走 base64 直出，绝不白丢一张图 */
class DownloadFailedException(val url: String, cause: Throwable) :
    Exception("生成已成功但图片下载不回来（$url）", cause)

/** 下载生成图片：先常规连接，DNS 失败再走 DoH 兜底；仍失败给出可操作诊断 */
/** 按已保存的链接重新取图（不重新生成）：资产「下载 / 批量下载」用这个入口 */
suspend fun fetchUrlBytes(url: String): ByteArray = downloadImage(url)

/** 每个服务商各自最近一次返回的图片 CDN 域名（从生图 url 学到）：探测必须按服务商分开记，
 *  否则换服务商后会拿「上一个服务商的被封域名」去做探测，把本来健康的通道误判成需要直出 base64 */
private val cdnHostByProvider = java.util.concurrent.ConcurrentHashMap<String, String>()
/** 探测结果缓存：域名 → (是否可直连, 到期时间)，10 分钟有效 */
private val hostProbeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()

/** 连「直连＋所有中转」都取不回的图床域名：记 30 分钟，这段时间直接让服务商直出 base64，
 *  避免每次都先白跑一轮生成 + 三次取图（用户实测：直连与中转同时被封时就是这种局面） */
private val blockedHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()

/** 本次生图要不要让服务商直出 base64（绕开图床 CDN，免代理）。
 *  auto：先探一下图片 CDN 域名通不通（HEAD，几百毫秒，不扣额度），不通就直出 base64——
 *  起因：r2.fycsai.com 在部分网络必须挂代理才取得回图，URL 模式会「生成成功但下载不回来」，
 *  用户既拿不到图又已经扣了额度。探测结果缓存 10 分钟，避免每次出图都探。 */
suspend fun shouldAskBase64(providerId: String): Boolean {
    return when (Store.data.settings.imageTransport) {
        "base64" -> true
        "url" -> false
        else -> {
            // 还没见过这个服务商返回的图床域名：不猜，按直连走一遍（取图那步本来就有「直连→中转」兜底），
            // 免得给一个健康的新服务商白白加上 base64 的分钟级等待
            val host = cdnHostByProvider[providerId] ?: return false
            val now = System.currentTimeMillis()
            // 上一轮「直连＋全部中转」都没取回：这段时间直接走 base64，不再陪跑一次生成
            blockedHosts[host]?.let { until -> if (now < until) return true }
            hostProbeCache[host]?.let { (directOk, until) -> if (now < until) return !directOk }
            // 顺序：图床直连 → 公共图片中转 → 都不通才让服务商直出 base64（那份最慢）
            var needB64 = false
            if (!cdnReachable("https://$host/")) {
                val mirrorOk = cdnReachable("https://wsrv.nl/")
                needB64 = !mirrorOk
                android.util.Log.i("AiClient",
                    "图片 CDN $host 直连不可达：改用公共中转取图（镜像${if (mirrorOk) "可达" else "也不可达，退回直出 base64"}）")
            }
            hostProbeCache[host] = !needB64 to (now + 10 * 60_000L)
            needB64
        }
    }
}

/** CDN 是否可达：只要能建连拿到 HTTP 响应就算通（403/404 也算，说明域名没被封） */
private suspend fun cdnReachable(url: String): Boolean = withContext(Dispatchers.IO) {
    val req = try { Request.Builder().url(url).head().build() } catch (e: Exception) { return@withContext false }
    for (c in listOf(clientDoh, client)) {
        try {
            val call = c.newCall(req)
            // 探测限时 4 秒：域名被封时不要让每次出图都先卡十几秒
            runCatching { call.timeout().timeout(4, java.util.concurrent.TimeUnit.SECONDS) }
            call.execute().use { _ -> return@withContext true }
        } catch (_: Exception) {
        }
    }
    false
}

/** 公共图片中转：把「取不回来的图床链接」交给中转服务端去取，再回传字节给手机。
 *  实测 wsrv.nl 对 r2.fycsai.com 的图返回 PNG 且像素级无损（解码后逐像素 diff 为 0），
 *  单图 2 秒左右；用它当直连失败的兜底，就不必为了取图挂代理，也不必让服务商直出 base64（那份要等几分钟）。 */
internal fun proxyMirrorUrls(url: String): List<Pair<String, String>> {
    val bare = url.removePrefix("https://").removePrefix("http://")
    val enc = java.net.URLEncoder.encode(bare, "UTF-8")
    val encFull = java.net.URLEncoder.encode(url, "UTF-8")
    val out = mutableListOf<Pair<String, String>>()
    // 自定义中转优先（用户自建、最稳）：约定前缀直接拼上编码后的完整链接
    val custom = Store.data.settings.imageMirrorPrefix.trim()
    if (custom.isNotEmpty()) out += "自定义中转" to custom + encFull
    out += "wsrv" to "https://wsrv.nl/?url=$enc&output=png&q=100"
    out += "weserv" to "https://images.weserv.nl/?url=$enc&output=png&q=100"
    out += "allorigins" to "https://api.allorigins.win/raw?url=$encFull"
    out += "codetabs" to "https://api.codetabs.com/v1/proxy?quest=$encFull"
    return out
}

/** 单次取图（带 UA，避免部分中转拒绝空 UA） */
private fun fetchOnce(c: OkHttpClient, target: String): ByteArray? = try {
    val call = c.newCall(Request.Builder().url(target).header("User-Agent", "Mozilla/5.0 (Android) Newmanhua").build())
    runCatching { call.timeout().timeout(25, java.util.concurrent.TimeUnit.SECONDS) }
    call.execute().use { r ->
        if (r.isSuccessful) r.body?.bytes()?.takeIf { it.isNotEmpty() } else null
    }
} catch (e: Exception) {
    null
}

private suspend fun downloadImage(url: String): ByteArray = withContext(Dispatchers.IO) {
    val tries = mutableListOf<String>()
    // 第 1 段：直连（常规解析 → DoH 兜底 → 再常规，偶发抖动）
    for (round in 0 until 3) {
        for ((name, c) in listOf("直连" to client, "DoH" to clientDoh)) {
            fetchOnce(c, url)?.let { return@withContext it }
            tries += "$name失败"
        }
        if (round < 2) delay(1200L * (round + 1))
    }
    // 第 2 段：多个公共中转依次试（各家被封情况不一样，只要有一个通就能取回）
    for ((name, target) in proxyMirrorUrls(url)) {
        fetchOnce(clientDoh, target)?.let {
            android.util.Log.i("AiClient", "图片经中转「$name」取回（${it.size} 字节）：$target")
            return@withContext it
        }
        tries += "$name失败"
    }
    // 全都不通：把这个图床记成「不可达」，下一次生图直接让服务商直出 base64，不再白跑
    url.substringAfter("://").substringBefore('/').takeIf { it.isNotBlank() }?.let {
        blockedHosts[it] = System.currentTimeMillis() + 30 * 60_000L
    }
    android.util.Log.w("AiClient", "图片全部取法失败：$tries | $url")
    throw IllegalStateException(
        "生成已成功但图片下载不回来（$url）。本次已依次尝试：${tries.distinct().joinToString("、")}。" +
            "说明该图床域名与公共中转在你当前网络都不通，已在设置里改「图片取回方式＝直出 base64」或直接等下一次生成自动切 base64",
    )
}

private fun base(url: String) = url.trimEnd('/')

private fun endpointCandidates(baseUrl: String, ep: String): List<String> {
    val b = base(baseUrl)
    return if (b.endsWith("/v1")) listOf("$b/$ep") else listOf("$b/v1/$ep", "$b/$ep")
}

private fun isConnectionError(e: Throwable): Boolean =
    e is java.net.UnknownHostException || (e is IOException &&
        Regex("timeout|reset|refused|hang up|ECONNRESET|ETIMEDOUT|ENOTFOUND|EAI_AGAIN|EPIPE|EOF", RegexOption.IGNORE_CASE)
            .containsMatchIn(e.message.orEmpty()))

/** 仅「请求尚未发出」的连接错误可安全重试（DNS/建连失败）；超时、EOF、连接重置等可能服务端已接收，
 *  对 POST 生图/解析不再重试，避免重复生成与重复计费。 */
private fun isPreSendError(e: Throwable): Boolean =
    e is java.net.UnknownHostException || e is java.net.ConnectException ||
        (e is IOException && Regex("EAI_AGAIN|ENOTFOUND|ECONNREFUSED", RegexOption.IGNORE_CASE)
            .containsMatchIn(e.message.orEmpty()))

/** 网关层瞬时拒绝（502/503/504 通常未到达模型）可安全重试；超时/EOF/连接重置及 500 仍不重试，
 *  避免服务端已接收请求时的重复生成与重复计费。 */
fun isTransientError(e: Throwable): Boolean =
    Regex("HTTP 50[234]|Bad Gateway|Service Unavailable|Gateway Timeout|服务暂时不可用|网关超时", RegexOption.IGNORE_CASE)
        .containsMatchIn(e.message.orEmpty())

/** 统一 fetch：发送前连接抖动退避重试 2 次（0.8s / 1.6s）；仍失败则给出含 URL 与原因的可操作中文诊断
 *  （对齐 web ai.ts doFetch）：长时间无响应提示换非推理模型，连接失败提示检查 Base URL / 网络 / 代理。 */
private suspend fun <T> doFetch(url: String, block: () -> T): T {
    for (attempt in 0..2) {
        try {
            return withContext(Dispatchers.IO) { block() }
        } catch (e: Exception) {
            if (attempt < 2 && isPreSendError(e)) {
                delay(800L * (attempt + 1))
                continue
            }
            if (isConnectionError(e)) {
                val cause = e.message?.take(160).orEmpty()
                if (e is java.net.SocketTimeoutException || Regex("timeout", RegexOption.IGNORE_CASE).containsMatchIn(cause)) {
                    throw IllegalStateException(
                        "请求超时（长时间无响应被中止）: $url。模型可能思考/生成过久（非流式接口要等全部生成完才返回）或服务商拥堵；若反复出现，建议换非推理模型",
                        e,
                    )
                }
                throw IllegalStateException(
                    "无法连接 $url${if (cause.isNotBlank()) "（$cause）" else ""}${if (attempt > 0) "（已重试 $attempt 次）" else ""}。" +
                        "请检查：Base URL 是否正确、网络/代理是否可达、服务商是否需要特殊网络环境",
                    e,
                )
            }
            throw e
        }
    }
    throw IllegalStateException("unreachable")
}

private fun execute(url: String, requestBuilder: Request.Builder, timeoutMs: Long): String {
    val req = requestBuilder.url(url).build()
    val timedClient = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
    timedClient.newCall(req).execute().use { res ->
        val text = res.body?.string().orEmpty()
        if (!res.isSuccessful) {
            throw IllegalStateException("请求失败 HTTP ${res.code}: ${text.take(400)}")
        }
        return text
    }
}

private suspend fun rememberProvider(provider: Provider, block: (Provider) -> Unit) {
    Store.update { d ->
        d.providers.find { it.id == provider.id }?.let(block)
    }
}

private fun capsOf(provider: Provider, model: String): ModelCaps =
    provider.modelCaps[model] ?: ModelCaps()

/** 端点探测：优先记忆端点，404/405 时清除重探 */
private suspend fun apiPost(provider: Provider, kind: String, ep: String, body: JsonObject, timeoutMs: Long = 600_000): JsonObject {
    val json = body.toString()
    val remembered = provider.endpoints[kind]
    if (remembered != null) {
        try {
            val text = doFetch(remembered) {
                execute(
                    remembered,
                    Request.Builder().post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .header("Authorization", "Bearer ${provider.apiKey}"),
                    timeoutMs,
                )
            }
            return AppJson.parseToJsonElement(text) as JsonObject
        } catch (e: Exception) {
            if (e.message?.contains("HTTP 404") == true || e.message?.contains("HTTP 405") == true) {
                rememberProvider(provider) { it.endpoints.remove(kind) }
            } else throw e
        }
    }
    var lastErr: Exception? = null
    for (url in endpointCandidates(provider.baseUrl, ep)) {
        try {
            val text = doFetch(url) {
                execute(
                    url,
                    Request.Builder().post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .header("Authorization", "Bearer ${provider.apiKey}"),
                    timeoutMs,
                )
            }
            rememberProvider(provider) { it.endpoints[kind] = url }
            return AppJson.parseToJsonElement(text) as JsonObject
        } catch (e: Exception) {
            if (e.message?.contains("HTTP 404") == true || e.message?.contains("HTTP 405") == true) {
                lastErr = e
                continue
            }
            throw e
        }
    }
    throw IllegalStateException("所有端点候选均不可用：${lastErr?.message}")
}

/** OpenAI 兼容 chat/completions（支持视觉消息），对齐 web ai.ts 的限流/上限学习逻辑 */
suspend fun chat(
    provider: Provider,
    model: String,
    messages: List<JsonObject>,
    maxTokens: Int,
    temperature: Double = 0.7,
): String {
    val caps = capsOf(provider, model)
    val capped = caps.chatMaxTokens?.let { minOf(maxTokens, it) } ?: maxTokens
    val effective = caps.reasoningMinTokens?.let { maxOf(capped, it) } ?: capped
    var payload = buildJsonObject(
        "model" to JsonPrimitive(model),
        "messages" to JsonArray(messages),
        "max_tokens" to JsonPrimitive(effective),
        "temperature" to JsonPrimitive(temperature),
    )
    var data: JsonObject
    try {
        data = apiPost(provider, "chat", "chat/completions", payload)
    } catch (e: Exception) {
        val msg = e.message.orEmpty()
        val rateLimited = isRateLimit(e)
        if (caps.chatMaxTokens == null && Regex("max_tokens|max tokens|too large|context length", RegexOption.IGNORE_CASE).containsMatchIn(msg)) {
            rememberProvider(provider) {
                it.modelCaps[model] = (it.modelCaps[model] ?: ModelCaps()).copy(chatMaxTokens = 8192)
            }
            payload = buildJsonObject(
                "model" to JsonPrimitive(model),
                "messages" to JsonArray(messages),
                "max_tokens" to JsonPrimitive(minOf(maxTokens, 8192)),
                "temperature" to JsonPrimitive(temperature),
            )
            data = apiPost(provider, "chat", "chat/completions", payload)
        } else if (rateLimited && caps.chatMaxTokens == null && effective > 8192) {
            rememberProvider(provider) {
                it.modelCaps[model] = (it.modelCaps[model] ?: ModelCaps()).copy(chatMaxTokens = 8192)
            }
            payload = buildJsonObject(
                "model" to JsonPrimitive(model),
                "messages" to JsonArray(messages),
                "max_tokens" to JsonPrimitive(8192),
                "temperature" to JsonPrimitive(temperature),
            )
            data = apiPost(provider, "chat", "chat/completions", payload)
        } else if (rateLimited && caps.chatMaxTokens != null && caps.chatMaxTokens!! > 4096) {
            val next = maxOf(4096, caps.chatMaxTokens!! / 2)
            rememberProvider(provider) {
                it.modelCaps[model] = (it.modelCaps[model] ?: ModelCaps()).copy(chatMaxTokens = next)
            }
            throw e
        } else throw e
    }
    val choice = (data["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
    val message = choice?.get("message") as? JsonObject
    val content = (message?.get("content") as? JsonPrimitive)?.content
    if (!content.isNullOrBlank()) return content
    val reasoning = (message?.get("reasoning_content") as? JsonPrimitive)?.content
    if (!reasoning.isNullOrBlank()) {
        val next = minOf(
            caps.reasoningMinTokens?.let { it * 2 } ?: maxOf(effective, 8192),
            16384,
        )
        if (caps.reasoningMinTokens == null || caps.reasoningMinTokens!! < next) {
            rememberProvider(provider) {
                it.modelCaps[model] = (it.modelCaps[model] ?: ModelCaps()).copy(reasoningMinTokens = next)
            }
            val data2 = apiPost(
                provider, "chat", "chat/completions",
                buildJsonObject(
                    "model" to JsonPrimitive(model),
                    "messages" to JsonArray(messages),
                    "max_tokens" to JsonPrimitive(next),
                    "temperature" to JsonPrimitive(temperature),
                ),
            )
            val content2 = (((data2["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)
                ?.get("message") as? JsonObject)?.get("content") as? JsonPrimitive
            if (!content2?.content.isNullOrBlank()) return content2!!.content
        }
    }
    throw IllegalStateException("文本模型返回内容为空")
}

// ---------- 尺寸表（逐字对齐 web ai.ts） ----------
/** Agnes 官方档位尺寸表（仅用于诊断展示；实际请求传 size 档位 + ratio，不传精确像素） */
private val TIER_PX = mapOf(
    "1K" to mapOf("1:1" to "1024x1024", "3:4" to "864x1152", "4:3" to "1152x864", "16:9" to "1312x736", "9:16" to "736x1312", "2:3" to "832x1248", "3:2" to "1248x832", "21:9" to "1568x672"),
    "2K" to mapOf("1:1" to "2048x2048", "3:4" to "2048x2730", "4:3" to "2304x1728", "16:9" to "2624x1472", "9:16" to "1472x2624", "2:3" to "1664x2496", "3:2" to "2496x1664", "21:9" to "3136x1344"),
    "3K" to mapOf("1:1" to "3072x3072", "3:4" to "2592x3456", "4:3" to "3456x2592", "16:9" to "3936x2208", "9:16" to "2208x3936", "2:3" to "2496x3744", "3:2" to "3744x2496", "21:9" to "4704x2016"),
    "4K" to mapOf("1:1" to "4096x4096", "3:4" to "3456x4608", "4:3" to "4608x3456", "16:9" to "5248x2944", "9:16" to "2944x5248", "2:3" to "3328x4992", "3:2" to "4992x3328", "21:9" to "6272x2688"),
)
private val PIXEL_SIZE_TABLE = mapOf(
    "1K" to mapOf("1:1" to "1024x1024", "3:4" to "864x1152", "4:3" to "1152x864", "16:9" to "1280x720", "9:16" to "720x1280", "2:3" to "832x1248", "3:2" to "1248x832", "21:9" to "1344x576"),
    "2K" to mapOf("1:1" to "2048x2048", "3:4" to "2048x2730", "4:3" to "2304x1728", "16:9" to "2048x1152", "9:16" to "1152x2048", "2:3" to "1664x2496", "3:2" to "2496x1664", "21:9" to "3024x1296"),
    "3K" to mapOf("1:1" to "2560x2560", "3:4" to "2208x2944", "4:3" to "2944x2208", "16:9" to "3328x1872", "9:16" to "1872x3328", "2:3" to "2080x3120", "3:2" to "3120x2080", "21:9" to "3696x1584"),
    "4K" to mapOf("1:1" to "2880x2880", "3:4" to "2448x3264", "4:3" to "3264x2448", "16:9" to "3840x2160", "9:16" to "2160x3840", "2:3" to "2336x3504", "3:2" to "3504x2336", "21:9" to "3696x1584"),
)

private fun standardSize(ratio: String): String {
    val parts = ratio.split(":").mapNotNull { it.toIntOrNull() }
    if (parts.size != 2) return "1024x1024"
    val (w, h) = parts
    return when {
        w > h -> "1536x1024"
        h > w -> "1024x1536"
        else -> "1024x1024"
    }
}

private fun sizeStyleFor(provider: Provider, model: String, caps: ModelCaps): String {
    caps.imageSizeFormat?.let { return it }
    val m = model.lowercase()
    if (provider.id == "agnes" && (m.startsWith("agnes-image-") || m.startsWith("agnes:agnes-image-"))) return "tier"
    return "pixel"
}

private fun sizeParams(style: String, size: String, ratio: String): Map<String, String> {
    val tier = size.uppercase()
    val r = ratio.ifEmpty { "1:1" }
    return when (style) {
        "tier" -> mapOf("size" to tier, "ratio" to r)
        "standard" -> mapOf("size" to standardSize(r))
        else -> mapOf("size" to (PIXEL_SIZE_TABLE[tier]?.get(r)
            ?: PIXEL_SIZE_TABLE[tier]?.get("1:1")
            ?: PIXEL_SIZE_TABLE["2K"]!!["1:1"]!!))
    }
}

private fun buildImageBody(
    model: String,
    prompt: String,
    sp: Map<String, String>,
    caps: ModelCaps,
    refs: List<String>,
    askBase64: Boolean = false,
): JsonObject {
    val m = mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
        "model" to JsonPrimitive(model),
        "prompt" to JsonPrimitive(prompt),
    )
    for ((k, v) in sp) m[k] = JsonPrimitive(v)
    // 默认不要 base64：实测该通道走 base64 要等 200 秒以上，URL 模式 20~25 秒就能拿到图；
    // base64 只在「链接取不回来」时作为兜底再要一次
    if (askBase64 && caps.noResponseFormatFlags != true) {
        m["return_base64"] = JsonPrimitive(true)
        m["extra_body"] = buildJsonObject("response_format" to JsonPrimitive("b64_json"))
        // 顶层 response_format 必须单列：部分服务商只认顶层字段，忽略 extra_body，于是照样返回 r2 CDN 链接，
        // 手机侧解析该 CDN 域名失败就报「无法连接 https://r2.xxx/images/...」。直出 base64 可完全绕开 CDN 下载。
        m["response_format"] = JsonPrimitive("b64_json")
    }
    if (refs.isNotEmpty()) m["image"] = JsonArray(refs.map { JsonPrimitive(it) })
    return JsonObject(m)
}

private suspend fun apiPostEdits(
    provider: Provider,
    model: String,
    prompt: String,
    sp: Map<String, String>,
    refs: List<String>,
    retryAfterClear: Boolean = true,
    askBase64: Boolean = false,
): JsonObject {
    val build = {
        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("prompt", prompt)
        sp["size"]?.let { builder.addFormDataPart("size", it) }
        sp["ratio"]?.let { builder.addFormDataPart("ratio", it) }
        // edits 通道默认只回 r2 CDN 链接，手机侧连不上就「生成成功但下载不回来」。
        // 服务商实测认这两个字段，直出 base64 可完全绕开 CDN 下载。
        if (askBase64) {
            builder.addFormDataPart("response_format", "b64_json")
            builder.addFormDataPart("return_base64", "true")
        }
        for (r in refs) {
            // 对齐 web dataUriToBlob：按 data URI 自身声明的 MIME 构造 multipart 片段
            val comma = r.indexOf(',')
            val meta = if (comma > 0 && r.startsWith("data:")) r.substring(5, comma) else "image/png"
            val mime = meta.substringBefore(';').ifEmpty { "image/png" }
            val ext = when (mime) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                else -> "png"
            }
            val raw = if (comma >= 0 && r.startsWith("data:")) r.substring(comma + 1) else r
            val bytes = Base64.getDecoder().decode(raw)
            builder.addFormDataPart("image[]", "ref.$ext", bytes.toRequestBody(mime.toMediaType()))
        }
        builder.build()
    }
    val remembered = provider.endpoints["imageEdit"]
    val candidates = if (remembered != null) listOf(remembered) else endpointCandidates(provider.baseUrl, "images/edits")
    var lastErr: Exception? = null
    for (url in candidates) {
        try {
            val text = doFetch(url) { execute(url, Request.Builder().post(build()).header("Authorization", "Bearer ${provider.apiKey}"), IMAGE_TIMEOUT_MS) }
            if (remembered == null) rememberProvider(provider) { it.endpoints["imageEdit"] = url }
            return AppJson.parseToJsonElement(text) as JsonObject
        } catch (e: Exception) {
            val msg2 = e.message.orEmpty()
            // 万一某个中转商不认 base64 标记：去掉这两个字段再发一次（参数兼容，不是同图重试）
            if (askBase64 && Regex(
                    "unknown parameter|unexpected parameter|unsupported parameter|response_format|return_base64",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(msg2)
            ) {
                return apiPostEdits(provider, model, prompt, sp, refs, retryAfterClear, askBase64 = false)
            }
            val msg = e.message.orEmpty()
            if (msg.contains("HTTP 404") || msg.contains("HTTP 405")) {
                lastErr = e
                // 对齐 web apiPostEdits：记忆端点失效时清除并重新探测候选端点
                if (remembered != null && retryAfterClear) {
                    rememberProvider(provider) { it.endpoints.remove("imageEdit") }
                    return apiPostEdits(provider, model, prompt, sp, refs, retryAfterClear = false)
                }
                continue
            }
            throw e
        }
    }
    throw IllegalStateException("所有 edits 端点候选均不可用：${lastErr?.message}")
}

private fun dataUriToBytes(dataUri: String): ByteArray {
    val comma = dataUri.indexOf(',')
    val b64 = if (comma >= 0 && dataUri.startsWith("data:")) dataUri.substring(comma + 1) else dataUri
    return Base64.getDecoder().decode(b64)
}

private suspend fun extractImage(data: JsonObject, providerId: String? = null): ByteArray {
    val item = (data["data"] as? JsonArray)?.firstOrNull()
        ?: (data["images"] as? JsonArray)?.firstOrNull()
        ?: data
    fun str(v: kotlinx.serialization.json.JsonElement?): String? = (v as? JsonPrimitive)?.content
    val b64 = if (item is JsonPrimitive) item.content
    else str((item as? JsonObject)?.get("b64_json")) ?: str((item as? JsonObject)?.get("image"))
    if (!b64.isNullOrBlank() && !b64.startsWith("http")) return dataUriToBytes(b64)
    val obj = item as? JsonObject
    val url = str(obj?.get("url")) ?: str(obj?.get("image_url"))
        ?: str((obj?.get("image_url") as? JsonObject)?.get("url"))
    if (!url.isNullOrBlank() && url.startsWith("http")) {
        url.substringAfter("://").substringBefore('/').takeIf { it.isNotBlank() }?.let {
            if (providerId != null) cdnHostByProvider[providerId] = it
        }
        return try {
            downloadImage(url)
        } catch (e: Exception) {
            throw DownloadFailedException(url, e)
        }
    }
    throw IllegalStateException("图像模型未返回图片: ${data.toString().take(300)}")
}

/** 生图：对齐 web 的 generations / edits 自动切换与 response_format 标记降级。
 *  expectedRatio 非空时做落盘前画幅校验：服务端偶发把 3:4 漂移成 2:3 / 3:2，
 *  不符则自动重发（绝不裁切、绝不保存错误画幅），最多 4 次。 */
suspend fun generateImage(
    provider: Provider,
    model: String,
    prompt: String,
    size: String,
    ratio: String,
    refs: List<String>,
    category: String,
    prefix: String,
    expectedRatio: String? = null,
    onLog: ((String) -> Unit)? = null,
): String {
    val caps = capsOf(provider, model)
    val style = sizeStyleFor(provider, model, caps)
    val sp = sizeParams(style, size, ratio)
    val hasRefs = refs.isNotEmpty()

    // 先走 URL 模式（实测 2K/4K 都只要 20~25 秒拿到链接，比 base64 直出快十倍）；
    // 链接取不回来时才改走 base64 直出（慢，但不会因为 CDN 域名不可达而白丢一张成图）。
    // 只走 URL 模式（20~25 秒回图）；链接取不到时把 DownloadFailedException 抛给上层，
    // 由上层把链接存下来，用户网络恢复后点「下载」重取，不重画、不浪费额度
    // 图床域名取不回时的免代理方案：本次直接让服务商内联返回 base64（同一请求，不重画、不多扣额度）
    val askB64 = shouldAskBase64(provider.id)
    suspend fun callEdits(): ByteArray = extractImage(apiPostEdits(provider, model, prompt, sp, refs, askBase64 = askB64), provider.id)

    fun isImageSizeError(msg: String): Boolean = Regex(
        "尺寸|size.{0,24}(无效|不支持|错误|invalid|not allowed|exceeds)|invalid.{0,24}size|resolution.{0,24}(invalid|unsupported)|像素|exceeds|maximum.*size",
        RegexOption.IGNORE_CASE,
    ).containsMatchIn(msg)

    fun sizeReject(channel: String, msg: String): IllegalStateException {
        val tier = size.uppercase()
        val r = ratio.ifEmpty { "1:1" }
        val expect = if (style == "tier") TIER_PX[tier]?.get(r)?.let { "（文档预期 $it）" }.orEmpty() else ""
        return IllegalStateException(
            "[$model] $channel 尺寸参数被拒绝：档位 $tier / 比例 $r → $sp$expect。" +
                "请检查该模型的 imageSizeFormat 标注（tier=档位+比例 / px=精确像素）是否与服务商实际支持一致；原始错误：${msg.take(180)}",
        )
    }

    suspend fun generateOnce(): ByteArray {
        if (hasRefs && caps.refMode == "edits") {
            return try {
                callEdits()
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                if (isImageSizeError(msg)) throw sizeReject("images/edits", msg)
                throw e
            }
        }

        return try {
            val data = apiPost(provider, "image", "images/generations", buildImageBody(model, prompt, sp, caps, refs, askBase64 = askB64), IMAGE_TIMEOUT_MS)
            extractImage(data, provider.id)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            // 降级顺序逐条对齐 web：参考图不被 generations 接受 → 改走 edits；不认标记 → 去掉；尺寸被拒 → 诊断文案
            // 有参考图却被 generations 拒绝：不同中转商文案不一致——有的给 unexpected_image_input，
            // 有的只给 invalid_request + 「图片输入和回调参数」这类泛化文案（gpt-image-2.6-r2 实测如此），
            // 后者不补充判定就永远不会回退到 edits，用户只看到「模型无法访问」。
            val refRejected = hasRefs && caps.refMode != "edits" && (
                Regex("unexpected_image_input|不接受参考图|不接受.*蒙版|图片编辑接口", RegexOption.IGNORE_CASE).containsMatchIn(msg) ||
                    (msg.contains("图片输入") && Regex("invalid_request|参数无效|bad request", RegexOption.IGNORE_CASE).containsMatchIn(msg))
                )
            if (refRejected) {
                rememberProvider(provider) {
                    it.modelCaps[model] = (it.modelCaps[model] ?: ModelCaps()).copy(refMode = "edits")
                }
                return callEdits()
            }
            val isParamFlag = Regex("unknown parameter|unexpected parameter|unsupported parameter|return_base64|response_format|extra_body", RegexOption.IGNORE_CASE).containsMatchIn(msg)
                && !isImageSizeError(msg)
            if (caps.noResponseFormatFlags != true && isParamFlag) {
                rememberProvider(provider) {
                    it.modelCaps[model] = (it.modelCaps[model] ?: ModelCaps()).copy(noResponseFormatFlags = true)
                }
                val data2 = apiPost(provider, "image", "images/generations", buildImageBody(model, prompt, sp, caps.copy(noResponseFormatFlags = true), refs, askBase64 = true), IMAGE_TIMEOUT_MS)
                return extractImage(data2, provider.id)
            }
            if (isImageSizeError(msg)) throw sizeReject("images/generations", msg)
            throw e
        }
    }

    val target = ImageRepo.ratioOf(expectedRatio)
    // 只调一次：比例不合时优先「裁切归一」而不是重画重试（重试 4 次等于白花 4 次额度，还让用户等更久）
    val bytes = generateOnce()
    val actual = ImageRepo.ratioOf(bytes)
    if (target == null || actual == null || kotlin.math.abs(actual - target) / target <= 0.015f) {
        return ImageRepo.save(bytes, category, prefix)
    }
    val fitted = try {
        ImageRepo.fitRatio(bytes, target)
    } catch (e: Exception) {
        throw IllegalStateException(
            "[$model] 服务端返回画幅与设置 $expectedRatio 不一致（${bytes.size} 字节、实际宽高比 ${"%.3f".format(actual)}）。" +
                "偏差过大无法自动裁切归一，已丢弃这张图（未保存），请重试或换页模型。原因：${e.message}",
        )
    }
    return ImageRepo.save(fitted, category, prefix)
}

private fun buildJsonObject(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject = JsonObject(pairs.toMap())

fun resolveModel(key: String, kind: String): Pair<Provider, String> {
    val raw = key.trim()
    val pid: String
    val model: String
    if (raw.contains(":")) {
        val i = raw.indexOf(':')
        pid = raw.substring(0, i)
        model = raw.substring(i + 1)
    } else {
        pid = Store.data.settings.providerId
        model = raw
    }
    // 逐字对齐 web routes.ts resolveModel（含错误引导文案；允许空 apiKey 以兼容本地代理）
    val kindLabel = if (kind == "chat") "文本" else "图像"
    val p = Store.data.providers.find { it.id == pid }
        ?: throw IllegalStateException("未找到「${kindLabel}模型」对应的服务商（$pid），请到「API 配置」检查")
    if (!p.enabled) throw IllegalStateException("服务商「${p.name}」已被禁用，请先启用")
    if (model.isEmpty()) throw IllegalStateException("未设置${kindLabel}模型，请到「API 配置」选择")
    if (p.modelEnabled[model] == false)
        throw IllegalStateException("模型 $model 在服务商「${p.name}」下已被停用，请到「API 配置」的该服务商勾选启用")
    return p to model
}

/** 逐字对齐 web ai.ts 的模型分类正则 */
private val NON_TEXT_MODEL_RE = Regex(
    "image|img|flux|dall|sd3|sdxl|seedream|seededit|seedance|banana|kolors|cogview|photo|picture|vision-?gen|ideogram|recraft|midjourney|veo|kling|sora|runway|muse|firefly|adx3|minimax-h3|video",
    RegexOption.IGNORE_CASE,
)
private val IMAGE_MODEL_RE = Regex(
    "image|img|flux|dall|sd3|sdxl|seedream|seededit|banana|kolors|cogview|photo|picture|vision-?gen|ideogram|recraft|midjourney|muse|adx3|qwen-image|wan2",
    RegexOption.IGNORE_CASE,
)

/** 服务商连通性测试：逐个尝试已启用的文本模型（对齐 web testProvider） */
suspend fun testProvider(provider: Provider): String {
    val t0 = System.currentTimeMillis()
    val candidates = provider.chatModels.filter {
        provider.modelEnabled[it] != false && !NON_TEXT_MODEL_RE.containsMatchIn(it)
    }.take(6)
    if (candidates.isEmpty()) return "该服务商没有可用文本模型（仅有图像/视频模型），无法用文本请求检测"
    val failures = mutableListOf<String>()
    for (model in candidates) {
        try {
            val reply = chat(provider, model, listOf(
                buildJsonObject("role" to JsonPrimitive("user"), "content" to JsonPrimitive("请回复两个字：正常")),
            ), 256)
            return "连通正常（${System.currentTimeMillis() - t0}ms，模型 $model）：${reply.trim().take(40)}"
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            failures.add("$model: ${msg.take(60)}")
            // 鉴权失败换模型无用，立即停止；正文为空则继续试下一个（对齐 web testProvider）
            if (Regex("401|403|unauthorized|invalid.*(api.?key|token)|鉴权", RegexOption.IGNORE_CASE).containsMatchIn(msg)) break
            if (Regex("返回内容为空|content.*empty", RegexOption.IGNORE_CASE).containsMatchIn(msg)) continue
        }
    }
    return "检测失败：${failures.take(3).joinToString("；").take(300)}"
}

/** 从 /models 拉取模型列表并按图像/文本分类（对齐 web fetchModels） */
suspend fun fetchModels(provider: Provider): Pair<MutableList<String>, MutableList<String>> {
    val remembered = provider.endpoints["models"]
    val urls = if (remembered != null) listOf(remembered) else endpointCandidates(provider.baseUrl, "models")
    var lastErr: Exception? = null
    for (url in urls) {
        try {
            val text = doFetch(url) {
                execute(url, Request.Builder().get().header("Authorization", "Bearer ${provider.apiKey}"), 30_000)
            }
            rememberProvider(provider) { it.endpoints["models"] = url }
            val root = AppJson.parseToJsonElement(text)
            val list = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: JsonArray(emptyList())
                else -> JsonArray(emptyList())
            }
            val images = mutableListOf<String>()
            val chats = mutableListOf<String>()
            for (item in list) {
                val obj = item as? JsonObject ?: continue
                val id = ((obj["id"] as? JsonPrimitive)?.content
                    ?: (obj["model"] as? JsonPrimitive)?.content
                    ?: (obj["name"] as? JsonPrimitive)?.content).orEmpty()
                if (id.isBlank()) continue
                if (NON_TEXT_MODEL_RE.containsMatchIn(id)) {
                    if (IMAGE_MODEL_RE.containsMatchIn(id)) images.add(id)
                    continue
                }
                chats.add(id)
            }
            return images to chats
        } catch (e: Exception) {
            lastErr = e
            val msg = e.message.orEmpty()
            if (msg.contains("HTTP 404") || msg.contains("HTTP 405")) {
                // 记忆端点失效时清除记忆并以已清副本重新探测（provider 是值对象，必须传副本，否则无限递归）
                if (remembered != null) {
                    rememberProvider(provider) { it.endpoints.remove("models") }
                    return fetchModels(provider.copy(endpoints = (provider.endpoints - "models").toMutableMap()))
                }
                continue
            }
            throw IllegalStateException("拉取模型失败 ${msg.take(300)}")
        }
    }
    throw IllegalStateException("拉取模型失败：所有端点候选均不可用（${urls.joinToString(", ")}）：${lastErr?.message}")
}
