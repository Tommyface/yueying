package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.Request
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 野果短剧：线路池 + form POST，响应 AES-128-CBC 解密。 */
class YeguoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var origin = ""
    @Volatile private var moduleCode = ""
    @Volatile private var moduleTotal = 0
    private val originMutex = Mutex() // 选线单飞（P1-14）
    // homePage 的 modules 即分类（2026-12-27 实测 8 个模块，7 个有内容），
    // ensureOrigin 时顺手缓存；list 按 module_code 拉 recommendDetail。
    @Volatile private var modules: List<Category> = emptyList()

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    private suspend fun ensureOrigin(): String {
        origin.takeIf { it.isNotBlank() }?.let { return it }
        return originMutex.withLock {
            origin.takeIf { it.isNotBlank() } ?: probeOrigin()
        }
    }

    private suspend fun probeOrigin(): String {
        val cands = (manifest.baseUrls + FALLBACK).distinct()
        for (c in cands) {
            try {
                val home = apiOn(c, "/api/home/homePage", emptyMap())
                val mods = home.obj("modules")?.arr("list")
                val first = mods?.firstOrNull()?.jsonObject
                if (first?.str("code") != null) {
                    modules = mods?.mapNotNull { el ->
                        val m = el.jsonObject
                        val code = m.str("code")
                            ?.takeIf { it.matches(Regex("[a-z0-9-]{1,48}")) }
                            ?: return@mapNotNull null
                        val title = m.str("title")?.trim()?.takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        if ((m.str("item_total")?.toIntOrNull() ?: 0) <= 0) {
                            return@mapNotNull null
                        }
                        Category(code, title)
                    }?.distinctBy { it.id } ?: emptyList()
                    origin = c
                    moduleCode = first.str("code")!!
                    moduleTotal = first.str("item_total")?.toIntOrNull() ?: 0
                    return c
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        throw SourceException(SourceError.NETWORK, "野果短剧线路暂不可用")
    }

    private suspend fun api(path: String, params: Map<String, String>): JsonObject {
        val used = ensureOrigin()
        return try {
            apiOn(used, path, params)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SourceException) {
            // 线路失效自愈（P2-38）：传输/鉴权类失败清 origin 换线重试一次；
            // 业务解析错误换线也一样，直接抛
            if (e.kind == SourceError.PARSE || e.kind == SourceError.EMPTY ||
                e.kind == SourceError.NOT_FOUND) throw e
            if (origin == used) origin = ""
            apiOn(ensureOrigin(), path, params)
        }
    }

    /** 响应体 AES 密钥：规则包 profiles.body_key 覆盖，长度须 16 字节（批次I）。 */
    private fun bodyKey(): String =
        manifest.options["body_key"]?.takeIf { it.length == AES_BYTES } ?: BODY_KEY

    /** 响应体 AES IV：规则包 profiles.body_iv 覆盖，长度须 16 字节（批次I）。 */
    private fun bodyIv(): String =
        manifest.options["body_iv"]?.takeIf { it.length == AES_BYTES } ?: BODY_IV

    private suspend fun apiOn(
        base: String, path: String, params: Map<String, String>,
    ): JsonObject = withContext(Dispatchers.IO) {
        val form = FormBody.Builder().apply {
            FIXED.forEach { (k, v) -> add(k, v) }
            params.forEach { (k, v) -> add(k, v) }
        }.build()
        val req = Request.Builder().url(base.trimEnd('/') + "/api.php" + path)
            .post(form).header("Referer", base.trimEnd('/') + "/").build()
        val resp = context.execute(req)
        if (!resp.isSuccessful) {
            throw SourceException(httpStatusError(resp.status), "HTTP ${resp.status} $path",
                httpStatus = resp.status)
        }
        val text = resp.body
        val env = json.parseToJsonElement(text).jsonObject
        if (env.str("errcode")?.toIntOrNull() != 0) {
            throw SourceException(SourceError.PARSE,
                "野果短剧：" + (env.str("msg") ?: "接口错误"))
        }
        val data = env.str("data")?.takeIf { it.isNotBlank() }
            ?: throw SourceException(SourceError.EMPTY, "野果短剧接口未下发数据")
        val sealed = Base64.getDecoder().decode(data.replace(" ", "+"))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        // 密钥可被规则包 profiles.body_key/body_iv 覆盖（批次I）：
        // 站点轮换响应体密钥时不用发版；长度不合规（AES-128 需 16B）回退内置
        cipher.init(Cipher.DECRYPT_MODE,
            SecretKeySpec(bodyKey().toByteArray(), "AES"),
            IvParameterSpec(bodyIv().toByteArray()))
        val box = json.parseToJsonElement(
            String(cipher.doFinal(sealed), Charsets.UTF_8)).jsonObject
        box.obj("data") ?: box
    }

    private fun cardOf(o: JsonObject): Item? {
        val id = o.str("video_id") ?: return null
        val title = o.str("title")?.takeIf { it.isNotBlank() } ?: return null
        return Item(ItemRef(manifest.id, id), title, o.str("cover"))
    }

    override suspend fun categories(): List<Category> {
        runCatchingCancellable { ensureOrigin() }
        return modules
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        ensureOrigin()
        val code = query.categoryId
            ?.takeIf { id -> modules.any { it.id == id } } ?: moduleCode
        val box = api("/api/home/recommendDetail",
            mapOf("module_code" to code, "page" to query.page.toString()))
        val items = box.arr("list")?.mapNotNull { cardOf(it.jsonObject) } ?: emptyList()
        val total = box.str("total")?.toIntOrNull() ?: moduleTotal
        return Page(items, hasMore = items.isNotEmpty() && query.page * 20 < total)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val box = api("/api/search/result",
            mapOf("keyword" to query.keyword, "page" to query.page.toString()))
        val items = box.arr("list")?.mapNotNull { cardOf(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = box.str("has_more") == "true")
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val box = api("/api/playlet/detail", mapOf("id" to ref.rawId))
        val d = box.obj("data") ?: box
        if (d.str("video_id") == null) {
            throw SourceException(SourceError.PARSE, "野果短剧未返回作品详情")
        }
        val seen = mutableSetOf<String>()
        val episodes = d.arr("episodes")?.mapIndexedNotNull { i, el ->
            val ep = el.jsonObject
            val eid = ep.str("id")?.takeIf { it.isNotBlank() && seen.add(it) }
                ?: return@mapIndexedNotNull null
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", eid),
                ep.str("title")?.takeIf { it.isNotBlank() } ?: "第${i + 1}集", i)
        } ?: emptyList()
        return Detail(
            Item(ref, d.str("title")?.takeIf { it.isNotBlank() } ?: "作品 ${ref.rawId}",
                d.str("cover")),
            d.str("description"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val usedOrigin = ensureOrigin()
        val box = try {
            apiOn(usedOrigin, "/api/playlet/play",
                mapOf("video_id" to episode.itemId, "episode_id" to episode.episodeId))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (origin == usedOrigin) origin = "" // 只失效自己用过的线路
            api("/api/playlet/play",
                mapOf("video_id" to episode.itemId, "episode_id" to episode.episodeId))
        }
        val data = box.obj("data") ?: box
        var url = data.arr("video_lines")?.firstNotNullOfOrNull { el ->
            el.jsonObject.str("url")?.takeIf {
                it.contains(".m3u8") || it.contains(".mp4")
            }
        } ?: data.str("video_url")?.takeIf { it.isNotBlank() }
        if (url.isNullOrBlank()) {
            throw SourceException(SourceError.EMPTY, "野果短剧该集未下发播放地址")
        }
        return listOf(Stream(url, mapOf("Referer" to ensureOrigin() + "/")))
    }

    private companion object {
        const val BODY_KEY = "2acf7e91e9864673"
        const val BODY_IV = "1c29882d3ddfcfd6"
        // AES-128 要求密钥/IV 恰好 16 字节：规则包给的覆盖值长度不对就回退
        // 内置常量（宁可解密失败报 PARSE，不让非法长度直接抛
        // InvalidKeyException 堆栈）
        const val AES_BYTES = 16
        val FIXED = linkedMapOf(
            "bundleId" to "com.pwa.mater", "version" to "1.3.2",
            "oauth_type" to "web", "language" to "zh", "via" to "pwa",
            "oauth_id" to "7d05538c4b8a5e74e82f93c0dab0163c",
            "trace_id" to "7d05538c4b8a5e74e82f93c0dab0163c")
        val FALLBACK = listOf("https://22e8d4.qnbkvocd.cc", "https://blue.qnbkvocd.cc", "https://8d047e.jledfrav.cc", "https://707fc9.jledfrav.cc",
            "https://ab9f57.jledfrav.cc", "https://a75339.jledfrav.cc",
            "https://29d69f.jledfrav.cc", "https://3f81c2.jledfrav.cc")
    }
}
