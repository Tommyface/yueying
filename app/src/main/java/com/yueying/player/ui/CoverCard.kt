package com.yueying.player.ui

/** 封面域名改写/规格解析、骨架屏、海报卡、加密封面解密与 CoverImage（L批自 MainActivity 拆出，行为不变）。 */

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.asDrawable
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.crossfade
// Coil3 3.5 实证（CI）：size/scale/precision/memoryCacheKey/
// diskCacheKey/placeholderMemoryCacheKey 均为 Builder 成员，
// 无需扩展 import；setHeader 已移除，改 httpHeaders(NetworkHeaders)
import com.yueying.player.data.PrivacySettings
import com.yueying.player.domain.model.Item
import com.yueying.player.ui.CoverTier

/**
 * 已失效图片域名 -> 同源站现行 CDN 域名（同路径直达），封面显示/保存统一改写，
 * 已导入列表/收藏/历史里存的旧封面无需重新导入即恢复。
 * d2fj29l82y21f5.cloudfront.net（黄豆短剧 DFA-03 的 m3u 导入封面，1757 张）：
 * 2026-12-27 实测公开 DNS 无 A/AAAA（Google/Cloudflare DoH、CN/US ECS 均 NODATA），
 * 分发已删除，任意路径/请求头均断连，非 Referer/UA/加密问题；同路径在播放 CDN
 * newbofang03c.hzlld56.com（m3u8 分片/key 同域）抽样 11/11 返回 200 明文
 * JPEG/PNG（魔数 FFD8FF/89504E47），带 App 的 Referer+okhttp UA 亦 200。
 * hzlld56 编号域名轮换时更新此表。
 */
internal val DeadImageHosts = mapOf(
    "d2fj29l82y21f5.cloudfront.net" to "newbofang03c.hzlld56.com",
)

internal fun normalizeImageUrl(url: String?): String? {
    if (url == null) return null
    // 协议相对封面（//cdn/...）：Coil/OkHttp 不认无 scheme 地址，
    // 与 downloadImageBytes 同口径补 https（书源/规则源常见形态）
    if (url.startsWith("//")) return "https:$url"
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return url
    val hostStart = schemeEnd + 3
    val hostEnd = url.indexOf('/', hostStart).let { if (it < 0) url.length else it }
    val replacement = DeadImageHosts[url.substring(hostStart, hostEnd).lowercase()]
        ?: return url
    return url.substring(0, hostStart) + replacement + url.substring(hostEnd)
}

/** TVBox 封面约定：url@Referer=..@User-Agent=.. 拆为请求头（借 CatClawVideo parseCoverSpec）。 */
internal fun parseCoverSpec(raw: String?): Triple<String?, String?, String?> {
    if (raw == null || !raw.contains("@")) return Triple(normalizeImageUrl(raw), null, null)
    val parts = raw.split("@"); var referer: String? = null; var ua: String? = null
    for (part in parts.drop(1)) {
        when {
            part.startsWith("Referer=", true) -> referer = part.substringAfter("=")
            part.startsWith("User-Agent=", true) -> ua = part.substringAfter("=")
            part.startsWith("Cookie=", true) -> {}
            else -> return Triple(normalizeImageUrl(raw), null, null) // 非约定后缀，原样返回防误伤
        }
    }
    return Triple(normalizeImageUrl(parts[0]), referer, ua)
}

/**
 * Referer 的 host（小写、去端口/userinfo/路径）：封面缓存键只保留
 * host，不再塞 Referer/UA 全文（阶段0 封面感知）。同一封面 URL 在
 * 不同页面/分类下 Referer 路径不同、UA 规格不同，旧键会重复下载
 * 同一张图且内存/磁盘各存多份；收敛后跨页面直接命中。
 * 串图评估：同 URL 同 refererHost、仅路径/UA 不同而返回不同图的
 * 站点极罕见（防盗链通常按 host 放行/拦截，UA 差异至多影响格式）；
 * 不同 host 的 Referer 仍分键，防盗链占位图不串到正图。加密封面
 * 由 URL 域名决定解密规则，与 Referer/UA 无关，不受影响。
 * 请求头本身不变，仍发完整 Referer/UA。
 */
internal fun refererHost(referer: String?): String {
    val r = referer?.trim().orEmpty()
    if (r.isEmpty()) return ""
    val authority = r.substringAfter("://", r).removePrefix("//")
        .substringBefore('/').substringBefore('?').substringBefore('#')
    val hostPort = authority.substringAfterLast('@')
    val host = if (hostPort.startsWith("[")) {
        hostPort.substringBefore(']').removePrefix("[")
    } else {
        hostPort.substringBefore(':')
    }
    return host.lowercase()
}

/** 封面缓存键基底：url + refererHost（内存键再拼解码档位，见 CoverImage）。 */
internal fun coverCacheKey(url: String?, referer: String?): String =
    "${url ?: ""}|${refererHost(referer)}"



/**
 * 封面图：荔枝图床为 AES-128-CBC 加密图（密钥为站点公开配置），
 * 需下载解密后交给 Coil；其余源直连。
 */
@Composable
internal fun SkeletonGrid() {
    // getValue 委托
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "sk")
    val alpha by transition.animateFloat(0.35f, 0.8f,
        androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(700),
            androidx.compose.animation.core.RepeatMode.Reverse), label = "ska")
    LazyVerticalGrid(columns = GridCells.Adaptive(104.dp) /* 大屏增列，手机仍 3 列（批次B） */,
        contentPadding = PaddingValues(top = 8.dp, bottom = 84.dp),
        horizontalArrangement = Arrangement.spacedBy(YueCard.GRID_H_SPACING),
        verticalArrangement = Arrangement.spacedBy(YueCard.GRID_V_SPACING)) {
        items(9) {
            Column {
                Box(Modifier.fillMaxWidth().aspectRatio(YueCard.COVER_ASPECT).alpha(alpha)
                    .clip(RoundedCornerShape(YueCard.COVER_RADIUS))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)))
                Box(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth(0.8f).height(YueCard.TITLE_HEIGHT).alpha(alpha)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)))
                Box(Modifier.height(3.dp))
                Box(Modifier.fillMaxWidth(0.4f).height(YueCard.SUBTITLE_HEIGHT).alpha(alpha)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)))
            }
        }
    }
}

@Composable
internal fun CoverBadge(text: String, modifier: Modifier = Modifier) {
    Text(text, color = Color.White, fontSize = 10.sp,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = modifier.clip(RoundedCornerShape(999.dp))
            .background(Color.Black.copy(alpha = 0.42f))
            .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp))
}

/**
 * 海报卡全站共用（P2-46）：发现/搜索本源/内置源横卡同一数值——
 * 封面比 0.75、标题高 36、副标题在标题下一行（固定高对齐，不再封面角标）。
 */
@Composable
internal fun PosterCard(item: Item, referer: String, articleBadge: Boolean = false,
    compact: Boolean = false, sourceCount: Int = 1,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.clickable { onClick() }) {
        Box {
            CoverImage(item.coverUrl, item.title, referer,
                Modifier.fillMaxWidth().aspectRatio(YueCard.COVER_ASPECT)
                    .clip(RoundedCornerShape(YueCard.COVER_RADIUS)),
                tier = CoverTier.POSTER)
            if (articleBadge) CoverBadge("图文",
                Modifier.align(Alignment.TopStart).padding(8.dp))
            // works 多源徽标（阶段3）：同作品在本地库有多个源
            if (sourceCount > 1) CoverBadge("${sourceCount}源",
                Modifier.align(Alignment.TopEnd).padding(8.dp))
        }
        // compact（设计稿 14 屏分组横滑卡）：标题单行、无副标题，卡宽 86dp
        Box(Modifier.height(8.dp))
        Text(item.title, maxLines = if (compact) 1 else 2,
            minLines = if (compact) 1 else 2,
            overflow = TextOverflow.Ellipsis,
            fontSize = 13.sp, lineHeight = 18.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            modifier = Modifier.fillMaxWidth()
                .height(if (compact) 18.dp else YueCard.TITLE_HEIGHT))
        if (!compact) {
            Box(Modifier.height(3.dp))
            Text(item.subtitle?.takeIf { it.isNotBlank() } ?: "",
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontSize = 12.sp, lineHeight = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().height(YueCard.SUBTITLE_HEIGHT))
        }
    }
}

/** 加密图判定：名单收口 CoverCrypto（M 批 #18），此处保留旧名供调用方。 */
internal fun isEncryptedImageUrl(url: String): Boolean =
    CoverCrypto.isEncrypted(url)

/** 解密图片字节：实现收口 CoverCrypto（M 批 #18）。 */
internal fun decryptImageBytes(url: String, raw0: ByteArray): ByteArray =
    CoverCrypto.decrypt(url, raw0)

internal const val IMAGE_MAX_BYTES = CoverLoader.MAX_IMAGE_BYTES
internal const val IMAGE_UA = CoverLoader.UA

/**
 * 统一图片下载（保存图片/图文）：走 CoverLoader 共享 OkHttp 栈
 * （连接池与源请求共用、解密拦截器处理加密图、限并发、20MB 上限），
 * 不再 HttpURLConnection + 字节 LRU 双占（M 批 #18）。
 */
internal suspend fun downloadImageBytes(rawUrl: String, referer: String): ByteArray {
    val (parsedUrl, coverReferer, coverUa) = parseCoverSpec(rawUrl)
    val url = parsedUrl?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw IllegalStateException("图片地址为空")
    val absoluteUrl = when {
        url.startsWith("http://", true) || url.startsWith("https://", true) -> url
        url.startsWith("//") -> "https:$url"
        referer.startsWith("http://", true) || referer.startsWith("https://", true) ->
            referer.trimEnd('/') + "/" + url.trimStart('/')
        else -> throw IllegalStateException("图片地址无效：$url")
    }
    return CoverLoader.fetchBytes(absoluteUrl, coverReferer ?: referer, coverUa)
}

@Composable
internal fun CoverImage(
    rawUrl: String?,
    title: String,
    referer: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    onIntrinsicAspect: ((Float) -> Unit)? = null,
    // 解码尺寸档位收敛（P2-28）：固定档位解码，跨布局复用 Coil 缓存
    tier: CoverTier = CoverTier.POSTER,
) {
    val (url, coverReferer, coverUa) = parseCoverSpec(rawUrl)
    val context = androidx.compose.ui.platform.LocalContext.current
    // 封面模糊（M 批 #10）：API 31+ 真模糊，低版本暗色遮罩兜底
    val blur = PrivacySettings.blurCovers
    Box(modifier) {
        // 占位底色：加载中/失败不白闪
        Box(Modifier.matchParentSize()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)))
        // 缓存键只含 url+refererHost（阶段0）：Referer 路径/UA 全文
        // 不再入键，同图跨页面/分类复用同一内存/磁盘条目（见 refererHost）
        val effectiveReferer = coverReferer ?: referer
        val diskKey = coverCacheKey(url, effectiveReferer)
        val memoryKey = "$diskKey|${tier.name}"
        AsyncImage(
            // 统一 ImageLoader（M 批 #18）：共享连接池、解密拦截器、
            // 内存/磁盘上限明示
            imageLoader = CoverLoader.get(context),
            model = coil3.request.ImageRequest.Builder(context)
                .data(url)
                .size(tier.widthPx, tier.heightPx)
                .scale(if (tier.fit) coil3.size.Scale.FIT
                    else coil3.size.Scale.FILL)
                .precision(coil3.size.Precision.INEXACT)
                .httpHeaders(NetworkHeaders.Builder()
                    .set("Referer", effectiveReferer)
                // 必须显式给浏览器 UA：不给时 OkHttp 默认 okhttp/x，
                // 部分封面 CDN 按 UA 拦截（LissAV imgcdn10.vcwinford.cc
                // 2026-12-28 实测 okhttp UA 403、Chrome/Java UA 200，
                // 与 Referer 无关；自测用 Java UA 直读能过、真机 Coil
                // 无封面即此因）。与 downloadImageBytes 默认 UA 对齐，
                // 封面规格自带 UA 时仍以规格为准。
                    .set("User-Agent", coverUa ?: IMAGE_UA).build())
                .memoryCacheKey(memoryKey)
                .diskCacheKey(diskKey)
                // 内存命中时直接以缓存图作占位，滚动回屏/切分类不闪占位色块；
                // 未命中回落下方 placeholder（与底色同色，同样不闪）
                .placeholderMemoryCacheKey(memoryKey)
                // 关 crossfade（阶段0）：列表滚动中每图淡入既费帧又显闪烁，
                // 磁盘/内存命中更不该淡入；网络加载完成直接上图
                .crossfade(false).build(),
            contentDescription = title,
            contentScale = contentScale,
            onSuccess = { state ->
                // Coil3：成功结果为 coil3.Image，asDrawable 转 Drawable
                val d = state.result.image.asDrawable(context.resources)
                if (d.intrinsicWidth > 0 && d.intrinsicHeight > 0)
                    onIntrinsicAspect?.invoke(
                        d.intrinsicWidth.toFloat() / d.intrinsicHeight)
            },
            placeholder = androidx.compose.ui.graphics.painter.ColorPainter(
                MaterialTheme.colorScheme.surfaceVariant),
            error = androidx.compose.ui.graphics.painter.ColorPainter(
                MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.matchParentSize().then(
                if (blur && android.os.Build.VERSION.SDK_INT >= 31)
                    Modifier.blur(18.dp) else Modifier),
        )
        if (blur && android.os.Build.VERSION.SDK_INT < 31) {
            Box(Modifier.matchParentSize()
                .background(Color.Black.copy(alpha = 0.55f)))
        }
    }
}
