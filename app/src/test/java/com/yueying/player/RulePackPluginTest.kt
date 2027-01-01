package com.yueying.player

import com.yueying.player.data.source.ProfileOverrides
import com.yueying.player.data.source.RulePack
import com.yueying.player.data.source.RulePackBundle
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 源插件化纯逻辑单测（批次I）：profiles 参数覆盖 + zip 容器。
 *
 * 覆盖三块：
 *  1) [ProfileOverrides] 的键白名单/保留键/值约束/合并方向；
 *  2) [RulePack.parsePack] 的三段式 sha256（带 profiles 时口径变化）与篡改拒绝；
 *  3) [RulePackBundle] 的 zip 解包、条目名白名单、路径穿越拒绝。
 * 全部离线，不触网络与 Android 框架（zip 用 JDK 自带实现构造）。
 */
class RulePackPluginTest {

    private fun manifest(
        id: String = "chunse",
        options: Map<String, String> = emptyMap(),
    ) = SourceManifest(
        id = id, name = "测试源", type = "api",
        baseUrls = listOf("https://old.example.invalid"),
        options = options,
    )

    private fun expectReject(why: String, block: () -> Unit) {
        try {
            block()
            fail("应拒绝：$why")
        } catch (e: IllegalArgumentException) {
            // 预期
        }
    }

    /** 用 [RulePack.canonical] 算规范化 JSON（与线上校验同一实现）。 */
    private fun canonical(obj: Map<String, kotlinx.serialization.json.JsonElement>): String =
        RulePack.canonical(JsonObject(obj))

    // ---------- ProfileOverrides.parse ----------

    @Test
    fun profilesAcceptWhitelistedKeys() {
        val obj = buildJsonObject {
            putJsonObject("chunse") {
                put("seg_base", "https://segs.example.invalid")
            }
            putJsonObject("huangguo") {
                put("protocol", "dx150-edge-v1")
                put("canon", "huangguoai.com")
            }
        }
        val parsed = ProfileOverrides.parse(obj)
        assertEquals(2, parsed.size)
        assertEquals("https://segs.example.invalid", parsed["chunse"]?.get("seg_base"))
        assertEquals("dx150-edge-v1", parsed["huangguo"]?.get("protocol"))
    }

    @Test
    fun profilesRejectUnknownKey() {
        // 不在 ALLOWED_KEYS 的键整包拒绝（不静默忽略）
        val obj = buildJsonObject {
            putJsonObject("chunse") { put("not_a_real_key", "x") }
        }
        expectReject("非白名单键") { ProfileOverrides.parse(obj) }
    }

    @Test
    fun profilesRejectReservedAdapterKey() {
        // adapter 是保留键：允许覆盖等于让包改适配器选型
        val obj = buildJsonObject {
            putJsonObject("chunse") { put("adapter", "code:huangguo") }
        }
        expectReject("保留键 adapter") { ProfileOverrides.parse(obj) }
    }

    @Test
    fun profilesRejectBadKeyShape() {
        expectReject("大写键名") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject("chunse") { put("Seg_Base", "x") }
            })
        }
        expectReject("数字开头") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject("chunse") { put("1seg", "x") }
            })
        }
    }

    @Test
    fun profilesRejectControlCharsAndTooLong() {
        expectReject("控制字符") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject("chunse") { put("seg_base", "https://a\u0001b") }
            })
        }
        expectReject("值过长") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject("chunse") { put("seg_base", "x".repeat(513)) }
            })
        }
    }

    @Test
    fun profilesRejectEmptyObject() {
        expectReject("空对象") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject("chunse") { }
            })
        }
    }

    // ---------- ProfileOverrides.applyTo ----------

    @Test
    fun applyToMergesWhenNoManifestOption() {
        val m = manifest("chunse")
        val applied = ProfileOverrides.applyTo(
            m, mapOf("chunse" to mapOf("seg_base" to "https://new.example.invalid")))
        assertEquals("https://new.example.invalid", applied.options["seg_base"])
    }

    @Test
    fun manifestOptionsWinOverPack() {
        // 清单随包编译、是可信基线：同名键不被规则包覆盖
        val m = manifest("chunse", mapOf("seg_base" to "https://manifest.example.invalid"))
        val applied = ProfileOverrides.applyTo(
            m, mapOf("chunse" to mapOf("seg_base" to "https://pack.example.invalid")))
        assertEquals("https://manifest.example.invalid", applied.options["seg_base"])
    }

    @Test
    fun applyToReturnsSameInstanceWithoutOverride() {
        val m = manifest("chunse")
        assertSame(m, ProfileOverrides.applyTo(m, emptyMap()))
        assertSame(m, ProfileOverrides.applyTo(m, mapOf("other" to mapOf("seg_base" to "x"))))
    }

    // ---------- RulePack.parsePack 三段式 sha256 ----------

    @Test
    fun packWithProfilesUsesThreeSegmentHash() {
        val rules = JsonObject(emptyMap())
        val domains = buildJsonObject {
            putJsonArray("chunse") { add("https://new.example.invalid") }
        }
        val profiles = buildJsonObject {
            putJsonObject("chunse") { put("seg_base", "https://segs.example.invalid") }
        }
        // 有 profiles 时哈希覆盖 {domains, profiles, rules} 整体
        val hash = RulePack.sha256Hex(canonical(mapOf(
            "domains" to domains,
            "profiles" to profiles,
            "rules" to rules,
        )))
        val packText = buildJsonObject {
            put("version", 2)
            put("rules", rules)
            put("domains", domains)
            put("profiles", profiles)
            put("sha256", hash)
        }.toString()
        val pack = RulePack.parsePack(packText)
        assertEquals(2, pack.version)
        assertEquals("https://segs.example.invalid", pack.profiles["chunse"]?.get("seg_base"))
        assertEquals(listOf("https://new.example.invalid"), pack.domains["chunse"])
    }

    @Test
    fun packWithTamperedProfilesRejected() {
        val rules = JsonObject(emptyMap())
        val profiles = buildJsonObject {
            putJsonObject("chunse") { put("seg_base", "https://segs.example.invalid") }
        }
        val hash = RulePack.sha256Hex(canonical(mapOf(
            "domains" to JsonObject(emptyMap()),
            "profiles" to profiles,
            "rules" to rules,
        )))
        // 改值不改哈希：必须被拒（防只改参数不改 sha256）
        val tampered = buildJsonObject {
            put("version", 2)
            put("rules", rules)
            put("profiles", buildJsonObject {
                putJsonObject("chunse") { put("seg_base", "https://evil.example.invalid") }
            })
            put("sha256", hash)
        }.toString()
        expectReject("profiles 被篡改") { RulePack.parsePack(tampered) }
    }

    @Test
    fun legacyRulesOnlyPackStillParses() {
        // 旧包（只有 rules，无 domains/profiles）口径不变，存量托管包不必重签
        val rule = buildJsonObject {
            putJsonObject("list") {
                put("path", "/list/{page}")
                put("card", ".item")
            }
            putJsonObject("detail") { put("path", "/detail/{id}") }
            putJsonObject("play") { put("path", "/play/{ep}") }
        }
        val rules = JsonObject(mapOf("heitao" to rule))
        val hash = RulePack.sha256Hex(canonical(mapOf("rules" to rules)))
        // 旧口径是 canonical(rules) 本身，不是包了 rules 壳的对象
        val legacyHash = RulePack.sha256Hex(RulePack.canonical(rules))
        val text = buildJsonObject {
            put("version", 1)
            put("rules", rules)
            put("sha256", legacyHash)
        }.toString()
        val pack = RulePack.parsePack(text)
        assertEquals(1, pack.version)
        assertTrue(pack.profiles.isEmpty())
        assertTrue(pack.domains.isEmpty())
    }

    // ---------- RulePackBundle(zip) ----------

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    @Test
    fun isZipDetectsMagic() {
        val bytes = zip("manifest.json" to "{}")
        assertTrue(RulePackBundle.isZip(bytes))
        assertFalse(RulePackBundle.isZip("""{"version":1}""".toByteArray()))
        assertFalse(RulePackBundle.isZip(ByteArray(0)))
    }

    @Test
    fun unpackProducesParseablePack() {
        val domains = buildJsonObject {
            putJsonArray("chunse") { add("https://new.example.invalid") }
        }
        val profiles = buildJsonObject {
            putJsonObject("chunse") { put("seg_base", "https://segs.example.invalid") }
        }
        val rules = JsonObject(emptyMap())
        val hash = RulePack.sha256Hex(canonical(mapOf(
            "domains" to domains,
            "profiles" to profiles,
            "rules" to rules,
        )))
        val manifestJson = buildJsonObject {
            put("version", 3)
            put("sha256", hash)
        }.toString()

        val bytes = zip(
            "manifest.json" to manifestJson,
            "domains.json" to domains.toString(),
            "profiles.json" to profiles.toString(),
        )
        val text = RulePackBundle.unpack(bytes)
        // 解包结果必须能直接过 parsePack（同一套校验）
        val pack = RulePack.parsePack(text)
        assertEquals(3, pack.version)
        assertEquals("https://segs.example.invalid", pack.profiles["chunse"]?.get("seg_base"))
    }

    @Test
    fun unpackSupportsPerSourceFiles() {
        val domains = buildJsonObject {
            putJsonArray("yeguo") { add("https://new.example.invalid") }
        }
        val profiles = buildJsonObject {
            putJsonObject("yeguo") {
                put("body_key", "0123456789abcdef")
                put("body_iv", "fedcba9876543210")
            }
        }
        val hash = RulePack.sha256Hex(canonical(mapOf(
            "domains" to domains,
            "profiles" to profiles,
            "rules" to JsonObject(emptyMap()),
        )))
        val bytes = zip(
            "manifest.json" to buildJsonObject {
                put("version", 4); put("sha256", hash)
            }.toString(),
            "domains.json" to domains.toString(),
            "profiles/yeguo.json" to buildJsonObject {
                put("body_key", "0123456789abcdef")
                put("body_iv", "fedcba9876543210")
            }.toString(),
        )
        val pack = RulePack.parsePack(RulePackBundle.unpack(bytes))
        assertEquals(4, pack.version)
        assertEquals("0123456789abcdef", pack.profiles["yeguo"]?.get("body_key"))
    }

    @Test
    fun unpackRejectsPathTraversal() {
        val bytes = zip(
            "manifest.json" to """{"version":1,"sha256":"x"}""",
            "../evil.json" to "{}",
        )
        expectReject("路径穿越") { RulePackBundle.unpack(bytes) }
    }

    @Test
    fun unpackRejectsUnknownEntry() {
        val bytes = zip(
            "manifest.json" to """{"version":1,"sha256":"x"}""",
            "random.bin" to "x",
        )
        expectReject("未知条目") { RulePackBundle.unpack(bytes) }
    }

    @Test
    fun unpackRejectsMissingManifest() {
        val bytes = zip("domains.json" to "{}")
        expectReject("缺 manifest") { RulePackBundle.unpack(bytes) }
    }

    @Test
    fun unpackRejectsMissingVersion() {
        val bytes = zip("manifest.json" to """{"sha256":"x"}""")
        expectReject("缺 version") { RulePackBundle.unpack(bytes) }
    }

    @Test
    fun jsonPackStillSupportedByInstallPath() {
        // installFromBytes 对非 zip 字节按 UTF-8 JSON 处理（这里只验分派逻辑的前置判断）
        val jsonBytes = """{"version":1,"rules":{},"sha256":"x"}""".toByteArray()
        assertFalse(RulePackBundle.isZip(jsonBytes))
        assertTrue(jsonBytes.toString(Charsets.UTF_8).startsWith("{\"version\":1"))
    }
    // ---------- 全局条目 _global（批次J）----------

    @Test
    fun globalEntryAcceptsImageProxy() {
        val obj = buildJsonObject {
            putJsonObject(ProfileOverrides.GLOBAL_ID) {
                put("img_proxy", "https://proxy.example.invalid")
            }
        }
        val parsed = ProfileOverrides.parse(obj)
        assertEquals("https://proxy.example.invalid",
            parsed[ProfileOverrides.GLOBAL_ID]?.get("img_proxy"))
    }

    @Test
    fun globalEntryRejectsNonGlobalKey() {
        // _global 只能放全局类键，放 seg_base 这类源级键要拒绝
        expectReject("_global 放了源级键") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject(ProfileOverrides.GLOBAL_ID) {
                    put("seg_base", "https://x.example.invalid")
                }
            })
        }
    }

    @Test
    fun sourceEntryRejectsGlobalKey() {
        // img_proxy 挂在某个源上不生效，直接拒绝（不静默忽略）
        expectReject("源条目放了 img_proxy") {
            ProfileOverrides.parse(buildJsonObject {
                putJsonObject("chunse") {
                    put("img_proxy", "https://proxy.example.invalid")
                }
            })
        }
    }

    @Test
    fun globalEntryNotAppliedToManifest() {
        // _global 不对应任何源：applyTo 不应改动任何 manifest
        val m = manifest("chunse")
        val applied = ProfileOverrides.applyTo(m, mapOf(
            ProfileOverrides.GLOBAL_ID to mapOf("img_proxy" to "https://p.example.invalid")))
        assertSame(m, applied)
    }
}
