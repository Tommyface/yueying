package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 黄果旧版（id=huangguo-legacy）：私有 API + AES，照黄瓜模式。
 *
 * 协议密钥（interfaceKey/parameterKey/parameterIv）不硬编码，冷启动时从官网
 * 前端 main-*.js 动态提取并进程内缓存；访客登录 POST /api/app/mine/login/h5
 * 拿 token，请求参数 AES-128-CBC 加密后放 data（GET 走 query、POST 走 body），
 * 响应 data 在 hash=true 时为 base64 密文（前 12 字节 nonce + 派生密钥
 * AES-256-CBC，与黄瓜响应解密同构）。
 *
 * 线路：官网脚本公布的新线路只支持新版接口（playlet 端点 404），旧版
 * playlet 端点只在旧线路上存在，故建会话前先无鉴权探活
 * /api/app/playlet-tab/all（回 5005 no token = 端点存在，404 跳过），
 * 再在同一线路登录（token 与线路绑定，跨线路复用会挂起）。
 *
 * 只接公开/游客内容：详情对锁定集也下发 videoUrl，必须按 unlockType 把关
 * （1=免费，2=金币，3=会员，2026-12-27 实测），非免费集 resolve 抛
 * LOGIN_REQUIRED，不取流、不绕付费。无服务端搜索端点，search 为各 tab
 * 第一页本地过滤。封面为 XOR 加密图（前 100 字节异或 imgKey），此处只给
 * URL，解密需 CoverImage 名单加 lkkwip.cn/zdmhyg.cn。
 */
class HuangguoLegacyAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val searchLocalOnly = true // 各 tab 首页本地过滤（P2-42）

    private data class Protocol(val interfaceKey: String, val paramKey: String, val paramIv: String)

    private class ApiError(val code: String, message: String) : Exception(message)

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private var protocol: Protocol? = null
    private var base = ""
    private var token = ""
    private var hostCursor = 0
    private val devId: String = run {
        val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        bytes.joinToString("") { "%02X".format(it) } + System.currentTimeMillis().toString()
    }
    @Volatile private var tabsCache: Pair<Long, List<Category>>? = null
    // search 各 tab 并发写第一页缓存，须并发结构（P1-14）
    private val firstPageCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Item>>>()

    private fun hosts(): List<String> =
        (manifest.baseUrls + FALLBACK_HOSTS)
            .map { it.trim().trimEnd('/') }
            .filter { it.startsWith("https://") }
            .distinct()

    private fun xUserAgent(): String =
        "BuildID=com.abc.Butterfly;SysType=ios;DevID=$devId;Ver=1.0.0;DevType=iPhone;" +
            "DeviceBrand=APPLE;DeviceModel=iPhone;SystemName=iOS;SystemVersion=18.7;" +
            "Terminal=1;IsH5=1;Sid=00000000000000000000000000000000"

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    /** 响应解密：nonce 派生 AES-256 key/iv 后 CBC 解密（与黄瓜同构）。 */
    private fun decryptPayload(cipherB64: String, interfaceKey: String): String {
        val c = runCatching { java.util.Base64.getMimeDecoder().decode(cipherB64) }
            .getOrElse { java.util.Base64.getUrlDecoder().decode(cipherB64) }
        require(c.size > 12) { "密文过短" }
        val nonce = c.copyOfRange(0, 12)
        val body = c.copyOfRange(12, c.size)
        val combined = interfaceKey.toByteArray() + nonce
        val half = combined.size / 2
        val keySeed = sha256(combined).copyOfRange(8, 24)
        val left = sha256(keySeed + combined.copyOfRange(0, half))
        val right = sha256(combined.copyOfRange(half, combined.size) + keySeed)
        val key = left.copyOfRange(0, 8) + right.copyOfRange(8, 24) + left.copyOfRange(24, 32)
        val iv = right.copyOfRange(0, 4) + left.copyOfRange(12, 20) + right.copyOfRange(28, 32)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    /** 参数加密：AES-128-CBC，key/iv 为前端公布的 parameterKey/parameterIv。 */
    private fun encryptParam(params: JsonObject, p: Protocol): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(p.paramKey.toByteArray(), "AES"),
            IvParameterSpec(p.paramIv.toByteArray()),
        )
        return java.util.Base64.getEncoder()
            .encodeToString(cipher.doFinal(params.toString().toByteArray(Charsets.UTF_8)))
    }

    private suspend fun rawRequest(
        method: String, url: String, body: String?, tok: String,
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("temp", "test")
            .header("X-User-Agent", xUserAgent())
            .header("Origin", FRONTEND)
            .header("Referer", "$FRONTEND/")
            .header("User-Agent", UA)
        if (tok.isNotBlank()) builder.header("Authorization", tok)
        if (method == "POST") {
            builder.post((body ?: "{}").toRequestBody("application/json".toMediaType()))
        }
        try {
            val resp = context.execute(builder.build())
            resp.status to resp.body
        } catch (e: IOException) {
            throw SourceException(SourceError.NETWORK, "黄果旧版网络错误: ${e.message}", e)
        }
    }

    /** 从官网前端脚本提取协议密钥（进程内缓存，密钥轮换时重启 App 即刷新）。 */
    private suspend fun fetchProtocol(): Protocol {
        cachedProtocol?.let { return it }
        val (_, page) = rawRequest("GET", "$FRONTEND/", null, "")
        val scriptPath = Regex("""<script\b[^>]*\bsrc=["']([^"']+)["']""")
            .findAll(page).map { it.groupValues[1] }
            .firstOrNull { "/main-" in it && it.endsWith(".js") }
            ?: throw SourceException(SourceError.PARSE, "黄果官网未提供接口脚本")
        val scriptUrl = when {
            scriptPath.startsWith("https://") -> scriptPath
            scriptPath.startsWith("/") -> FRONTEND + scriptPath
            else -> "$FRONTEND/$scriptPath"
        }
        if (!scriptUrl.startsWith(FRONTEND)) {
            throw SourceException(SourceError.PARSE, "黄果官网脚本域名异常")
        }
        val (_, script) = rawRequest("GET", scriptUrl, null, "")
        fun value(name: String): String =
            Regex("""["']""" + Regex.escape(name) + """["']\s*[:,]\s*["']([^"'\\\r\n]+)["']""")
                .find(script)?.groupValues?.get(1).orEmpty()
        val p = Protocol(value("interfaceKey"), value("parameterKey"), value("parameterIv"))
        if (p.interfaceKey.isEmpty() || p.paramKey.length != 16 || p.paramIv.length != 16) {
            throw SourceException(SourceError.PARSE, "黄果官网协议已变化，无法识别接口参数")
        }
        cachedProtocol = p
        return p
    }

    /** 单次 API 调用：组包、验 envelope code、按 hash 解密 data。 */
    private suspend fun apiRaw(
        host: String, method: String, path: String, params: JsonObject?, tok: String, p: Protocol,
    ): JsonElement {
        var url = host + path
        var body: String? = null
        if (params != null) {
            val enc = encryptParam(params, p)
            if (method == "GET") {
                url += "?data=" + URLEncoder.encode(enc, "UTF-8")
            } else {
                body = buildJsonObject { put("data", enc) }.toString()
            }
        }
        val (status, text) = rawRequest(method, url, body, tok)
        if (status !in 200..299) throw ApiError(status.toString(), "HTTP $status $path")
        val env = runCatching { json.parseToJsonElement(text).jsonObject }
            .getOrElse { throw SourceException(SourceError.PARSE, "黄果旧版响应非 JSON: $path") }
        val code = env["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (code.isNotEmpty() && code != "200" && code != "0") {
            throw ApiError(code, env["msg"]?.jsonPrimitive?.contentOrNull ?: "黄果旧版接口错误")
        }
        val data = env["data"] ?: throw SourceException(SourceError.PARSE, "黄果旧版未返回数据: $path")
        val hashEl = env["hash"]?.jsonPrimitive
        val hashOn = hashEl?.booleanOrNull == true ||
            (hashEl?.isString == true &&
                hashEl.content.trim().lowercase() !in setOf("", "false", "0", "null"))
        return if (hashOn && data is JsonPrimitive && data.isString) {
            json.parseToJsonElement(decryptPayload(data.content, p.interfaceKey))
        } else {
            data
        }
    }

    /** 建会话（调用方持 mutex）：探活选线路 → 同线路访客登录。 */
    private suspend fun ensureSessionLocked() {
        if (token.isNotBlank() && base.isNotBlank() && protocol != null) return
        val p = protocol ?: fetchProtocol().also { protocol = it }
        val candidates = hosts()
        var last: Exception? = null
        for (offset in candidates.indices) {
            val index = (hostCursor + offset) % candidates.size
            val host = candidates[index]
            try {
                // 无鉴权探活：playlet 端点存在回 5005，新版线路回 404
                val (probeStatus, probeText) =
                    rawRequest("GET", "$host/api/app/playlet-tab/all", null, "")
                if (probeStatus == 404) continue
                val probeCode = runCatching {
                    json.parseToJsonElement(probeText).jsonObject["code"]
                        ?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (probeCode !in setOf("5005", "200", "5009")) continue
                val login = apiRaw(
                    host, "POST", "/api/app/mine/login/h5",
                    buildJsonObject {
                        put("devID", devId)
                        put("sysType", "ios")
                        put("isAppStore", false)
                    },
                    "", p,
                ).jsonObject
                val tok = login["token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (tok.isBlank() || tok.any { it.isWhitespace() }) {
                    last = SourceException(SourceError.LOGIN_REQUIRED, "黄果访客登录未返回有效令牌")
                    continue
                }
                base = host
                token = tok
                hostCursor = index
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 含 4007 登录限流：换下一线路，不在同线路重试登录
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果旧版全部线路不可用")
    }

    private fun isTokenExpired(e: ApiError): Boolean =
        e.code == "5005" || e.code == "5009" ||
            e.message.orEmpty().contains("invalid token", ignoreCase = true) ||
            e.message.orEmpty().contains("no token", ignoreCase = true) ||
            e.message.orEmpty().contains("用户信息已经过期") ||
            e.message.orEmpty().contains("token异常") ||
            e.message.orEmpty().contains("token 异常")

    /** 带会话的 API 调用：token 过期重登一次，线路故障换线重试。 */
    private suspend fun api(method: String, path: String, params: JsonObject? = null): JsonElement {
        var last: Exception? = null
        var reloginTried = false
        repeat(hosts().size + 1) {
            val (host, tok, p) = mutex.withLock {
                ensureSessionLocked()
                Triple(base, token, protocol!!)
            }
            try {
                return apiRaw(host, method, path, params, tok, p)
            } catch (e: ApiError) {
                last = e
                when {
                    isTokenExpired(e) && !reloginTried -> {
                        reloginTried = true
                        mutex.withLock { if (base == host) token = "" }
                    }
                    e.code == "404" || e.code == "4007" || e.code.toIntOrNull()?.let { it >= 500 } == true -> {
                        mutex.withLock {
                            if (base == host) {
                                token = ""
                                hostCursor = (hostCursor + 1) % hosts().size
                            }
                        }
                    }
                    else -> throw SourceException(
                        SourceError.PARSE, "黄果旧版接口失败 code=${e.code} ${e.message}",
                    )
                }
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e // 内容不存在/需登录换域名也一样（P2-29）
                last = e
                mutex.withLock {
                    if (base == host) {
                        token = ""
                        hostCursor = (hostCursor + 1) % hosts().size
                    }
                }
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果旧版全部线路不可用")
    }

    private fun JsonObject.str(k: String): String? =
        this[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }

    private fun JsonObject.int(k: String): Int? = str(k)?.toDoubleOrNull()?.toInt()

    /** 封面相对路径补域名：upload* 走 pic 域名，其余走图片 CDN（XOR 加密图）。 */
    private fun coverUrl(o: JsonObject): String? {
        val fields = listOf(
            "coverUrl", "cover_url", "cover", "imageUrl", "image_url",
            "image", "img", "pic", "picture", "poster", "thumb", "thumbnail",
        )
        for (field in fields) {
            val el = o[field] ?: continue
            val raw = when (el) {
                is JsonPrimitive -> el.contentOrNull
                is JsonObject -> el.str("url") ?: el.str("path") ?: el.str("src")
                else -> null
            }?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val address = if (raw.startsWith("//")) "https:$raw" else raw
            if (address.startsWith("https://") || address.startsWith("http://")) return address
            if (address.contains("..") || address.contains("://")) continue
            val path = address.trimStart('/')
            return if (path.startsWith("upload/") || path.startsWith("upload_01/")) {
                "https://pic.zdmhyg.cn/$path"
            } else {
                "https://zzzznnn.lkkwip.cn/$path"
            }
        }
        return null
    }

    private fun toItem(o: JsonObject): Item? {
        val id = o.str("id") ?: return null
        val payLabel = when (o.str("paymentMark")?.lowercase() ?: o.int("payType")?.toString()) {
            "free", "0" -> "免费"
            "coin", "1" -> "金币"
            "vip", "2" -> "会员"
            else -> null
        }
        val subtitle = listOfNotNull(
            payLabel,
            o.int("totalEpisode")?.takeIf { it > 0 }?.let { "共${it}集" },
        ).joinToString(" · ").takeIf { it.isNotEmpty() }
        return Item(
            ItemRef(manifest.id, id),
            o.str("title") ?: o.str("name") ?: "黄果短剧 $id",
            coverUrl(o),
            subtitle = subtitle,
        )
    }

    private suspend fun tabs(): List<Category> {
        tabsCache?.let { (at, cached) ->
            if (System.currentTimeMillis() - at < 10 * 60_000) return cached
        }
        val data = api("GET", "/api/app/playlet-tab/all")
        val list = when (data) {
            is JsonArray -> data
            is JsonObject -> data["list"] as? JsonArray
            else -> null
        } ?: throw SourceException(SourceError.PARSE, "黄果旧版分类解析失败")
        val categories = list.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            Category(id, o.str("name") ?: id)
        }
        if (categories.isEmpty()) {
            throw SourceException(SourceError.EMPTY, "黄果旧版未返回可用分类")
        }
        tabsCache = System.currentTimeMillis() to categories
        return categories
    }

    override suspend fun categories(): List<Category> = tabs()

    private suspend fun tabPage(tabId: String, page: Int): List<Item> {
        if (page == 1) {
            firstPageCache[tabId]?.let { (at, cached) ->
                if (System.currentTimeMillis() - at < 5 * 60_000) return cached
            }
        }
        val data = api(
            "GET", "/api/app/playlet/home/tab/" + URLEncoder.encode(tabId, "UTF-8"),
            buildJsonObject {
                put("pageNumber", page.toString())
                put("pageSize", "20")
                put("tabSortType", "1")
            },
        )
        val list = when (data) {
            is JsonArray -> data
            is JsonObject -> data["list"] as? JsonArray
            else -> null
        } ?: return emptyList()
        val items = list.mapNotNull { (it as? JsonObject)?.let(::toItem) }
        if (page == 1) firstPageCache[tabId] = System.currentTimeMillis() to items
        return items
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val tabId = query.categoryId?.takeIf { it.isNotBlank() }
            ?: tabs().first().id
        val items = tabPage(tabId, query.page.coerceAtLeast(1))
        return Page(items, hasMore = items.size >= 20)
    }

    /** 无服务端搜索：各 tab 第一页本地标题过滤（与真果鉴 localSearch 同策）。 */
    override suspend fun search(query: SearchQuery): Page<Item> {
        val keyword = query.keyword.trim()
        if (keyword.isEmpty() || query.page > 1) return Page(emptyList(), hasMore = false)
        val perTab = coroutineScope {
            tabs().map { tab ->
                async { runCatchingCancellable { tabPage(tab.id, 1) }.getOrDefault(emptyList()) }
            }.awaitAll()
        }
        val items = perTab.flatten()
            .filter { it.title.contains(keyword, ignoreCase = true) }
            .distinctBy { it.ref.rawId }
        return Page(items, hasMore = false)
    }

    private suspend fun detailData(rawId: String): JsonObject =
        api("GET", "/api/app/playlet/detail/" + URLEncoder.encode(rawId, "UTF-8")).jsonObject

    private suspend fun chaptersOf(rawId: String, detail: JsonObject): List<JsonObject> {
        val fromDetail = (detail["chapters"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }.orEmpty()
        if (fromDetail.isNotEmpty()) return fromDetail
        val data = runCatchingCancellable {
            api("GET", "/api/app/playlet-chapter/list/" + URLEncoder.encode(rawId, "UTF-8"))
        }.getOrNull() ?: return emptyList()
        val list = when (data) {
            is JsonArray -> data
            is JsonObject -> data["list"] as? JsonArray
            else -> null
        } ?: return emptyList()
        return list.mapNotNull { it as? JsonObject }
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val data = detailData(ref.rawId)
        val chapters = chaptersOf(ref.rawId, data)
            .sortedBy { it.int("currentEpisode") ?: Int.MAX_VALUE }
        val episodes = chapters.mapIndexed { i, ch ->
            val seq = ch.int("currentEpisode")?.takeIf { it > 0 } ?: i + 1
            val locked = ch.int("unlockType")?.let { it != 1 } == true
            val name = ch.str("title") ?: "第${seq}集"
            Episode(
                EpisodeRef(manifest.id, ref.rawId, "1", ch.str("id") ?: seq.toString()),
                if (locked) "$name（需解锁）" else name,
                i,
            )
        }
        val item = toItem(data)?.copy(ref = ref)
            ?: Item(ref, data.str("title") ?: "黄果短剧 ${ref.rawId}", coverUrl(data))
        return Detail(
            item,
            data.str("summary") ?: data.str("desc") ?: data.str("description") ?: data.str("intro"),
            listOf(PlayLine("1", "默认线路", episodes)),
        )
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val data = detailData(episode.itemId)
        val chapter = chaptersOf(episode.itemId, data)
            .firstOrNull { it.str("id") == episode.episodeId }
            ?: throw SourceException(SourceError.NOT_FOUND, "黄果旧版未找到该集")
        // 锁定集也下发 videoUrl，必须先按 unlockType 把关，不取流
        when (val unlockType = chapter.int("unlockType")) {
            null, 1 -> Unit
            2 -> throw SourceException(SourceError.LOGIN_REQUIRED, "该集需金币解锁")
            3 -> throw SourceException(SourceError.LOGIN_REQUIRED, "该集需会员")
            else -> throw SourceException(
                SourceError.LOGIN_REQUIRED, "该集需解锁（unlockType=$unlockType）",
            )
        }
        val videoUrl = chapter.str("videoUrl")
            ?: throw SourceException(SourceError.LOGIN_REQUIRED, "该集未下发播放地址")
        val url = if (videoUrl.startsWith("http://") || videoUrl.startsWith("https://")) {
            videoUrl
        } else {
            val (host, tok) = mutex.withLock {
                ensureSessionLocked()
                base to token
            }
            host + "/api/app/vid/h5/m3u8/" +
                URLEncoder.encode(videoUrl.trim('/'), "UTF-8").replace("+", "%20") +
                "?token=" + URLEncoder.encode(tok, "UTF-8") +
                "&c=" + URLEncoder.encode(CDN, "UTF-8")
        }
        return listOf(
            Stream(
                url,
                mapOf(
                    "Referer" to "$FRONTEND/",
                    "Origin" to FRONTEND,
                    "User-Agent" to UA,
                ),
            ),
        )
    }

    companion object {
        private const val FRONTEND = "https://d2pypzndaqisk.cloudfront.net"
        private const val CDN = "https://sjljsla.lkkwip.cn"
        private const val UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.6 Mobile/15E148 Safari/604.1"

        /** 旧版 playlet 端点所在线路（官网脚本的新线路 playlet 端点 404，探活会跳过）。 */
        private val FALLBACK_HOSTS = listOf(
            "https://hgghts.rlkfus.cn",
            "https://4a6xf.com",
            "https://d18ka9rqpfd3lo.cloudfront.net",
            "https://dr6skssi3nxbk.cloudfront.net",
            "https://d37n0wjehmw08f.cloudfront.net",
        )

        @Volatile
        private var cachedProtocol: Protocol? = null
    }
}
