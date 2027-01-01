package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 黄果短剧 EdgeCrypto dx150-edge-v1：
 * P-256 ECDH → HKDF-SHA256 → AES-256-GCM，TLS SNI 用线路域名、Host 头写 huangguoai.com。
 */
class HuangguoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var activeBase = manifest.baseUrls.firstOrNull() ?: ""
    // 并发纪律（P1-14）：sessions 并发结构、建会话单飞、seq 原子递增
    // （seq 复用 = AES-GCM 同 key 同 nonce 重用 + 服务端重放拒绝）。
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()
    private val sessionMutex = Mutex()

    private class Session(
        val kid: String, val sid: String, val info: String,
        val reqKey: ByteArray, val resKey: ByteArray,
        val clockOffset: Long, val expiresAt: Long,
        val base: String, // 会话绑定建会话线路，call 不再读共享 activeBase
    ) {
        val seq = java.util.concurrent.atomic.AtomicInteger(0)
        fun usable() = expiresAt > System.currentTimeMillis() / 1000 + 5 && seq.get() < 16384
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray
    private fun dataOf(o: JsonObject) = o.obj("data") ?: o

    private fun coverUrl(s: String?): String? {
        if (s.isNullOrBlank()) return null
        if (s.startsWith("http")) return s
        // 相对路径的兜底图床（批次J）：原写死的 pic.elcvgx.com 已彻底失效
        // （真机 TLS 握手超时，经反代也是 530）——继续拼它只会让封面永远空白。
        // 改为当前 API 实际返回的封面域（实测直连 200 / 250KB），
        // 并允许规则包 profiles.img_base 覆盖。
        val base = manifest.options["img_base"]
            ?.takeIf { it.startsWith("https://") }?.trimEnd('/')
            ?: "https://mvimg.dntjno.com"
        return base + if (s.startsWith("/")) s else "/$s"
    }

    private fun parseVideo(o: JsonObject): Item? {
        val id = o.str("id") ?: return null
        val title = o.str("title")?.takeIf { it.isNotBlank() } ?: return null
        return Item(ItemRef(manifest.id, id), title, coverUrl(o.str("cover")))
    }

    private fun parsePage(obj: JsonObject, page: Int): Page<Item> {
        val data = dataOf(obj)
        val arr = data.arr("items") ?: data.arr("list")
        val items = arr?.mapNotNull { parseVideo(it.jsonObject) } ?: emptyList()
        val pg = data.obj("pagination")
        val pages = pg?.str("pages")?.toIntOrNull() ?: 1
        return Page(items, hasMore = page < pages)
    }

    // 2026-12-27 实测：/api/videos 支持 cate_id 过滤（仅 24=AI短剧 2367 部、
    // 25=AI漫剧 141 部，与官网 /ai-duanju/、/ai-manju/ 页剧 id 对照确认）、
    // is_original=1 黄果原创、sort=new 最新序（默认热门序）；/api/tags 只是标签分组，
    // 标签 id 不能过滤列表（tag/tag_id 参数均被忽略）。
    override suspend fun categories(): List<Category> = listOf(
        Category("all", "全部"), Category("new", "最新上架"),
        Category("cate:24", "AI短剧"), Category("cate:25", "AI漫剧"),
        Category("original", "黄果原创"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "all"
        if (cat == "all" && query.page <= 1) {
            return parsePage(encGet("public", "/api/home/latest"), 1)
        }
        val extra = when (cat) {
            "new" -> "&sort=new"
            "cate:24" -> "&cate_id=24"
            "cate:25" -> "&cate_id=25"
            "original" -> "&is_original=1"
            else -> ""
        }
        return parsePage(encGet("public", "/api/videos?page=${query.page}$extra"), query.page)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val q = URLEncoder.encode(query.keyword, "UTF-8").replace("+", "%20")
        var last: Exception? = null
        for (b in orderedBases()) {
            try {
                val text = httpRaw(b, "GET", "/api/search?q=$q&type=video&page=${query.page}", null)
                activeBase = b
                return parsePage(json.parseToJsonElement(text).jsonObject, query.page)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { last = e }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果搜索失败")
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val j = dataOf(encGet("dynamic", "/api/videos/${ref.rawId}"))
        var total = maxOf(j.str("total_episodes")?.toIntOrNull() ?: 0,
            j.str("episode_count")?.toIntOrNull() ?: 0)
        val arr = j.arr("episodes")
        if (arr != null && arr.size > total) total = arr.size
        val episodes = (1..total).map { i ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", i.toString()), "第${i}集", i - 1)
        }
        return Detail(
            Item(ref, j.str("title")?.takeIf { it.isNotBlank() } ?: ref.rawId,
                coverUrl(j.str("cover"))),
            j.str("desc") ?: j.str("description"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val data = dataOf(encPost("playback",
            "/api/videos/${episode.itemId}/episodes/${episode.episodeId}/playback"))
        val url = data.obj("streams")?.str("main")?.takeIf { it.isNotBlank() }
            ?: data.str("url")?.takeIf { it.isNotBlank() }
            ?: throw SourceException(SourceError.EMPTY, "黄果未取到播放地址")
        return listOf(Stream(url, mapOf("Referer" to "$activeBase/")))
    }

    // ---- EdgeCrypto ----

    private suspend fun encGet(scope: String, path: String) =
        unwrap(call(scope, "GET", path))

    private suspend fun encPost(scope: String, path: String) =
        unwrap(call(scope, "POST", path))

    private fun unwrap(res: JsonObject): JsonObject {
        val status = res.str("status")?.toIntOrNull() ?: 0
        val body = res.str("body") ?: ""
        val text = if (body.isEmpty()) "" else
            String(Base64.getDecoder().decode(body), Charsets.UTF_8)
        if (status !in 200..299) {
            throw SourceException(httpStatusError(status), "HTTP $status ${text.take(120)}", httpStatus = status)
        }
        return if (text.isEmpty()) JsonObject(emptyMap())
        else json.parseToJsonElement(text).jsonObject
    }

    /**
     * 线路优先级（批次H，真机取证 2027-01-01）：
     *
     * EdgeCrypto 端点只在 huangguoai.io / huangguodrama.io 上活着：
     *   POST /api/public/request  -> 200，kid=v20261109，握手后解出 26KB 真实列表。
     * 其余域名全是对象存储（只放 ts 分片），POST 一律 405 MethodNotAllowed：
     *   m6.sdsh818.com / v5.xjqhgt.com -> 405（S3 AccessDenied）
     *   v6.xjqhgt.com                  -> 307（CloudFront，跳过去还是对象存储）
     *   huangguoai.com                 -> TIMEOUT（已不可达）
     * 所以这里不能再用「名字里带 huangguoai.com 就排前面」的旧规则，
     * 必须把 .io 域排最前；cloudfront 仍作为媒体/备用放在其后。
     */
    private fun orderedBases(): List<String> = manifest.baseUrls.sortedByDescending {
        when {
            // EdgeCrypto API 实际存活：排最前
            it.contains("huangguoai.io") || it.contains("huangguodrama.io") -> 100
            // 已知彻底不可达，排最后（仍保留，站点可能回迁）
            it.contains("huangguoai.com") -> 0
            // 媒体/CDN 线路，握手实测可用
            it.contains("cloudfront.net") -> 50
            else -> 10
        }
    }

    /**
     * 协议标识：允许规则包 profiles.protocol 覆盖（批次I）。
     * 该串参与 HKDF 的 info 推导，站点改协议名时换它即可免发版。
     */
    private val edgeProtocol: String
        get() = manifest.options["protocol"]?.takeIf { it.isNotBlank() } ?: PROTOCOL

    private fun endpoint(scope: String) = "/api/$scope/request"

    private suspend fun session(scope: String): Session {
        sessions[scope]?.takeIf { it.usable() }?.let { return it }
        // 单飞：并发首呼只建一个会话，其余等锁后复用
        return sessionMutex.withLock {
            sessions[scope]?.takeIf { it.usable() } ?: open(scope).also {
                sessions[scope] = it
            }
        }
    }

    private suspend fun open(scope: String): Session = withContext(Dispatchers.IO) {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val enc = kp.public.encoded
        var point: ByteArray? = null
        for (i in enc.size - 65 downTo 0) {
            if (enc[i].toInt() == 4) { point = enc.copyOfRange(i, i + 65); break }
        }
        val hello = buildJsonObject {
            put("v", 1); put("type", "hello")
            put("client_pub", b64u(point ?: throw SourceException(
                SourceError.PARSE, "无法提取公钥点")))
        }.toString()
        var last: Exception? = null
        for (base in orderedBases()) {
            try {
                val j = json.parseToJsonElement(
                    httpRaw(base, "POST", endpoint(scope), hello)).jsonObject
                val kid = j.str("kid")!!; val sid = j.str("sid")!!
                val site = j.str("site")!!
                val serverTime = j.str("server_time")!!.toLong()
                val expiresAt = j.str("expires_at")!!.toLong()
                val serverPub = unb64u(j.str("server_pub")!!)
                val salt = unb64u(j.str("salt")!!)
                val pk = KeyFactory.getInstance("EC")
                    .generatePublic(X509EncodedKeySpec(rawToX509(serverPub)))
                val ka = KeyAgreement.getInstance("ECDH")
                ka.init(kp.private); ka.doPhase(pk, true)
                val secret = ka.generateSecret()
                val info = "$edgeProtocol\n$scope\n$site\n$kid\n$sid"
                val now = System.currentTimeMillis() / 1000
                activeBase = base
                return@withContext Session(kid, sid, info,
                    hkdf(secret, salt, "$info\nreq".toByteArray()),
                    hkdf(secret, salt, "$info\nres".toByteArray()),
                    serverTime - now, now + (expiresAt - serverTime), base)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { last = e }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果 API 无可用线路")
    }

    private suspend fun call(scope: String, method: String, path: String): JsonObject {
        return try {
            callOnce(scope, method, path)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // session 失效自愈（P2-38）：不等 expiresAt，清会话重建重试一次
            sessions.remove(scope)
            callOnce(scope, method, path)
        }
    }

    private suspend fun callOnce(scope: String, method: String, path: String): JsonObject {
        val s = session(scope)
        val seq = s.seq.incrementAndGet() // 原子递增，nonce 永不复用
        val ts = System.currentTimeMillis() / 1000 + s.clockOffset
        val nonce = ByteArray(12)
        nonce[8] = (seq ushr 24).toByte(); nonce[9] = (seq ushr 16).toByte()
        nonce[10] = (seq ushr 8).toByte(); nonce[11] = seq.toByte()
        val payload = buildJsonObject {
            putJsonObject("request") { put("method", method); put("path", path) }
        }.toString()
        val ct = gcm(true, s.reqKey, nonce,
            "${s.info}\nreq\n$seq\n$ts".toByteArray(), payload.toByteArray())
        val body = buildJsonObject {
            put("v", 1); put("type", "call"); put("kid", s.kid); put("sid", s.sid)
            put("seq", seq); put("ts", ts); put("ciphertext", b64u(ct))
        }.toString()
        val r = json.parseToJsonElement(
            httpRaw(s.base, "POST", endpoint(scope), body)).jsonObject
        if (r.str("type") != "result") {
            throw SourceException(SourceError.PARSE, "黄果响应类型异常")
        }
        val plain = gcm(false, s.resKey, nonce,
            "${s.info}\nres\n$seq\n$ts".toByteArray(), unb64u(r.str("ciphertext")!!))
        return json.parseToJsonElement(String(plain, Charsets.UTF_8)).jsonObject
    }

    private fun b64u(b: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    private fun unb64u(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info); mac.update(1.toByte())
        return mac.doFinal()
    }

    private fun rawToX509(point: ByteArray): ByteArray {
        val prefix = byteArrayOf(48, 19, 6, 7, 42, -122, 72, -50, 61, 2, 1,
            6, 8, 42, -122, 72, -50, 61, 3, 1, 7)
        val out = ByteArrayOutputStream()
        val total = point.size + 24
        out.write(48)
        if (total < 128) out.write(total) else { out.write(0x81); out.write(total) }
        out.write(prefix)
        out.write(3); out.write(point.size + 1); out.write(0)
        out.write(point)
        return out.toByteArray()
    }

    private fun gcm(encrypt: Boolean, key: ByteArray, nonce: ByteArray,
                    aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(data)
    }

    /** 普通 HTTPS 请求（cloudfront / huangguoai.com 线路实测可握手）。 */
    private suspend fun httpRaw(
        base: String, method: String, path: String, body: String?,
    ): String = withContext(Dispatchers.IO) {
        val builder = okhttp3.Request.Builder()
            .url(base.trimEnd('/') + path)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
        if (method == "POST") {
            builder.post((body ?: "{}").toRequestBody(
                "application/json; charset=utf-8".toMediaType()))
        }
        val resp = context.execute(builder.build())
        if (!resp.isSuccessful) {
            throw SourceException(httpStatusError(resp.status),
                "HTTP ${resp.status} ${resp.body.take(160)}", httpStatus = resp.status)
        }
        resp.body
    }

    private companion object {
        const val PROTOCOL = "dx150-edge-v1"
        const val CANON = "huangguoai.com"
        const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    }
}
