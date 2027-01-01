package com.yueying.player.data.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * DNS 污染地址识别（批次H，真机取证后的自动兜底）。
 *
 * 2027-01 真机取证（Redmi K20 Pro / WiFi 192.168.5.x / 无 VPN、无 tun 网卡）：
 * 成人模式下 17/39 源诊断失败，其中一大批不是站点挂了，而是**运营商 DNS
 * 被投毒**——域名被解析到境外大厂网段或回环地址，连上去必然超时/被 RST：
 *
 * | 域名 | 系统 DNS 返回 | 实际（DoH 复查） |
 * |---|---|---|
 * | huangguo.video | 168.143.162.42 / 2a03:2880:f129:83:… | 118.193.240.37 |
 * | aihuangdou.com | 202.160.129.164 / 2a03:2880:f134:83:… | 156.233.67.243 |
 * | madou.club | 104.244.46.17 / 2001::c760:3a0f | — |
 * | wbkovoow.cc | 199.59.149.205 / 2001::68f4:2be4 | — |
 * | 91dj1.com | ::1（回环！） | 103.41.185.245 等 |
 *
 * 这些返回值的共同特征：Meta/Twitter 自有网段、Teredo 前缀 `2001::/32`、
 * 回环/未指定地址。正常采集站不会落在这些网段，所以判为污染很安全。
 *
 * 注意区分：**这不是"能访问"的意思**。改走 DoH 拿到真 IP 后，被墙的站点仍会
 * 在 TLS 握手阶段被 RST（真机实测：花魁短剧 从"请求超时"变成 "SSL handshake
 * aborted / Connection reset"，因为真 IP 通了但 SNI 被阻断）。DNS 污染只能靠
 * 本类修掉；SNI 阻断只能靠代理/VPN，App 内无解。
 */
internal object PoisonIp {

    /** v4 污染网段（前缀, 掩码位数）：Meta / Twitter / 常见投毒落点。 */
    private val v4Prefixes = listOf(
        "31.13.64.0" to 18,    // Facebook
        "66.220.144.0" to 20,  // Facebook
        "69.63.176.0" to 20,   // Facebook
        "69.171.224.0" to 19,  // Facebook
        "74.119.76.0" to 22,   // Facebook
        "157.240.0.0" to 16,   // Facebook
        "173.252.64.0" to 18,  // Facebook
        "179.60.192.0" to 22,  // Facebook
        "185.60.216.0" to 22,  // Facebook
        "204.15.20.0" to 22,   // Facebook
        "168.143.0.0" to 16,   // 实测落点（huangguo.video 被投毒到这里）
        "104.244.40.0" to 21,  // Twitter
        "199.59.148.0" to 22,  // Twitter
        "202.160.128.0" to 19, // Twitter
        "8.7.198.0" to 24,     // Twitter
        "12.127.0.0" to 16,    // 常见投毒落点
        "37.61.54.0" to 24,    // 常见投毒落点
        "59.24.3.0" to 24,     // 常见投毒落点
        "46.82.174.0" to 24,   // 常见投毒落点
        "78.16.49.0" to 24,    // 常见投毒落点
    ).map { (ip, bits) -> ipv4ToLong(ip) to bits }

    /** v6 污染前缀：Meta 自有段 + Teredo（GFW 投毒最常用）。 */
    private val v6PrefixHex = listOf(
        "2a032880" to 32,   // Facebook 2a03:2880::/32
        "2001" to 32,       // 2001::/32 Teredo（实测落点 2001::68f4:2be4）
    )

    /** 该地址是否是污染特征（回环 / 未指定 / Meta / Twitter / Teredo）。 */
    fun isPoison(addr: InetAddress): Boolean = when (addr) {
        is Inet4Address -> {
            val v = ipv4ToLong(addr.hostAddress ?: return false)
            v == 0L || (v ushr 24) == 127L || v4Prefixes.any { (net, bits) ->
                bits == 0 || (v ushr (32 - bits)) == (net ushr (32 - bits))
            }
        }
        is Inet6Address -> {
            val bytes = addr.address
            if (bytes.size != 16) return false
            // ::1 / :: / 链路本地 fe80::/10 / 唯一本地 fc00::/7 不算污染（后者是内网）
            val loop = bytes.dropLast(1).all { it == 0.toByte() } && bytes[15] == 1.toByte()
            val any = bytes.all { it == 0.toByte() }
            if (loop || any) return true
            val hex = bytes.take(4).joinToString("") { "%02x".format(it) }
            v6PrefixHex.any { (p, bits) ->
                hex.startsWith(p.take(bits / 4)) || hex.take(bits / 4) == p.take(bits / 4)
            }
        }
        else -> false
    }

    /** 挑掉污染地址；全是污染时返回空表（调用方据此走 DoH 或判网络失败）。 */
    fun clean(addresses: List<InetAddress>): List<InetAddress> =
        addresses.filterNot { isPoison(it) }

    private fun ipv4ToLong(ip: String): Long {
        val p = ip.split('.')
        if (p.size != 4) return 0L
        var v = 0L
        for (s in p) v = (v shl 8) or (s.toLongOrNull() ?: return 0L)
        return v
    }
}
