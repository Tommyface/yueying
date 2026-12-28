package com.yueying.player

import com.yueying.player.data.SourceHealth
import com.yueying.player.data.source.DomainOverrides
import com.yueying.player.data.source.RulePack
import com.yueying.player.domain.model.SourceManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/**
 * 主力源域名外置纯逻辑单测（阶段三）：规则包 domains 段解析/哈希
 * 口径、覆盖 URL 校验、manifest 应用/回退、诊断低分提示判定。
 * 全部离线，不触网络与 Android 框架。
 */
class DomainOverrideTest {

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun expectReject(why: String, block: () -> Unit) {
        try {
            block()
            fail("应拒绝：$why")
        } catch (e: IllegalArgumentException) {
            // 预期
        }
    }

    @Test
    fun domainsOnlyPackParses() {
        // 纯域名包：无 rules，sha256 覆盖 {"domains":...,"rules":{}}
        val canonical = """{"domains":{"chunse":["https://new.example.invalid/app-api/v1"],"huangdou":["https://a.example.invalid","https://b.example.invalid"]},"rules":{}}"""
        val pack = RulePack.parsePack(
            """{"version":5,"domains":{"huangdou":["https://a.example.invalid","https://b.example.invalid"],"chunse":["https://new.example.invalid/app-api/v1"]},"sha256":"${sha256(canonical)}"}""")
        assertEquals(5, pack.version)
        assertTrue(pack.rules.isEmpty())
        assertEquals(
            listOf("https://a.example.invalid", "https://b.example.invalid"),
            pack.domains["huangdou"])
        // 路径保留（春色类 API 前缀域名）
        assertEquals(listOf("https://new.example.invalid/app-api/v1"),
            pack.domains["chunse"])
    }

    @Test
    fun mixedPackHashCoversDomains() {
        val rules = """{"demo":{"detail":{"path":"/d"},"list":{"path":"/"},"play":{"path":"/p"}}}"""
        val canonical =
            """{"domains":{"demo":["https://x.example.invalid"]},"rules":$rules}"""
        val pack = RulePack.parsePack(
            """{"version":6,"rules":$rules,"domains":{"demo":["https://x.example.invalid"]},"sha256":"${sha256(canonical)}"}""")
        assertTrue("demo" in pack.rules)
        assertEquals(listOf("https://x.example.invalid"), pack.domains["demo"])
        // 只改域名不改哈希 -> 拒绝（域名不可单独篡改）
        expectReject("篡改域名") {
            RulePack.parsePack(
                """{"version":6,"rules":$rules,"domains":{"demo":["https://evil.example.invalid"]},"sha256":"${sha256(canonical)}"}""")
        }
        // 带 domains 却按旧口径（仅 rules）算哈希 -> 拒绝
        expectReject("旧口径哈希带 domains") {
            RulePack.parsePack(
                """{"version":6,"rules":$rules,"domains":{"demo":["https://x.example.invalid"]},"sha256":"${sha256(rules)}"}""")
        }
    }

    @Test
    fun legacyPackWithoutDomainsStillParses() {
        val rules = """{"demo":{"detail":{"path":"/d"},"list":{"path":"/"},"play":{"path":"/p"}}}"""
        val pack = RulePack.parsePack(
            """{"version":7,"rules":$rules,"sha256":"${sha256(rules)}"}""")
        assertTrue(pack.domains.isEmpty())
        // domains 空对象按无覆盖处理（旧哈希口径）
        val pack2 = RulePack.parsePack(
            """{"version":7,"rules":$rules,"domains":{},"sha256":"${sha256(rules)}"}""")
        assertTrue(pack2.domains.isEmpty())
        // 两段皆空拒绝
        expectReject("空包") {
            RulePack.parsePack(
                """{"version":7,"rules":{},"sha256":"${sha256("{}")}"}""")
        }
    }

    @Test
    fun domainUrlValidation() {
        // 规范化：scheme/host 小写、去尾斜杠、显式 443 去除
        assertEquals("https://a.example.invalid/app-api/v1",
            DomainOverrides.normalize("x", "HTTPS://A.Example.Invalid:443/app-api/v1/"))
        assertEquals("https://a.example.invalid",
            DomainOverrides.normalize("x", " https://a.example.invalid/ "))
        // 拒绝清单：http 降级、IP/本机/内网、userinfo、query/fragment、
        // 非 443 端口、单标签 host、纯数字 TLD、空白
        for (bad in listOf(
            "http://a.example.invalid",
            "https://127.0.0.1",
            "https://192.168.1.10",
            "https://localhost",
            "https://nas.local",
            "https://svc.internal",
            "https://user:pass@a.example.invalid",
            "https://a.example.invalid/?x=1",
            "https://a.example.invalid/#frag",
            "https://a.example.invalid:8443",
            "https://intranet",
            "https://a.123",
            "https://a .example.invalid",
            "ftp://a.example.invalid",
            "",
        )) {
            expectReject(bad) { DomainOverrides.normalize("x", bad) }
        }
    }

    @Test
    fun domainPoolValidation() {
        fun packWith(domainsJson: String): String {
            val canonical = """{"domains":$domainsJson,"rules":{}}"""
            return """{"version":5,"domains":$domainsJson,"sha256":"${sha256(canonical)}"}"""
        }
        // 空池拒绝
        expectReject("空池") { RulePack.parsePack(packWith("""{"demo":[]}""")) }
        // 非数组拒绝
        expectReject("非数组") {
            RulePack.parsePack(packWith("""{"demo":"https://a.example.invalid"}"""))
        }
        // http 条目整包拒绝
        expectReject("http 条目") {
            RulePack.parsePack(packWith("""{"demo":["http://a.example.invalid"]}"""))
        }
        // 去重保序
        val pack = RulePack.parsePack(packWith(
            """{"demo":["https://a.example.invalid/","https://a.example.invalid","https://b.example.invalid"]}"""))
        assertEquals(
            listOf("https://a.example.invalid", "https://b.example.invalid"),
            pack.domains["demo"])
    }

    @Test
    fun applyToReplacesOrFallsBack() {
        val manifest = SourceManifest(
            id = "huangdou", name = "黄豆", type = "api",
            baseUrls = listOf("https://old1.example.invalid",
                "https://old2.example.invalid"))
        // 无覆盖：原实例返回，行为与外置前完全一致
        assertSame(manifest, DomainOverrides.applyTo(manifest, emptyMap()))
        assertSame(manifest, DomainOverrides.applyTo(
            manifest, mapOf("other" to listOf("https://x.example.invalid"))))
        // 有覆盖：整体替换（旧池不再保留），其余字段不变
        val applied = DomainOverrides.applyTo(manifest,
            mapOf("huangdou" to listOf("https://new.example.invalid")))
        assertEquals(listOf("https://new.example.invalid"), applied.baseUrls)
        assertEquals(manifest.id, applied.id)
        assertEquals(manifest.name, applied.name)
        assertEquals(manifest.capabilities, applied.capabilities)
        // 覆盖与现池相同：原实例（无谓重建）
        assertSame(manifest, DomainOverrides.applyTo(
            manifest, mapOf("huangdou" to manifest.baseUrls)))
    }

    @Test
    fun lowHealthHintPredicate() {
        val now = 1_000_000_000L
        // 未测源不提示
        assertFalse(SourceHealth().needsReplacementHint(now))
        // 健康源不提示
        assertFalse(SourceHealth(okCount = 50, failCount = 0,
            lastOkAt = now, lastFailAt = 0).needsReplacementHint(now))
        // 低分（非冷却）提示
        assertTrue(SourceHealth(okCount = 1, failCount = 20,
            lastOkAt = 0, lastFailAt = now - 60_000,
            consecutiveFails = 1).needsReplacementHint(now))
        // 冷却中提示
        assertTrue(SourceHealth(okCount = 10, failCount = 10,
            lastOkAt = 0, lastFailAt = now,
            consecutiveFails = 3).needsReplacementHint(now))
    }
}
