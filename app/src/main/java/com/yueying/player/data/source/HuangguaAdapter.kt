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
 * 黄瓜短剧：全 POST，guest 登录，HMAC-SHA1 签名，
 * data 为 base64 密文（前 12 字节 nonce + AES-256-CBC，密钥由响应密钥派生）。
 */
class HuangguaAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val hosts = listOf(
        "https://d3j082m2h0phd0.cloudfront.net",
        "https://d15qxccul0lr6c.cloudfront.net",
        "https://d1f90nnr9zqixt.cloudfront.net",
        "https://dno6fdt5936wp.cloudfront.net",
    )
    private val requestKey = "w15z4VAD3kAY"
    private val responseKey = "vEukA&" + requestKey + "#fkL#rBnU!WDhN"
    private val json = Json { ignoreUnknownKeys = true }
    // 并发纪律（P1-14）：token 登录单飞、hostIndex 原子、请求用快照线路
    @Volatile private var token = ""
    private val tokenMutex = Mutex()
    private val hostIndex = java.util.concurrent.atomic.AtomicInteger(0)
    private val devId = "582e0b6dbc21a1d6"

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    private fun decryptPayload(cipherB64: String): String {
        val c = java.util.Base64.getMimeDecoder().decode(cipherB64)
        val nonce = c.copyOfRange(0, 12)
        val body = c.copyOfRange(12, c.size)
        val combined = responseKey.toByteArray() + nonce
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

    private suspend fun apiOnce(path: String, body: String, tok: String,
        hostIdx: Int = hostIndex.get()): JsonObject {
        val ua = "DevType=Android mobile;SysType=h5_android;Ver=2.1.2;" +
            "BuildID=Chrome 120;device_brand=;device_model=;" +
            "system_name=Android;system_version=13;sid=${UUID.randomUUID()}"
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString()
        val msg = "$tok&$path&$ua&$ts&$nonce"
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(requestKey.toByteArray(), "HmacSHA1"))
        val sign = mac.doFinal(msg.toByteArray()).joinToString("") { "%02x".format(it) }
        val resp = withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(hosts[Math.floorMod(hostIdx, hosts.size)] + path)
                .post(body.toRequestBody("application/json".toMediaType()))
                .header("X-User-Agent", ua)
                .header("Authorization", tok)
                .header("x-api-key", "timestamp=$ts;sign=$sign;nonce=$nonce")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .header("Referer", "https://hddj.fm/")
                .header("Origin", "https://hddj.fm")
                .build()
            context.execute(request).body
        }
        val parsed = json.parseToJsonElement(resp).jsonObject.toMutableMap()
        val dataEl = parsed["data"]
        if (dataEl is JsonPrimitive && dataEl.isString) {
            runCatching {
                val plain = json.parseToJsonElement(decryptPayload(dataEl.content)).jsonObject
                parsed["data"] = plain["data"] ?: plain
            }
        }
        return JsonObject(parsed)
    }

    private suspend fun ensureToken(hostIdx: Int): String {
        token.takeIf { it.isNotBlank() }?.let { return it }
        return tokenMutex.withLock {
            token.takeIf { it.isNotBlank() } ?: run {
                val login = apiOnce("/api/app/login/guest",
                    """{\"DevID\":\"$devId\"}""", "", hostIdx)
                ((login["data"] as? JsonObject)?.get("token")
                    ?.jsonPrimitive?.contentOrNull ?: "").also { token = it }
            }
        }
    }

    /** 只清自己用过的旧 token，不误清并发刚刷新的。 */
    private fun clearTokenIf(old: String) {
        if (old.isNotBlank() && token == old) token = ""
    }

    private suspend fun apiCall(path: String, body: String): JsonObject {
        var last: Exception? = null
        for (attempt in hosts.indices) {
            val hostIdx = hostIndex.get() // 本轮线路快照，token 与线路一致
            var tok = ""
            try {
                tok = ensureToken(hostIdx)
                var result = apiOnce(path, body, tok, hostIdx)
                if (result["code"]?.jsonPrimitive?.contentOrNull == "1000") {
                    clearTokenIf(tok)
                    tok = ensureToken(hostIdx)
                    result = apiOnce(path, body, tok, hostIdx)
                }
                if (result["code"]?.jsonPrimitive?.contentOrNull == "200") return result
                last = SourceException(SourceError.PARSE,
                    "黄瓜接口失败 code=${result["code"]?.jsonPrimitive?.contentOrNull}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is SourceException && !e.mirrorRetryable) throw e
                last = e
            }
            // 换官网域名池下一线路重试（CAS：并发失败只推进一次）
            hostIndex.compareAndSet(hostIdx, hostIdx + 1)
            clearTokenIf(tok)
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄瓜全部线路不可用")
    }


    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    private fun pickList(payload: JsonObject): JsonArray? {
        val d = payload.obj("data") ?: return null
        return d.arr("list") ?: d.arr("playletList")
            ?: d.obj("tagPlayletInfo")?.arr("playletList")
    }

    private fun toDrama(o: JsonObject): Item? {
        val id = o.str("id")?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Item(ItemRef(manifest.id, id.toString()),
            o.str("title") ?: "黄瓜短剧 $id",
            o.str("cover")?.takeIf { it.startsWith("http") })
    }

    // 分类即 feed 响应自带的 themes[]（2026-12-27 实测：热门短剧/精选/古装/都市/色漫），
    // 独立 theme/tag 接口均为 1002 不存在。拉 1 条 feed 取 themes，失败回退默认主题。
    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val payload = runCatchingCancellable {
            apiCall("/api/app/playlet/feed", """{"pageNum":1,"pageSize":1,"themeId":13341}""")
        }.getOrNull()
        val themes = payload?.obj("data")?.arr("themes")?.mapNotNull { el ->
            val o = el.jsonObject
            val id = o.str("id")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val name = o.str("name")?.replace("🔥", "")?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Category(id.toString(), name)
        }?.distinctBy { it.id }.orEmpty()
        return themes.ifEmpty { listOf(Category("13341", "热门短剧")) }
            .also { categoryCache.put(it, complete = themes.isNotEmpty()) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val themeId = query.categoryId?.toIntOrNull()?.takeIf { it > 0 } ?: 13341
        val payload = apiCall("/api/app/playlet/feed",
            """{"pageNum":${query.page},"pageSize":20,"themeId":$themeId}""")
        val items = pickList(payload)?.mapNotNull { toDrama(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = items.size >= 20)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = JsonPrimitive(query.keyword).toString()
        val payload = apiCall("/api/app/playlet/search",
            """{"keyword":$kw,"pageNum":${query.page},"pageSize":20}""")
        val items = pickList(payload)?.mapNotNull { toDrama(it.jsonObject) } ?: emptyList()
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
            val seq = ch.str("currentEpisode")?.toIntOrNull() ?: 0
            Triple(cid, seq, ch.str("title"))
        } ?: emptyList()).sortedBy { it.second }
        val episodes = chapters.mapIndexed { i, (cid, seq, title) ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", cid.toString()),
                title?.takeIf { it.isNotBlank() } ?: "第${if (seq > 0) seq else i + 1}集", i)
        }
        return Detail(
            Item(ref, pl.str("title") ?: "黄瓜短剧 ${ref.rawId}",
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
        else hosts[Math.floorMod(hostIndex.get(), hosts.size)] +
            "/api/app/media/m3u8/" + videoUrl.trimStart('/')
        return listOf(Stream(url, mapOf("Referer" to "https://hddj.fm/", "Origin" to "https://hddj.fm")))
    }
}
