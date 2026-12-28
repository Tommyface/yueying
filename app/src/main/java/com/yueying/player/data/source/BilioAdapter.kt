package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * bilio9（逼哩逼哩 App 逆向）：与黄瓜同家族协议 v2。
 * 1) POST /api/app/auth/hmackey {DevID} 取动态 hmacKey/encryptKey；
 * 2) 签名 HMAC-SHA1(hmacKey, "token&path&userAgent&ts&nonce")，
 *    userAgent 必须以 DevID= 开头，头 X-Hmac-Version: 2；
 * 3) 响应 data 密文：前 12 字节 nonce，密钥由 encryptKey+nonce 派生
 *    （同黄瓜 derive），AES-256-CBC。
 * 云电脑 IP 游客登录返回 6004 账户禁止登陆，列表/详情/取流未实测，
 * 路径取自 App 字符串（playlet/feed|search|detail|play），真机验证。
 */
class BilioAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val hosts = listOf(
        "https://d1yf4shiabplaw.cloudfront.net",
        "https://d2deyaeqecmerw.cloudfront.net",
        "https://d2ebkqyfok4hil.cloudfront.net",
        "https://d3a6hmp27efs4i.cloudfront.net",
        "https://d17lgb79cvxh79.cloudfront.net",
    )
    private val json = Json { ignoreUnknownKeys = true }
    private val devId = UUID.randomUUID().toString().replace("-", "").take(16)
    private val ua = "DevID=$devId;DevType=Android mobile;SysType=h5_android;Ver=2.2.266;" +
        "BuildID=Chrome 120;device_brand=Pixel;device_model=Pixel 7;" +
        "system_name=Android;system_version=13;sid=${UUID.randomUUID()}"
    // hmacKey/encryptKey/token/hostIndex 强耦合，全部会话操作串行化（P1-14）
    private val sessionMutex = Mutex()
    private var hmacKey = ""
    private var encryptKey = ""
    @Volatile private var token = ""
    // 账号登录（用户自备账号，凭据由 UI 存本机 SharedPreferences 后注入）
    @Volatile var account: String = ""
    @Volatile var password: String = ""
    val isLoggedIn: Boolean get() = token.isNotBlank()
    @Volatile private var hostIndex = 0

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    private fun decryptPayload(cipherB64: String): String {
        val c = java.util.Base64.getMimeDecoder().decode(cipherB64)
        val nonce = c.copyOfRange(0, 12)
        val body = c.copyOfRange(12, c.size)
        val combined = encryptKey.toByteArray() + nonce
        val half = combined.size / 2
        val keySeed = sha256(combined).copyOfRange(8, 24)
        val left = sha256(keySeed + combined.copyOfRange(0, half))
        val right = sha256(combined.copyOfRange(half, combined.size) + keySeed)
        val key = left.copyOfRange(0, 8) + right.copyOfRange(8, 24) + left.copyOfRange(24, 32)
        val iv = right.copyOfRange(0, 4) + left.copyOfRange(12, 20) + right.copyOfRange(28, 32)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = cipher.doFinal(body)
        val pad = plain.last().toInt() and 0xff
        val end = if (pad in 1..16 && pad <= plain.size) plain.size - pad else plain.size
        return String(plain, 0, end, Charsets.UTF_8)
    }

    private suspend fun post(path: String, body: String, tok: String, signed: Boolean): JsonObject {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString()
        // hmackey 本身未签名，此时 hmacKey 为空，不能拿空 key 建 SecretKeySpec（Empty key）
        val sign = if (signed) {
            if (hmacKey.isBlank())
                throw SourceException(SourceError.PARSE, "hmacKey 为空，未取到密钥")
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(hmacKey.toByteArray(), "HmacSHA1"))
            mac.doFinal("$tok&$path&$ua&$ts&$nonce".toByteArray())
                .joinToString("") { "%02x".format(it) }
        } else ""
        val resp = withContext(Dispatchers.IO) {
            val b = Request.Builder()
                .url(hosts[hostIndex % hosts.size] + path)
                .post(body.toRequestBody("application/json".toMediaType()))
                .header("X-User-Agent", ua)
                .header("X-Hmac-Version", "2")
                .header("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            if (signed) {
                b.header("Authorization", tok)
                    .header("x-api-key", "timestamp=$ts;sign=$sign;nonce=$nonce")
            }
            context.execute(b.build()).body
        }
        val parsed = json.parseToJsonElement(resp).jsonObject.toMutableMap()
        val dataEl = parsed["data"]
        if (dataEl is JsonPrimitive && dataEl.isString && encryptKey.isNotBlank()) {
            runCatching {
                val plain = json.parseToJsonElement(decryptPayload(dataEl.content))
                parsed["data"] = (plain as? JsonObject)?.get("data") ?: plain
            }
        }
        return JsonObject(parsed)
    }

    private suspend fun ensureKeys() {
        if (hmacKey.isNotBlank()) return
        val r = post("/api/app/auth/hmackey", """{"DevID":"$devId"}""", "", false)
        val d = r["data"] as? JsonObject
            ?: throw SourceException(SourceError.PARSE, "hmackey 失败")
        hmacKey = d["hmacKey"]?.jsonPrimitive?.contentOrNull ?: ""
        encryptKey = d["encryptKey"]?.jsonPrimitive?.contentOrNull ?: ""
        if (hmacKey.isBlank() || encryptKey.isBlank()) {
            hmacKey = ""; encryptKey = ""
            throw SourceException(SourceError.PARSE,
                "hmackey 返回空密钥 code=${r["code"]?.jsonPrimitive?.contentOrNull}")
        }
    }

    private fun extractToken(r: JsonObject): String =
        ((r["data"] as? JsonObject)?.get("token")?.jsonPrimitive?.contentOrNull) ?: ""

    /** 账号密码登录：与游客共用签名链路，成功后缓存 token。 */
    suspend fun loginWithAccount(): String = sessionMutex.withLock { loginLocked() }

    private suspend fun loginLocked(): String {
        ensureKeys()
        val u = JsonPrimitive(account).toString(); val pw = JsonPrimitive(password).toString()
        val bodies = listOf(
            "/api/app/login/account" to """{"DevID":"$devId","account":$u,"password":$pw}""",
            "/api/app/login" to """{"DevID":"$devId","username":$u,"password":$pw}""",
        )
        var lastCode: String? = null
        for ((path, body) in bodies) {
            val r = runCatchingCancellable { post(path, body, "", true) }.getOrNull() ?: continue
            token = extractToken(r)
            if (token.isNotBlank()) return "登录成功"
            lastCode = r["code"]?.jsonPrimitive?.contentOrNull
            val msg = r["msg"]?.jsonPrimitive?.contentOrNull ?: r["message"]?.jsonPrimitive?.contentOrNull
            if (msg != null) lastCode = "$lastCode $msg"
        }
        throw SourceException(SourceError.LOGIN_REQUIRED, "账号登录失败 code=$lastCode")
    }

    /** 注册账号（接口形态未实测，失败返回服务端 code/msg）。 */
    suspend fun registerAccount(): String = sessionMutex.withLock { registerLocked() }

    private suspend fun registerLocked(): String {
        ensureKeys()
        val u = JsonPrimitive(account).toString(); val pw = JsonPrimitive(password).toString()
        val r = post("/api/app/register",
            """{"DevID":"$devId","account":$u,"password":$pw}""", "", true)
        token = extractToken(r)
        if (token.isNotBlank()) return "注册并登录成功"
        val code = r["code"]?.jsonPrimitive?.contentOrNull
        val msg = r["msg"]?.jsonPrimitive?.contentOrNull ?: r["message"]?.jsonPrimitive?.contentOrNull
        if (code == "200") return loginLocked()
        throw SourceException(SourceError.LOGIN_REQUIRED, "注册失败 code=$code ${msg ?: ""}")
    }

    fun logout() { token = "" }

    private suspend fun ensureToken() {
        ensureKeys()
        if (token.isNotBlank()) return
        if (account.isNotBlank() && password.isNotBlank()) { loginLocked(); return }
        val r = post("/api/app/login/guest", """{"DevID":"$devId"}""", "", true)
        token = extractToken(r)
        if (token.isBlank()) {
            val code = r["code"]?.jsonPrimitive?.contentOrNull
            throw SourceException(SourceError.LOGIN_REQUIRED,
                if (code == "6004") "游客登录被风控拒绝（6004），可换 IP 或用下方账号登录"
                else "游客登录失败 code=$code")
        }
    }

    private suspend fun apiCall(path: String, body: String): JsonObject =
        sessionMutex.withLock { apiCallLocked(path, body) }

    private suspend fun apiCallLocked(path: String, body: String): JsonObject {
        var last: Exception? = null
        for (attempt in hosts.indices) {
            try {
                ensureToken()
                var result = post(path, body, token, true)
                if (result["code"]?.jsonPrimitive?.contentOrNull == "1000") {
                    token = ""; ensureToken()
                    result = post(path, body, token, true)
                }
                if (result["code"]?.jsonPrimitive?.contentOrNull == "200") return result
                last = SourceException(SourceError.PARSE,
                    "bilio 接口失败 code=${result["code"]?.jsonPrimitive?.contentOrNull}")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                if (e is SourceException && !e.mirrorRetryable) throw e
                last = e
            }
            hostIndex++; hmacKey = ""; encryptKey = ""; token = ""
        }
        throw last ?: SourceException(SourceError.NETWORK, "bilio 全部线路不可用")
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    private fun pickList(payload: JsonObject): JsonArray? {
        val d = payload.obj("data") ?: return null
        return d.arr("list") ?: d.arr("playletList")
            ?: d.obj("tagPlayletInfo")?.arr("playletList")
    }

    private fun toItem(o: JsonObject): Item? {
        val id = o.str("id")?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Item(ItemRef(manifest.id, id.toString()),
            o.str("title") ?: "bilio $id",
            o.str("cover")?.takeIf { it.startsWith("http") })
    }

    // 与黄瓜同家族 feed 协议：分类取 feed 响应 themes[]、themeId 过滤（黄瓜 2026-12-27
    // 实测成立）。bilio 游客登录在本机 IP 恒 6004、未能实测，故防御式：无 themes 时
    // 只给「全部」（不带 themeId，与原行为一致），有则逐主题列表。
    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val payload = runCatchingCancellable {
            apiCall("/api/app/playlet/feed", """{"pageNum":1,"pageSize":1}""")
        }.getOrNull()
        val themes = payload?.obj("data")?.arr("themes")?.mapNotNull { el ->
            val o = el.jsonObject
            val id = o.str("id")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val name = o.str("name")?.replace("🔥", "")?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Category(id.toString(), name)
        }?.distinctBy { it.id }.orEmpty()
        return themes.ifEmpty { listOf(Category("all", "全部")) }
            .also { categoryCache.put(it, complete = themes.isNotEmpty()) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val themeId = query.categoryId?.toIntOrNull()?.takeIf { it > 0 }
        val payload = apiCall("/api/app/playlet/feed",
            if (themeId != null)
                """{"pageNum":${query.page},"pageSize":20,"themeId":$themeId}"""
            else """{"pageNum":${query.page},"pageSize":20}""")
        val items = pickList(payload)?.mapNotNull { toItem(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = items.size >= 20)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = JsonPrimitive(query.keyword).toString()
        val payload = apiCall("/api/app/playlet/search",
            """{"keyword":$kw,"pageNum":${query.page},"pageSize":20}""")
        val items = pickList(payload)?.mapNotNull { toItem(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = items.size >= 20)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val payload = apiCall("/api/app/playlet/detail",
            """{"playletId":${ref.rawId.toIntOrNull() ?: 0}}""")
        val data = payload.obj("data") ?: throw SourceException(SourceError.PARSE, "详情失败")
        val pl = data.obj("playlet") ?: JsonObject(emptyMap())
        val chapters = (data.arr("chapters")?.mapNotNull { el ->
            val ch = el.jsonObject
            val cid = ch.str("id")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            Triple(cid, ch.str("currentEpisode")?.toIntOrNull() ?: 0, ch.str("title"))
        } ?: emptyList()).sortedBy { it.second }
        val episodes = chapters.mapIndexed { i, (cid, seq, title) ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", cid.toString()),
                title?.takeIf { it.isNotBlank() } ?: "第${if (seq > 0) seq else i + 1}集", i)
        }
        return Detail(
            Item(ref, pl.str("title") ?: "bilio ${ref.rawId}",
                pl.str("cover")?.takeIf { it.startsWith("http") }),
            pl.str("desc"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val payload = apiCall("/api/app/playlet/play",
            """{"playletId":${episode.itemId.toIntOrNull() ?: 0},""" +
                """"chapterId":${episode.episodeId.toIntOrNull() ?: 0}}""")
        val cc = payload.obj("data")?.obj("currentChapter")
        val videoUrl = cc?.str("videoUrl")?.takeIf { it.isNotBlank() }
            ?: throw SourceException(
                if (cc?.str("needUnlock") == "true" || cc?.str("needVip") == "true")
                    SourceError.LOGIN_REQUIRED else SourceError.PARSE,
                "未下发播放地址")
        val url = if (videoUrl.startsWith("http")) videoUrl
        else hosts[hostIndex % hosts.size] + "/api/app/media/m3u8/" + videoUrl.trimStart('/')
        return listOf(Stream(url))
    }
}
