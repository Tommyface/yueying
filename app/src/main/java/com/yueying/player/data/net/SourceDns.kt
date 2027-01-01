package com.yueying.player.data.net

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * 全 App 唯一 DNS 入口（批次H）：`Http.client.dns(SourceDns)`。
 *
 * 三条策略，按优先级：
 * 1. **手动开启 DoH**（设置页开关）：整机全走 DoH，失败回退系统 DNS（[DohDns] 原语义）；
 * 2. **默认（开关关）**：先问系统 DNS；返回里**没有任何污染特征**就直接用——
 *    不引入 DoH 的额外延迟与解析差异（真机实测：DoH 全开时 CK/小鸡等源反而
 *    从"通过"变成失败，所以不做无条件默认开启）；
 * 3. **命中污染特征**（见 [PoisonIp]：Meta/Twitter 网段、Teredo、回环）：
 *    丢弃污染地址、按需用 DoH 复查该域名，优先用 DoH 的可信结果；
 *    DoH 也拿不到可信地址时，把污染地址全丢掉 → 抛 UnknownHostException
 *    让适配器走镜像轮换，而不是去连一个必然超时的假 IP。
 *
 * 为什么不"永远先 DoH"：每条新域名的解析会多一次 2.5s 上限的往返，而 39 源
 * 诊断/全源搜索是并发打满的，纯增延迟；且国内 DoH 端点本身会对部分域名返
 * 回过滤结果。只在有污染证据时付这个成本。
 */
internal object SourceDns : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        if (DohSettings.enabled) return DohDns.lookup(hostname)

        val system = Dns.SYSTEM.lookup(hostname)
        if (system.isEmpty()) throw UnknownHostException(hostname)
        if (system.none { PoisonIp.isPoison(it) }) return system

        val clean = PoisonIp.clean(system)
        val doh = runCatching { DohDns.remoteLookup(hostname) }
            .getOrNull().orEmpty().let { PoisonIp.clean(it) }
        val chosen = doh.ifEmpty { clean }
        if (chosen.isEmpty()) throw UnknownHostException(hostname)
        return chosen
    }
}
