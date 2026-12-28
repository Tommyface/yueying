package com.yueying.player

import com.yueying.player.data.net.isIpLiteral
import com.yueying.player.data.net.parseDohAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** DoH JSON 应答解析单测（纯 JVM 离线可跑，不发网络请求）。 */
class DohParseTest {
    @Test
    fun parsesARecordsAndTtl() {
        val body = """{"Status":0,"Answer":[
            {"name":"example.cc.","type":1,"TTL":120,"data":"1.2.3.4"},
            {"name":"example.cc.","type":1,"TTL":60,"data":"5.6.7.8"},
            {"name":"example.cc.","type":28,"TTL":60,"data":"::1"}]}"""
        val a = parseDohAnswer(body, 1)
        assertEquals(0, a.status)
        assertEquals(listOf("1.2.3.4", "5.6.7.8"),
            a.addresses.map { it.hostAddress })
        assertEquals(60L, a.ttlSec)
    }

    @Test
    fun cnameOnlyReturnsTargetForRecursion() {
        val body = """{"Status":0,"Answer":[
            {"name":"www.example.cc.","type":5,"TTL":300,
             "data":"cdn.example.net."}]}"""
        val a = parseDohAnswer(body, 1)
        assertTrue(a.addresses.isEmpty())
        assertEquals("cdn.example.net", a.cname)
    }

    @Test
    fun nxdomainAndGarbageAreEmpty() {
        assertEquals(3, parseDohAnswer("""{"Status":3}""", 1).status)
        assertTrue(parseDohAnswer("not json", 1).addresses.isEmpty())
    }

    @Test
    fun hostnameDataNeverTreatedAsAddress() {
        // data 是域名时丢弃，绝不触发系统 DNS 解析
        val body = """{"Status":0,"Answer":[
            {"name":"x.cc.","type":1,"TTL":60,"data":"evil.example.com"}]}"""
        assertTrue(parseDohAnswer(body, 1).addresses.isEmpty())
    }

    @Test
    fun ipLiteralValidation() {
        assertTrue(isIpLiteral("223.5.5.5"))
        assertTrue(isIpLiteral("2400:3200::1"))
        assertFalse(isIpLiteral("999.1.1.1"))
        assertFalse(isIpLiteral("dns.alidns.com"))
    }
}
