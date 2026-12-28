package com.yueying.player

import com.yueying.player.data.SerialCoalescingWriter
import com.yueying.player.data.source.RulePack
import com.yueying.player.ui.newPasscodeRecord
import com.yueying.player.ui.verifyPasscodeRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 数据保留/损坏恢复审计的纯逻辑回归：口令记录损坏、规则包版本/大小、进度队列。 */
class DataRetentionTest {

    @Test fun passcodeRoundtrip() {
        val record = newPasscodeRecord("1234")
        assertTrue(verifyPasscodeRecord(record, "1234"))
        assertFalse(verifyPasscodeRecord(record, "9999"))
    }

    @Test fun malformedPasscodeRecordFailsClosedWithoutThrowing() {
        // 旧实现盐非 hex 时 unhex 抛 NumberFormatException，点进成人
        // 模式即崩且无法清除口令（清除入口在成人模式内）
        for (bad in listOf(
            "", "v1", "v1:zz:${"a".repeat(64)}", "v1:abc:${"a".repeat(64)}",
            "v1:${"a".repeat(32)}:short", "v2:${"a".repeat(32)}:${"b".repeat(64)}",
            "v1:${"a".repeat(32)}:${"g".repeat(64)}",
        )) {
            assertFalse("record=$bad", verifyPasscodeRecord(bad, "1234"))
        }
    }

    @Test fun rulePackRejectsNonPositiveVersion() {
        try {
            RulePack.parsePack(
                """{"version":0,"rules":{"x":{}},"sha256":"00"}""")
            fail("version 0 应被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("version"))
        }
    }

    @Test fun rulePackRejectsOversize() {
        try {
            RulePack.parsePack("x".repeat(5 * 1024 * 1024 + 1))
            fail("超大规则包应被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("过大"))
        }
    }

    @Test fun progressWriterSurvivesCancellingTask() = runBlocking {
        // 任务抛 CancellationException 后 draining 必须复位，
        // 否则之后所有进度写入静默排队永不落盘
        val writer = SerialCoalescingWriter()
        writer.submit("a") { throw CancellationException("boom") }
        delay(200)
        val latch = CountDownLatch(1)
        writer.submit("b") { latch.countDown() }
        assertTrue("取消后队列应继续执行",
            latch.await(3, TimeUnit.SECONDS))
    }
}
