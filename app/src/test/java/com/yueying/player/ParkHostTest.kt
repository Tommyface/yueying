package com.yueying.player

import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.park.ParkImageDecrypt
import com.yueying.player.data.source.park.compareParkVersions
import com.yueying.player.data.source.park.isParkSourceId
import com.yueying.player.data.source.park.parkBlocksFromDetail
import com.yueying.player.data.source.park.parkCategories
import com.yueying.player.data.source.park.parkChapterBlocks
import com.yueying.player.data.source.park.parkDecryptImage
import com.yueying.player.data.source.park.parkDetailFromJson
import com.yueying.player.data.source.park.parkErrorToSource
import com.yueying.player.data.source.park.parkLooksLikeImage
import com.yueying.player.data.source.park.parkPageFromJson
import com.yueying.player.data.source.park.parkStreamsFromJson
import com.yueying.player.data.source.park.parkUrlAllowed
import com.yueying.player.data.source.park.parseParkIndex
import com.yueying.player.data.source.park.parseParkManifest
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.ContentBlock
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Park 插件宿主纯逻辑单测：manifest/白名单/映射/解密/仓库索引。 */
class ParkHostTest {

    private fun manifestJson(extra: String = ""): String = """
        {"key":"demo","name":"演示站","version":"0.1.2","type":"video",
         "homepage":"https://example.com","domains":["example.com","cdn.example.net"],
         "defaultFeed":"hot",
         "feeds":[{"key":"hot","label":"热门"},{"key":"new","label":"最新",
           "options":[{"key":"cat","dynamic":true}]}],
         "methods":["feed","search","detail","videos","filterOptions"],
         "account":true $extra}
    """.trimIndent()

    @Test fun manifestParseAndDegraded() {
        val m = parseParkManifest(manifestJson())
        assertEquals("park-demo", m.sourceId)
        assertTrue(isParkSourceId(m.sourceId))
        assertEquals(listOf("example.com", "cdn.example.net"), m.domains)
        assertTrue("账号登录" in m.degraded)
        assertTrue("动态筛选" in m.degraded)
        val caps = m.capabilities()
        assertTrue(Capability.LIST in caps && Capability.PLAY in caps)
        assertFalse(Capability.ARTICLE in caps)
        // 分类：defaultFeed 置顶
        assertEquals("hot", parkCategories(m).first().id)
        val sm = m.toSourceManifest()
        assertEquals("park", sm.type)
        assertTrue(sm.note!!.contains("降级"))
    }

    @Test fun manifestRejectsBadKeyAndNoDomains() {
        assertThrows(IllegalArgumentException::class.java) {
            parseParkManifest(manifestJson().replace("\"demo\"", "\"../evil\""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseParkManifest(
                """{"key":"x","name":"x","version":"0.0.1","type":"video",
                    "methods":["feed"]}""")
        }
        // domains 缺省从 homepage 推导
        val m = parseParkManifest(
            """{"key":"x","name":"x","version":"0.0.1","type":"comic",
                "homepage":"https://www.site.example/path",
                "methods":["feed","detail","chapter"]}""")
        assertEquals(listOf("www.site.example"), m.domains)
        assertTrue(Capability.ARTICLE in m.capabilities())
    }

    @Test fun whitelistEnforced() {
        val domains = listOf("example.com")
        assertTrue(parkUrlAllowed("https://example.com/a", domains))
        assertTrue(parkUrlAllowed("https://www.example.com/a?x=1", domains))
        assertTrue(parkUrlAllowed("https://deep.sub.example.com/", domains))
        assertFalse(parkUrlAllowed("https://evil-example.com/", domains))
        assertFalse(parkUrlAllowed("https://example.com.evil.com/", domains))
        assertFalse(parkUrlAllowed("https://user@example.com/", domains))
        assertFalse(parkUrlAllowed("https://example.com:8443/", domains))
        assertFalse(parkUrlAllowed("https://127.0.0.1/", domains))
        assertFalse(parkUrlAllowed("file:///etc/passwd", domains))
        assertFalse(parkUrlAllowed("javascript:alert(1)", domains))
        assertFalse(parkUrlAllowed("not a url", domains))
    }

    @Test fun pageAndDetailMapping() {
        val m = parseParkManifest(manifestJson())
        val page = parkPageFromJson(Json.parseToJsonElement(
            """{"items":[{"id":123,"title":"片 A","cover":"https://img.example.com/a.jpg",
                "duration":125},{"id":"","title":"坏条目"},{"title":"无 id"}],
                "hasNext":true,"cursor":"c2"}"""), m)
        assertEquals(1, page.items.size)
        assertEquals("123", page.items[0].ref.rawId)
        assertEquals("park-demo", page.items[0].ref.sourceId)
        assertEquals("2:05", page.items[0].subtitle)
        assertTrue(page.hasMore)
        assertEquals("c2", page.nextCursor)

        val detail = parkDetailFromJson(Json.parseToJsonElement(
            """{"id":"123","title":"片 A","description":"简介",
                "chapters":[{"id":"e1","title":"第1集"},{"id":"e2","title":"第2集"}]}"""),
            m, "123")
        assertEquals(1, detail.lines.size)
        assertEquals(2, detail.lines[0].episodes.size)
        assertEquals("e2", detail.lines[0].episodes[1].ref.episodeId)

        // 无 chapters 单集占位
        val single = parkDetailFromJson(Json.parseToJsonElement(
            """{"id":"9","title":"单片"}"""), m, "9")
        assertEquals("_", single.lines[0].episodes[0].ref.episodeId)
    }

    @Test fun streamsMappingPreferredFirst() {
        val streams = parkStreamsFromJson(Json.parseToJsonElement(
            """[{"quality":720,"label":"720P","url":"https://cdn.example.com/a.m3u8"},
                {"quality":1080,"label":"1080P","url":"https://cdn.example.com/b.m3u8",
                 "preferred":true,"headers":{"Referer":"https://example.com/"}},
                {"url":"javascript:bad"}]"""))
        assertEquals(2, streams.size)
        assertEquals("1080P", streams[0].quality)
        assertEquals("https://example.com/", streams[0].headers["Referer"])
        assertThrows(Exception::class.java) {
            parkStreamsFromJson(Json.parseToJsonElement("[]"))
        }
    }

    @Test fun blocksAndChapterMapping() {
        val blocks = parkBlocksFromDetail(Json.parseToJsonElement(
            """{"blocks":[{"type":"text","text":"正文"},
                {"type":"image","url":"https://img.example.com/1.jpg"},
                {"type":"video","id":"v9","preview":"https://img.example.com/p.jpg"}]}"""))
        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is ContentBlock.Paragraph)
        assertTrue(blocks[1] is ContentBlock.Image)
        assertEquals("park-video://v9", (blocks[2] as ContentBlock.Video).url)

        val chapter = parkChapterBlocks(Json.parseToJsonElement(
            """{"pages":[{"url":"https://img.example.com/1.jpg"},
                {"url":"https://img.example.com/2.jpg"}]}"""))
        assertEquals(2, chapter.size)
        val novel = parkChapterBlocks(Json.parseToJsonElement(
            """{"title":"第一章","paragraphs":["段一","段二"]}"""))
        assertTrue(novel[0] is ContentBlock.Heading)
        assertEquals(3, novel.size)
    }

    @Test fun errorMapping() {
        assertEquals(SourceError.LOGIN_REQUIRED,
            parkErrorToSource("LOGIN_REQUIRED", "x").kind)
        assertEquals(SourceError.BLOCKED,
            parkErrorToSource("CLOUDFLARE", "x").kind)
        assertEquals(SourceError.NOT_FOUND,
            parkErrorToSource("NOT_FOUND", "x").kind)
        // 未知错误码不臆测为网络（避免误触发镜像重试/健康惩罚）
        assertEquals(SourceError.UNKNOWN,
            parkErrorToSource("WHATEVER", "x").kind)
    }

    @Test fun indexParseAndVersionCompare() {
        val entries = parseParkIndex(
            """{"name":"repo","apiVersion":2,"sources":[
                {"key":"a","name":"A","version":"0.2.0","file":"a.js",
                 "sha256":"${"a".repeat(64)}"},
                {"key":"b","name":"B","version":"0.1.0",
                 "url":"http://insecure.example.com/b.js"},
                {"key":"../evil","name":"E","version":"9.9.9",
                 "url":"https://example.com/e.js"}]}""",
            "https://repo.example.com/sources/index.json")
        assertEquals(1, entries.size)
        assertEquals("https://repo.example.com/sources/a.js", entries[0].url)
        // 官方 index 字段 type/category/minAppVersion/metadataOnly
        val official = parseParkIndex(
            """{"name":"HentaiPark 官方源","apiVersion":2,"sources":[
                {"key":"v1","name":"V","version":"0.1.0","type":"video",
                 "category":"jav","minAppVersion":"0.14.0","file":"v1.js"},
                {"key":"t1","name":"T","version":"0.1.0","type":"tavern",
                 "category":"tavern","metadataOnly":true,"file":"t1.js"}]}""",
            "https://raw.githubusercontent.com/twobirdsfly/Hentai-Park/" +
                "main/assets/sources/index.json")
        assertEquals(2, official.size)
        assertEquals("video", official[0].type)
        assertEquals("jav", official[0].category)
        assertTrue(official[0].hostSupported)
        assertFalse(official[0].metadataOnly)
        assertEquals(
            "https://raw.githubusercontent.com/twobirdsfly/Hentai-Park/" +
                "main/assets/sources/v1.js", official[0].url)
        assertFalse(official[1].hostSupported)
        assertTrue(official[1].metadataOnly)
        assertTrue(compareParkVersions("0.2.0", "0.10.0") < 0)
        assertTrue(compareParkVersions("1.0.0", "0.9.9") > 0)
        assertEquals(0, compareParkVersions("0.1.2", "0.1.2"))
    }

    @Test fun imageDecryptAesCbcXorEnvelope() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(32) { it.toByte() }
        assertTrue(parkLooksLikeImage(jpeg))
        // aes-cbc 往返
        val key = "f5d965df75336270"; val iv = "97b60394abc2fbe1"
        val ct = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE,
                SecretKeySpec(key.toByteArray(), "AES"),
                IvParameterSpec(iv.toByteArray()))
        }.doFinal(jpeg)
        assertFalse(parkLooksLikeImage(ct))
        val out = parkDecryptImage(ParkImageDecrypt.AesCbc(key, iv), ct)
        assertTrue(out.contentEquals(jpeg))
        // 明文直通
        assertTrue(parkDecryptImage(ParkImageDecrypt.AesCbc(key, iv), jpeg)
            .contentEquals(jpeg))
        // xor：Base64 文本逐字节循环 XOR
        val xorKey = "site-key".toByteArray()
        val xored = ByteArray(jpeg.size) {
            (jpeg[it].toInt() xor xorKey[it % xorKey.size].toInt()).toByte()
        }
        val b64 = Base64.getEncoder().encodeToString(xored)
            .toByteArray(Charsets.UTF_8)
        assertTrue(parkDecryptImage(ParkImageDecrypt.Xor("site-key"), b64)
            .contentEquals(jpeg))
        // base-envelope
        val envKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest("k1".toByteArray())
        val envCt = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(envKey, "AES"))
        }.doFinal(jpeg)
        val envelope = "base:k1:image/jpeg:" +
            Base64.getUrlEncoder().withoutPadding().encodeToString(envCt)
        assertTrue(parkDecryptImage(ParkImageDecrypt.BaseEnvelope,
            envelope.toByteArray()).contentEquals(jpeg))
    }
}
