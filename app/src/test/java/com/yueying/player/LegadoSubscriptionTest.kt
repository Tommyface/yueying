package com.yueying.player

import com.yueying.player.data.source.LegadoImport
import com.yueying.player.data.source.LegadoSubscription
import com.yueying.player.data.source.RuleDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 阅读书源订阅纯逻辑单测（离线）：URL/大小校验、身份键规范化、
 * 差异合并（新增/更新/未变/阻断/已手改/已失效/覆盖本地源）、
 * 自动更新绝不含新增、大仓库分片转换。样本均为构造数据。
 */
class LegadoSubscriptionTest {

    private fun draft(name: String, base: String, adult: Boolean = false) =
        RuleDraft(name = name, base = base, adultGroup = adult,
            idSalt = name)

    private fun result(
        name: String,
        sourceUrl: String,
        hash: String,
        draft: RuleDraft?,
        adult: Boolean = false,
    ) = LegadoImport.Result(
        name = name, adult = adult, draft = draft,
        warnings = emptyList(),
        blockers = if (draft == null) listOf("需人工适配") else emptyList(),
        sourceUrl = sourceUrl, contentHash = hash)

    private fun record(
        identity: String, draft: RuleDraft, hash: String,
        subId: String = "sub1", adult: Boolean = false,
        draftHash: String = LegadoSubscription.draftHash(draft),
    ) = LegadoSubscription.InstalledRecord(
        identityKey = identity, sourceId = draft.sourceId(),
        subscriptionId = subId, contentHash = hash,
        draftHash = draftHash, adult = adult, name = draft.name)

    // ---- URL / 大小校验 ----

    @Test
    fun validateUrlOnlyHttps() {
        assertEquals("https://example.com/a.json",
            LegadoSubscription.validateUrl(" https://example.com/a.json "))
        for (bad in listOf(
            "http://example.com/a.json",
            "ftp://example.com/a.json",
            "https://user:pass@example.com/a.json",
            "https:///a.json",
            "",
            "not a url",
        )) {
            try {
                LegadoSubscription.validateUrl(bad)
                fail("应拒绝：$bad")
            } catch (expected: IllegalArgumentException) {
                // 预期拒绝
            }
        }
    }

    @Test
    fun checkSizeCapsAt10Mb() {
        LegadoSubscription.checkSize(LegadoSubscription.MAX_BYTES.toLong())
        LegadoSubscription.checkSize(-1) // 无 Content-Length 不预检失败
        try {
            LegadoSubscription.checkSize(
                LegadoSubscription.MAX_BYTES + 1L)
            fail("超 10MB 应拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("10MB"))
        }
    }

    // ---- 身份键 ----

    @Test
    fun identityKeyNormalizes() {
        assertEquals("https://example.com",
            LegadoSubscription.identityKey("https://EXAMPLE.com/"))
        assertEquals("https://example.com",
            LegadoSubscription.identityKey("example.com"))
        assertEquals("https://example.com/path",
            LegadoSubscription.identityKey("https://example.com:443/path/"))
        assertEquals("http://example.com:8080",
            LegadoSubscription.identityKey("http://example.com:8080/"))
        // #后缀区分同站多源，不抹掉
        assertEquals("https://example.com#a",
            LegadoSubscription.identityKey("https://example.com/#a"))
        assertTrue(
            LegadoSubscription.identityKey("https://example.com#a") !=
                LegadoSubscription.identityKey("https://example.com#b"))
        // 首行取用、模板/空返回空
        assertEquals("https://example.com",
            LegadoSubscription.identityKey("https://example.com\nhttps://x.com"))
        assertEquals("", LegadoSubscription.identityKey(""))
        assertEquals("", LegadoSubscription.identityKey("{{baseUrl}}"))
    }

    // ---- 差异合并 ----

    @Test
    fun diffClassifiesAllKinds() {
        val dNew = draft("新源", "https://new.example.com")
        val dUpd = draft("更新源", "https://upd.example.com")
        val dSame = draft("未变源", "https://same.example.com")
        val dMod = draft("手改源", "https://mod.example.com")
        val dGone = draft("失效源", "https://gone.example.com")
        val dLocal = draft("本地源", "https://local.example.com")

        val results = listOf(
            result("新源", "https://new.example.com", "h1", dNew),
            result("更新源", "https://upd.example.com/", "h2new", dUpd),
            result("未变源", "https://same.example.com", "h3", dSame),
            result("手改源", "https://mod.example.com", "h4new", dMod),
            result("阻断源", "https://blocked.example.com", "h5", null),
            result("本地源", "https://local.example.com", "h6", dLocal),
            // 与新源同身份键的重复条目
            result("新源副本", "https://NEW.example.com", "h1", dNew),
        )
        val installed = listOf(
            record("https://upd.example.com", dUpd, "h2old"),
            record("https://same.example.com", dSame, "h3"),
            // 台账草稿哈希与现本地不一致 = 本地已手改
            record("https://mod.example.com", dMod, "h4old",
                draftHash = "installed-hash"),
            record("https://gone.example.com", dGone, "h7"),
            // 台账有但本地源已删：仓库再出现按新增处理
            record("https://new.example.com",
                draft("旧新源", "https://old.example.com"), "h0"),
        )
        val localHashes = mapOf(
            dUpd.sourceId() to LegadoSubscription.draftHash(dUpd),
            dSame.sourceId() to LegadoSubscription.draftHash(dSame),
            dMod.sourceId() to "hand-edited-hash",
            dGone.sourceId() to LegadoSubscription.draftHash(dGone),
            dLocal.sourceId() to LegadoSubscription.draftHash(dLocal),
        )
        val diff = LegadoSubscription.diff(results, installed, localHashes,
            subscriptionId = "sub1")
        val byName = diff.items.associateBy { it.name }
        assertEquals(1, diff.duplicates)
        assertEquals(LegadoSubscription.Kind.NEW, byName["新源"]!!.kind)
        assertEquals(LegadoSubscription.Kind.UPDATE, byName["更新源"]!!.kind)
        assertEquals(LegadoSubscription.Kind.UNCHANGED, byName["未变源"]!!.kind)
        assertEquals(LegadoSubscription.Kind.MODIFIED, byName["手改源"]!!.kind)
        assertEquals(LegadoSubscription.Kind.BLOCKED, byName["阻断源"]!!.kind)
        // 非订阅安装的同 id 本地源：按更新（覆盖）处理，须勾选+试解析
        assertEquals(LegadoSubscription.Kind.UPDATE, byName["本地源"]!!.kind)
        assertEquals(null, byName["本地源"]!!.installed)
        assertEquals(LegadoSubscription.Kind.REMOVED, byName["失效源"]!!.kind)
        // 可勾选的只有新增/更新
        assertTrue(diff.items.filter { it.selectable }
            .all { it.kind == LegadoSubscription.Kind.NEW ||
                it.kind == LegadoSubscription.Kind.UPDATE })
    }

    @Test
    fun blockedNewVersionKeepsInstalled() {
        val d = draft("已装源", "https://a.example.com")
        val diff = LegadoSubscription.diff(
            results = listOf(
                result("已装源", "https://a.example.com", "new", null)),
            installed = listOf(record("https://a.example.com", d, "old")),
            localDraftHashes = mapOf(
                d.sourceId() to LegadoSubscription.draftHash(d)),
            subscriptionId = "sub1")
        val item = diff.items.single()
        assertEquals(LegadoSubscription.Kind.BLOCKED, item.kind)
        assertFalse(item.selectable)
        assertTrue(item.note.contains("保留"))
    }

    @Test
    fun autoUpdateNeverIncludesNew() {
        val dNew = draft("新源", "https://new.example.com")
        val dUpd = draft("更新源", "https://upd.example.com")
        val dLocal = draft("本地源", "https://local.example.com")
        val diff = LegadoSubscription.diff(
            results = listOf(
                result("新源", "https://new.example.com", "h1", dNew),
                result("更新源", "https://upd.example.com", "h2", dUpd),
                result("本地源", "https://local.example.com", "h3", dLocal),
            ),
            installed = listOf(
                record("https://upd.example.com", dUpd, "h2old")),
            localDraftHashes = mapOf(
                dUpd.sourceId() to LegadoSubscription.draftHash(dUpd),
                dLocal.sourceId() to LegadoSubscription.draftHash(dLocal)),
            subscriptionId = "sub1")
        val auto = LegadoSubscription.autoUpdateItems(diff.items)
        // 只含已安装源的更新：新增与覆盖本地源都不进自动更新
        assertEquals(listOf("更新源"), auto.map { it.name })
    }

    @Test
    fun applyableFiltersUnselectedAndUnselectable() {
        val dNew = draft("新源", "https://new.example.com")
        val diff = LegadoSubscription.diff(
            results = listOf(
                result("新源", "https://new.example.com", "h1", dNew),
                result("阻断源", "https://b.example.com", "h2", null),
            ),
            installed = emptyList(), localDraftHashes = emptyMap(),
            subscriptionId = "sub1")
        val allIds = diff.items.map { it.identityKey }.toSet()
        val applyable = LegadoSubscription.applyable(diff.items, allIds)
        assertEquals(listOf("新源"), applyable.map { it.name })
        assertTrue(LegadoSubscription.applyable(diff.items, emptySet())
            .isEmpty())
    }

    @Test
    fun previewHidesAdultInNormalMode() {
        val dAdult = draft("成人源", "https://adult.example.com",
            adult = true)
        val dNormal = draft("普通源", "https://normal.example.com")
        val diff = LegadoSubscription.diff(
            results = listOf(
                result("成人源", "https://adult.example.com", "h1",
                    dAdult, adult = true),
                result("普通源", "https://normal.example.com", "h2",
                    dNormal),
            ),
            installed = emptyList(), localDraftHashes = emptyMap(),
            subscriptionId = "sub1")
        val preview = LegadoSubscription.Preview(
            subscription = LegadoSubscription.Subscription(
                "id", "订阅", "https://example.com/a.json"),
            items = diff.items, duplicates = 0,
            fromCache = false, hashChanged = true)
        assertEquals(listOf("普通源"),
            preview.visibleItems(adultMode = false).map { it.name })
        assertEquals(listOf("普通源"),
            preview.visibleItems(adultMode = null).map { it.name })
        assertEquals(1, preview.hiddenAdultCount(adultMode = false))
        assertEquals(2, preview.visibleItems(adultMode = true).size)
        assertEquals(0, preview.hiddenAdultCount(adultMode = true))
    }

    // ---- 大仓库分片转换 ----

    @Test
    fun convertRepositoryChunksBeyondPasteLimits() {
        // 60 源 > 粘贴上限 50：分片走 convert 应全部转出且带身份材料
        val sources = (1..60).joinToString(",", "[", "]") { i ->
            """
            {"bookSourceName":"源$i","bookSourceUrl":"https://s$i.example.com",
             "exploreUrl":"最新::https://s$i.example.com/list/{{page}}",
             "ruleExplore":{"bookList":"@css:.card",
               "name":"@css:.title a@text","coverUrl":"@css:img@src",
               "bookUrl":"@css:.title a@href"},
             "ruleToc":{"chapterList":"@css:.eps a",
               "chapterName":"@text","chapterUrl":"@css:a@href"},
             "ruleContent":{"content":"@css:video@src"}}
            """.trimIndent()
        }
        val results = LegadoImport.convertRepository(sources)
        assertEquals(60, results.size)
        assertTrue(results.all { it.converted })
        assertTrue(results.all { it.sourceUrl.isNotBlank() })
        assertTrue(results.all { it.contentHash.length == 64 })
        assertEquals(60, results.map {
            LegadoSubscription.identityKey(it.sourceUrl)
        }.distinct().size)
    }
}
