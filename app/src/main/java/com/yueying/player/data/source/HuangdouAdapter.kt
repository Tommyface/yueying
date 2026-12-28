package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 黄豆短剧：AES-256-CBC+gzip 加密 API，镜像域名轮换。
 *
 * 2026-12-27 实测（对照用户 m3u 导入文件 xqjzvcvt.top 同库）：
 *  - 播放地址为签名 HLS：/api/drama/hls/<id>/<seq>/play.m3u8?line=free|line2..6
 *    &exp=<约6h>&sig=<64hex>，/drama/play 一次下发 6 条线路（不同 CDN 域名，
 *    含 CloudFront 与 hzlld56 系），完整列表均为全长 + ENDLIST。
 *  - 分片为标准 HLS AES-128：#EXT-X-KEY METHOD=AES-128,URI=".../dedup/<hash>/
 *    enc.key?auth_key=...",IV=0x...，KEY 与分片均带 auth_key 且不校验
 *    Referer/Origin，ExoPlayer 原生解密即可，无需自研解密/额外 headers。
 *  - 服务端连接抖动明显：RemoteDisconnected / 响应中途截断（IncompleteRead）
 *    频繁出现，同一镜像重试多可成功，故 call() 做两轮镜像轮换。
 *  - 锁定集（detail episodes type=vip，常见仅第1集 free）/drama/play 仍回
 *    status=y 但带 is_preview=true + preview_m3u8，只下发预览：必须抛
 *    LOGIN_REQUIRED，不能把预览当正片播。m3u 文件里的无签名 line=free
 *    直链包含 vip 集，属绕过锁定判定，不接入；只走签名下发。
 */
class HuangdouAdapter(override val manifest: SourceManifest) : SourceAdapter {
    // 两轮镜像轮换 + 单请求 12s 封顶，总预算放宽（P2-31）
    override val callBudgetMs = 30_000L
    private val json = Json { ignoreUnknownKeys = true }
    private val rnd = SecureRandom()
    private val sessionId = randHex(16)
    @Volatile private var activeBase = manifest.baseUrls.firstOrNull() ?: ""

    // 详情下发的免费集序号（episodes[].type != vip）：合并源直链兜底的
    // 前置条件——只有确认免费的集才允许走导入直链，锁定/未知一律不兜底。
    private val freeSeqs = java.util.concurrent.ConcurrentHashMap<String, Set<Int>>()

    /** true=详情确认免费，false=确认锁定，null=未知（未拉过详情/无 type 字段）。 */
    fun isFreeEpisode(itemId: String, seq: Int): Boolean? =
        freeSeqs[itemId]?.let { seq in it }

    private fun randHex(n: Int): String {
        val b = ByteArray(n); rnd.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
    /** gzip 解压上限（P2-41）：解压炸弹不全量入内存。 */
    private fun readCapped(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        input.use {
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                if (out.size() + n > 8 * 1024 * 1024) {
                    throw SourceException(SourceError.PARSE, "黄豆响应解压过大")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    private suspend fun call(path: String, data: JsonObject): JsonObject {
        val order = (listOf(activeBase) + manifest.baseUrls).distinct().filter { it.isNotBlank() }
        var last: Exception? = null
        // 两轮轮换：实测连接断开/响应截断多为瞬时抖动，同镜像第二轮常可成功；
        // 仅网络类/可重试错误进第二轮，接口拒绝（PARSE）一轮即止不空转。
        for (round in 0..1) {
            var retryable = false
            for (base in order) {
                try {
                    val r = post(base, path, data)
                    activeBase = base
                    return r
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) {
                    if (e is SourceException && !e.mirrorRetryable) throw e
                    if (e is IOException || (e is SourceException && e.isRetryable)) retryable = true
                    last = e
                }
            }
            if (!retryable) break
            if (round == 0) delay(600L)
        }
        throw SourceException(SourceError.NETWORK, "黄豆全部镜像不可用：${last?.message}")
    }

    private suspend fun post(base: String, path: String, data: JsonObject): JsonObject =
        withContext(Dispatchers.IO) {
            val ridRaw = randHex(16)
            val rid = "${ridRaw.substring(0,8)}-${ridRaw.substring(8,12)}-${ridRaw.substring(12,16)}" +
                "-${ridRaw.substring(16,20)}-${ridRaw.substring(20,32)}"
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(PLATFORM_KEY.toByteArray(), "HmacSHA256"))
            val key = mac.doFinal(rid.replace("-", "").chunked(2)
                .map { it.toInt(16).toByte() }.toByteArray())
            val payload = buildJsonObject {
                put("token", ""); put("deviceId", sessionId); put("data", data)
            }.toString()
            val gz = ByteArrayOutputStream().also { out ->
                GZIPOutputStream(out).use { it.write(payload.toByteArray()) }
            }.toByteArray()
            val iv = ByteArray(16).also { rnd.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val body = iv + cipher.doFinal(gz)
            val time = (System.currentTimeMillis() / 1000).toString()
            val sign = MessageDigest.getInstance("SHA-256")
                .digest("Dart|$sessionId|$rid|$time|$path".toByteArray())
                .joinToString("") { "%02x".format(it) } + "-" + time
            val req = Request.Builder().url(base.trimEnd('/') + "/api" + path)
                .post(body.toRequestBody("application/octet-stream".toMediaType()))
                .header("Origin", base).header("Referer", "$base/home")
                .header("version", "2.0.0").header("deviceType", "web")
                .header("requestId", rid).header("sessionId", sessionId)
                .header("time", time).header("sign", sign).build()
            val resp = context.execute(req)
            if (!resp.isSuccessful) throw SourceException(httpStatusError(resp.status), "黄豆 HTTP ${resp.status}", httpStatus = resp.status)
            val raw = resp.bodyBytes
            var plain = raw
            if (raw.isEmpty() || (raw[0] != '{'.code.toByte() && raw[0] != '['.code.toByte())) {
                val dc = Cipher.getInstance("AES/CBC/PKCS5Padding")
                dc.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
                    IvParameterSpec(raw.copyOfRange(0, 16)))
                plain = dc.doFinal(raw, 16, raw.size - 16)
                if (plain.size >= 2 && plain[0] == 0x1f.toByte() && plain[1] == 0x8b.toByte()) {
                    plain = readCapped(GZIPInputStream(ByteArrayInputStream(plain)))
                }
            }
            val obj = json.parseToJsonElement(String(plain)).jsonObject
            if (obj.str("status") != "y") {
                throw SourceException(SourceError.PARSE,
                    "黄豆接口拒绝：${obj.str("error") ?: obj.str("msg") ?: obj.str("status")}")
            }
            obj
        }

    private fun parseItem(o: JsonObject): Item? {
        val id = (o.str("id") ?: o.str("drama_id"))?.removePrefix("rp_") ?: return null
        val cover = listOf("img_x", "img", "cover", "pic").firstNotNullOfOrNull { o.str(it) }
        return Item(ItemRef(manifest.id, id), o.str("name") ?: o.str("title") ?: id, cover)
    }

    // 2026-12-27 实测：无分类接口（/drama/category 等 404，category 参数被忽略）；
    // 可用多列表：order=hot 热门序、/drama/rank 排行榜、canvas=short/long 短/长剧。
    override suspend fun categories(): List<Category> = listOf(
        Category("all", "最新"), Category("hot", "热门"), Category("rank", "排行榜"),
        Category("short", "短剧"), Category("long", "长剧"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it in setOf("hot", "rank", "short", "long") }
        val r = call(if (cat == "rank") "/drama/rank" else "/drama/list", buildJsonObject {
            put("page", query.page.toString()); put("page_size", "30")
            if (cat == "hot") put("order", "hot")
            if (cat == "short" || cat == "long") put("canvas", cat)
        })
        val items = r.obj("data")?.arr("list")?.mapNotNull { parseItem(it.jsonObject) }
            ?: emptyList()
        return Page(items, hasMore = items.size >= if (cat == "rank") 20 else 30)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val r = call("/drama/list", buildJsonObject {
            put("keywords", query.keyword); put("page", query.page.toString())
            put("page_size", "30")
        })
        val items = r.obj("data")?.arr("list")?.mapNotNull { parseItem(it.jsonObject) }
            ?: emptyList()
        return Page(items, hasMore = items.size >= 30)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val data = call("/drama/detail", buildJsonObject { put("id", ref.rawId) }).obj("data")
            ?: throw SourceException(SourceError.PARSE, "黄豆详情为空")
        val cover = listOf("img_x", "img", "cover", "pic").firstNotNullOfOrNull { data.str(it) }
        // 记录免费集（type 字段：vip=锁定，其余视为免费；字段缺失则不记录=未知）
        data.arr("episodes")?.let { arr ->
            val typed = arr.mapIndexedNotNull { i, el ->
                val e = el.jsonObject
                val type = e.str("type") ?: return@mapIndexedNotNull null
                val seq = e.str("seq")?.toIntOrNull() ?: (i + 1)
                seq to (type != "vip")
            }
            if (typed.isNotEmpty()) {
                freeSeqs[ref.rawId] = typed.filter { it.second }.map { it.first }.toSet()
            }
        }
        var episodes = data.arr("episodes")?.mapIndexedNotNull { i, el ->
            val e = el.jsonObject
            val seq = e.str("seq")?.toIntOrNull() ?: (i + 1)
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", seq.toString()),
                e.str("name")?.takeIf { it.isNotBlank() } ?: "第${seq}集", seq - 1)
        }?.sortedBy { it.index } ?: emptyList()
        if (episodes.isEmpty()) {
            val count = data.str("episode_count")?.toIntOrNull() ?: 0
            episodes = (1..count).map { seq ->
                Episode(EpisodeRef(manifest.id, ref.rawId, "1", seq.toString()), "第${seq}集", seq - 1)
            }
        }
        return Detail(
            Item(ref, data.str("name") ?: data.str("title") ?: ref.rawId, cover),
            data.str("description"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val data = call("/drama/play", buildJsonObject {
            put("id", episode.itemId); put("seq", episode.episodeId)
        }).obj("data") ?: throw SourceException(SourceError.EMPTY, "黄豆未下发播放地址")
        // 锁定集只下发预览（is_preview=true），明确报锁定，不把预览当正片、
        // 也不走 m3u 无签名直链绕过（见类注释）。
        val isPreview = (data["is_preview"] as? JsonPrimitive)?.booleanOrNull == true
        if (isPreview) throw SourceException(SourceError.LOGIN_REQUIRED, "该集需会员/付费解锁")
        val headers = mapOf("Referer" to "$activeBase/")
        fun streamOf(url: String, name: String?): Stream {
            // exp 为秒级过期（实测约 6h），供 AppCache 提前失效判定
            val expSec = Regex("[?&]exp=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
            val label = when {
                name.isNullOrBlank() || name == "free" -> "默认线"
                name.startsWith("line") -> "线路${name.removePrefix("line")}"
                else -> name
            }
            return Stream(url, headers, quality = label,
                expiresAt = expSec?.times(1000))
        }
        // 6 条线路全保留：播放器出错恢复会逐条切备用流（不同 CDN），
        // 任一线路列表截断/KEY 拉取失败时自动换线。
        var streams = data.arr("lines")?.mapNotNull { el ->
            val o = el.jsonObject
            o.str("url")?.takeIf { it.isNotBlank() }?.let { streamOf(it, o.str("name")) }
        }?.distinctBy { it.url } ?: emptyList()
        if (streams.isEmpty()) {
            // lines 缺失时兜底顶层 m3u8（实测与 lines[0] 相同）
            data.str("m3u8")?.takeIf { it.isNotBlank() }
                ?.let { streams = listOf(streamOf(it, null)) }
        }
        if (streams.isEmpty()) throw SourceException(SourceError.EMPTY, "黄豆未下发播放地址")
        return streams
    }

    companion object {
        private const val PLATFORM_KEY = "7961beb44246e3012ce228d6b5ced05a"
    }
}
