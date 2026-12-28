package com.yueying.player.ui

/**
 * 封面解码尺寸档位收敛（P2-28）：所有封面只按固定档位解码，
 * 不再随布局像素（网格列宽/横滑卡宽/旋转/不同密度）逐次变化。
 *
 * 收益：同一封面在发现网格、搜索横滑、收藏行之间复用同一
 * Coil 内存缓存条目（缓存键含请求尺寸），滚动回收不重解码；
 * 解码上限封顶，大图不再按原图尺寸进内存。
 *
 * 档位按密度 3x 常见布局定：网格卡约 110dp 宽、横滑卡 86dp、
 * 行卡 50x66dp、详情舞台全宽 190dp 高、图文全宽、图库全屏。
 * fit=true 保持原图比例（图文/图库靠 intrinsic 比例排版，
 * 不能 FILL 裁切）；fit=false 对应 ContentScale.Crop 场景，
 * 解码即填满档位框，绘制不再放大糊图。
 */
enum class CoverTier(val widthPx: Int, val heightPx: Int, val fit: Boolean) {
    /** 收藏/历史行卡 50x66dp。 */
    ROW(192, 256, false),
    /** 海报卡（发现网格/搜索横滑共用同一档，跨页复用缓存）。 */
    POSTER(360, 480, false),
    /** 详情舞台/图文视频海报：全宽约 16:9。 */
    HERO(1080, 608, false),
    /** 图文正文图：全宽、比例可变，FIT 保比例且封顶高图。 */
    ARTICLE(1080, 1620, true),
    /** 图库全屏：FIT，缩放 2.5x 时接受适度放大换内存上限。 */
    FULL(1440, 2560, true),
}
