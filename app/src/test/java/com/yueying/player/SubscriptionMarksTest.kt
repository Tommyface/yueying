package com.yueying.player

import com.yueying.player.data.source.SubscriptionMarks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 订阅源手动备注纯逻辑单测（离线）：手动备注优先于自动识别、
 * Park 锁定恒成人、备注序列化往返与损坏回退、key 不透明。
 */
class SubscriptionMarksTest {

    @Test
    fun resolveManualOverridesDetected() {
        // 无备注走自动识别
        assertTrue(SubscriptionMarks.resolveAdult(null, true))
        assertFalse(SubscriptionMarks.resolveAdult(null, false))
        // 手动备注优先（两个方向都压过自动识别）
        assertTrue(SubscriptionMarks.resolveAdult(true, false))
        assertFalse(SubscriptionMarks.resolveAdult(false, true))
    }

    @Test
    fun resolveLockedAdultCannotBeMarkedNormal() {
        // Park 插件仓锁定：备注普通也不能进普通模式
        assertTrue(SubscriptionMarks.resolveAdult(false, false,
            lockedAdult = true))
        assertTrue(SubscriptionMarks.resolveAdult(null, false,
            lockedAdult = true))
    }

    @Test
    fun serializeRoundTripAndCorruptFallback() {
        val marks = mapOf("legado:abc" to true, "tvbox:def" to false)
        assertEquals(marks,
            SubscriptionMarks.parse(SubscriptionMarks.serialize(marks)))
        // 损坏/异型数据按无备注回退，不抛错
        assertEquals(emptyMap<String, Boolean>(),
            SubscriptionMarks.parse("not json"))
        assertEquals(emptyMap<String, Boolean>(),
            SubscriptionMarks.parse("[1,2]"))
        // 未知取值逐条丢弃，合法条目保留
        assertEquals(mapOf("rss:x" to true), SubscriptionMarks.parse(
            """{"rss:x":"adult","rss:y":"maybe"}"""))
    }

    @Test
    fun keysAreOpaqueAndStable() {
        val url = "https://example.com/box.json"
        val key = SubscriptionMarks.tvBoxKey(url)
        assertEquals(key, SubscriptionMarks.tvBoxKey(url))
        assertFalse(key.contains("example.com"))
        assertTrue(key.startsWith("tvbox:"))
        assertEquals("legado:s1", SubscriptionMarks.legadoKey("s1"))
        assertEquals("park:r1", SubscriptionMarks.parkKey("r1"))
    }
}
