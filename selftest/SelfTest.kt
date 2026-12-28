import com.yueying.player.data.source.*
import com.yueying.player.domain.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

fun manifest(id: String, name: String, base: String) =
    SourceManifest(id, name, "api", listOf(base))

fun main() = runBlocking {
    val rulesDir = File("app/src/main/assets/rules")
    val adapters = mutableListOf<SourceAdapter>()
    // MacCMS 模板源
    val bases = mapOf(
        "senlin" to "https://slapibf.com", "zy155" to "https://www.155api.com",
        "naixx" to "https://www.naixxzy.com", "changzhang" to "https://www.changzhang.tv")
    mapOf("senlin" to "20", "zy155" to "38", "naixx" to "29", "changzhang" to "5")
        .forEach { (id, t) ->
            adapters += MacCmsAdapter(manifest(id, id, bases[id]!!), defaultType = t)
        }
    // 声明式规则源
    rulesDir.listFiles { f -> f.extension == "json" }?.forEach { f ->
        val rule = kotlinx.serialization.json.Json
            .parseToJsonElement(f.readText()).let {
                it as kotlinx.serialization.json.JsonObject
            }
        val id = rule["id"]!!.let {
            (it as kotlinx.serialization.json.JsonPrimitive).content
        }
        adapters += DeclarativeAdapter(manifest(id, id, ""), rule)
    }
    adapters += JsonApiAdapter(manifest("lizhi", "荔枝", "https://liz01.com"),
        JsonApiAdapter.CONFIGS.getValue("lizhi"))
    adapters += MadouAdapter(manifest("madou", "麻豆", "https://madou.club"))
    adapters += HuakuiAdapter(manifest("huakui", "花魁", "https://huakui.net"))
    adapters += MiragesAdapter(SourceManifest("911bl", "911爆料", "api",
        listOf("https://r0jn9.itlfjfrz.cc", "https://911.wsmnaptw.cc")))
    adapters += ChunseAdapter(manifest("chunse", "春色", "https://mobile.opcbzrh.com"))
    adapters += Duanju51Adapter(manifest("huangguo-official", "51短剧", "https://dq8n1stgzdrm7.cloudfront.net"))

    var pass = 0; var fail = 0
    adapters += ChengguoAdapter(SourceManifest("chengguo", "chengguo", "api", listOf("https://12.cyjoifcwr.cc", "https://chengguodj.com", "https://chengguo7.com", "https://11.fhhozyfpm.cc")))
    adapters += Ai2048Adapter(SourceManifest("2048ai", "2048ai", "api", listOf("https://2048ai.vip")))
    adapters += HongdouAdapter(SourceManifest("hongdou", "hongdou", "api", listOf("https://hdandroidapi1.dfaixnsaas.cc")))
    adapters += HuangguaAdapter(SourceManifest("huanggua", "huanggua", "api", listOf("https://d3j082m2h0phd0.cloudfront.net")))
    adapters += HuangguoAdapter(SourceManifest("huangguo", "huangguo", "api", listOf("https://f17d8.gcnvuvpqf.cc", "https://thu.ebjztzjm.cc", "https://d2f1636icqru0f.cloudfront.net", "https://pku.ebjztzjm.cc")))
    adapters += YeguoAdapter(SourceManifest("yeguo", "yeguo", "api", listOf("https://22e8d4.hcyhkokt.cc", "https://as.hcyhkokt.cc", "https://22e8d4.jihhwozu.cc", "https://as.jihhwozu.cc")))
    adapters += AihuangdouAdapter(SourceManifest("aihuangdou", "aihuangdou", "html", listOf("https://aihuangdou.com")))
    // 香蕉短剧：封面明文 jpg/png，通用魔数判定即可（无 CoverImage 解密分支）
    adapters += XiangjiaoAdapter(SourceManifest("xiangjiao", "香蕉短剧", "api", listOf("https://lsj43.xyz", "https://liaz.xyz", "https://xjai7.com")))
    // LissAV：封面明文 jpg；流须带 sign 头打开（见下方 headers 透传）
    adapters += LissavAdapter(SourceManifest("lissav", "LissAV", "html", listOf("https://lissav.sbs", "https://madou8.one", "https://madou8.nl")))
    val only = System.getenv("ONLY")
    for (adapter in adapters.filter { only == null || it.manifest.id == only }) {
        val id = adapter.manifest.id
        try {
            val page = withTimeoutOrNull(30_000) { adapter.list(ListQuery(page = 1)) }
                ?: throw Exception("list 超时")
            check(page.items.isNotEmpty()) { "列表为空" }
            val first = page.items.first()
            val coverOk = page.items.count { !it.coverUrl.isNullOrBlank() }
            val detail = withTimeoutOrNull(30_000) { adapter.detail(first.ref) }
                ?: throw Exception("detail 超时")
            val eps = detail.lines.flatMap { it.episodes }
            check(eps.isNotEmpty()) { "无剧集" }
            val streams = runCatching { withTimeoutOrNull(30_000) { adapter.resolve(eps.first().ref) } }.getOrNull()
            val streamUrl = streams?.firstOrNull()?.url
            val streamHeaders = streams?.firstOrNull()?.headers ?: emptyMap()
            // 验封面真能解码（魔数）与流真能打开
            var coverMagic = "无封面"
            first.coverUrl?.let { cu ->
                runCatching {
                    var b = java.net.URL(cu).readBytes()
                    if (cu.contains(".bnc")) {
                        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
                        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec("525202f9149e061d".toByteArray(), "AES"))
                        b = cipher.doFinal(b)
                    }
                    if (cu.contains("changheai.com")) {
                        fun hex(s: String) = ByteArray(s.length / 2) {
                            s.substring(it * 2, it * 2 + 2).toInt(16).toByte()
                        }
                        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec(hex("88ce35562a6f085b53a00145444c445f"), "AES"),
                            javax.crypto.spec.IvParameterSpec(hex("d005d14d7ce6312ae54527a659be2c55")))
                        b = cipher.doFinal(b)
                    }
                    if (cu.contains("biacea.cn") || cu.contains("ljsjlr.cn") || cu.contains("elcvgx.com") || cu.contains("bnghgs.cn")) {
                        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec("f5d965df75336270".toByteArray(), "AES"),
                            javax.crypto.spec.IvParameterSpec("97b60394abc2fbe1".toByteArray()))
                        b = cipher.doFinal(b)
                    }
                    if (cu.contains("/v3/image/") || cu.contains("ymkizv84.work") || cu.contains("rlkfus.cn")) {
                        val k = (if (cu.contains("ymkizv84.work")) "2020-zq3-888"
                            else "2019ysapp7527").toByteArray()
                        b = b.copyOf()
                        for (i in 0 until minOf(100, b.size))
                            b[i] = (b[i].toInt() xor k[i % k.size].toInt()).toByte()
                    }
                    coverMagic = when {
                        b.size > 3 && b[0] == 0xFF.toByte() -> "jpg"
                        b.size > 4 && b[1] == 'P'.code.toByte() -> "png"
                        b.size > 12 && b[8] == 'W'.code.toByte() -> "webp"
                        else -> "加密/未知"
                    }
                }
            }
            var streamOk = "无流"
            streamUrl?.let { su ->
                runCatching {
                    val conn = java.net.URL(su).openConnection()
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                    streamHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                    val body = conn.getInputStream().readBytes().decodeToString()
                    streamOk = if (body.contains("#EXTM3U") || su.contains(".mp4")) "可打开" else "非m3u8"
                }.onFailure { streamOk = "打不开:${it.message?.take(40)}" }
            }
            println("PASS $id 列表${page.items.size} 封面$coverOk($coverMagic) 剧集${eps.size} 流$streamOk " +
                "流=${streamUrl?.take(60) ?: "无(需嗅探/登录)"}")
            pass++
        } catch (e: Exception) {
            println("FAIL $id ${e.message}")
            fail++
        }
    }
    println("== $pass 通过 / $fail 失败 ==")
}
