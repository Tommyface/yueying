package com.yueying.player.ui

/** 卡片数值/主题色板/液态玻璃材质与 Mine 行、Chip、玻璃输入框等共用 UI 叶子（L批自 MainActivity 拆出，行为不变）。ThemeMode 枚举保留在根包 MainActivity.kt，保全限定名不变。 */

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext

/**
 * 安全区 padding（状态栏/导航栏/挖孔，不含 IME）：键盘避让只靠
 * manifest 的 adjustResize 缩小窗口这一条路。safeDrawingPadding
 * 含 ime，窗口已被 adjustResize 缩小后再叠 ime padding 会把内容
 * 再顶高一个键盘高度，输入框与输入法之间出现大片空白（真机实测）。
 * 故全站禁用 safeDrawing/imePadding，inset 只算一次。
 */
internal @Composable
fun Modifier.yueSafePadding(): Modifier =
    windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))

/** 卡片设计数值全站共用（P2-46，对照设计稿）：封面比 0.75、标题高 36、
 *  网格间距横 9/纵 11、副标题在标题下一行；收藏/历史行卡同尺寸同圆角。 */
internal object YueCard {
    const val COVER_ASPECT = 0.75f
    val TITLE_HEIGHT = 36.dp
    val SUBTITLE_HEIGHT = 15.dp
    val GRID_H_SPACING = 9.dp
    val GRID_V_SPACING = 11.dp
    val COVER_RADIUS = 16.dp
    val ROW_RADIUS = 20.dp
    val ROW_COVER_W = 50.dp
    val ROW_COVER_H = 66.dp
    val ROW_COVER_RADIUS = 12.dp
}


internal val YueDarkColors = darkColorScheme(
    primary = Color(0xFFE8B34B), onPrimary = Color(0xFF1A1405),
    secondary = Color(0xFF8B93B8), tertiary = Color(0xFF5EC8A5),
    error = Color(0xFFFF6B6B),
    background = Color(0xFF0B0C10), onBackground = Color(0xFFEDEEF2),
    surface = Color(0xFF171922), onSurface = Color(0xFFEDEEF2),
    surfaceVariant = Color(0xFF1F2230), onSurfaceVariant = Color(0xFF9BA1B5),
    outline = Color(0xFF2A2E3F),
)
internal val YueLightColors = lightColorScheme(
    // primary 加深至对背景 5.19:1、白字压底 5.70:1（P2-47，原 #A8740F 仅 3.70/4.06）
    primary = Color(0xFF8A5E08), onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF5A5F73), tertiary = Color(0xFF1E7A5C),
    error = Color(0xFFC62828),
    background = Color(0xFFF4F4F7), onBackground = Color(0xFF191B24),
    surface = Color(0xFFF4F4F7), onSurface = Color(0xFF191B24),
    surfaceVariant = Color(0xFFECECF2), onSurfaceVariant = Color(0xFF5A5F73),
    outline = Color(0xFFD8DAE4),
)


/**
 * 液态玻璃材质：半透明面 + 高光描边（假玻璃，默认全站）。
 *
 * 批次E 真模糊：[backdrop]=true 的静态面（顶栏/底栏/抽屉）在
 * API 37.2+（反射确认 RenderNode.setBackdropRenderEffect 存在）、
 * 非低端机、非省电模式时走真 backdrop blur——RenderNode 记录
 * tint/描边并挂 createBlurEffect 的 backdrop effect，绘制时
 * nativeCanvas.drawRenderNode，内容本身不糊。任一条件不满足或
 * 反射/绘制失败，一律回落假玻璃，绝不崩溃。列表行卡/刷剧流
 * 不传 backdrop，防滚动掉帧。门禁见 BackdropGate。
 */
@Composable
internal fun Modifier.glassSurface(shape: RoundedCornerShape = RoundedCornerShape(22.dp),
    container: Color? = null, borderColor: Color? = null,
    backdrop: Boolean = false): Modifier {
    val scheme = MaterialTheme.colorScheme
    val light = scheme.background.luminance() > 0.5f
    // 设计稿玻璃无白底：深色白 8% 透光面 + 白 14% 高光描边；浅色暖白 32%
    // 半透明（透出背景渐变，不再 55% 近实白）；胶囊/抽屉传专用深色材质色
    val tint = container ?: if (light) Color(0xFFFBF8F1).copy(alpha = 0.32f)
        else Color.White.copy(alpha = 0.08f)
    val stroke = borderColor ?: if (light) scheme.outline.copy(alpha = 0.4f)
        else Color.White.copy(alpha = 0.14f)
    val context = LocalContext.current
    val useBackdrop = backdrop && BackdropGate.runtimeEnabled(context)
    val node = remember(useBackdrop) {
        if (useBackdrop) runCatching {
            android.graphics.RenderNode("yueGlassBackdrop")
        }.getOrNull() else null
    }
    if (node == null) {
        return this.clip(shape).background(tint, shape)
            .border(1.dp, stroke, shape)
    }
    return this.clip(shape).drawWithContent {
        val w = size.width.toInt().coerceAtLeast(1)
        val h = size.height.toInt().coerceAtLeast(1)
        val radius = shape.topStart.toPx(size, this)
        val drawn = runCatching {
            node.setPosition(0, 0, w, h)
            val canvas = node.beginRecording(w, h)
            try {
                val paint = android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG)
                paint.color = tint.toArgb()
                canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(),
                    radius, radius, paint)
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = 1.dp.toPx()
                paint.color = stroke.toArgb()
                val inset = paint.strokeWidth / 2f
                canvas.drawRoundRect(inset, inset, w - inset, h - inset,
                    radius, radius, paint)
            } finally {
                node.endRecording()
            }
            // 反射挂 backdrop blur（compileSdk 36 无此 API，禁止直引）；
            // 失败抛异常走下方假玻璃兜底绘制
            val effect = android.graphics.RenderEffect.createBlurEffect(
                24f, 24f, android.graphics.Shader.TileMode.CLAMP)
            node.javaClass.getMethod("setBackdropRenderEffect",
                android.graphics.RenderEffect::class.java)
                .invoke(node, effect)
            drawContext.canvas.nativeCanvas.drawRenderNode(node)
            true
        }.getOrDefault(false)
        if (!drawn) {
            // 回落假玻璃：同 tint/描边直接画，不留空白面
            drawRoundRect(tint, cornerRadius = CornerRadius(radius, radius))
            drawRoundRect(stroke, cornerRadius = CornerRadius(radius, radius),
                style = Stroke(1.dp.toPx()))
        }
        drawContent()
    }
}

/**
 * Compose 1.13 progressive blur（工具链补齐）：内容上部清晰、
 * 向底部渐糊（封面占位/hero 用，糊自身像素不糊背景）。
 * 门禁 BackdropGate.progressiveEnabled（API 33+/非低端/非省电），
 * 不满足原样返回，视觉回落现有渐变遮罩。
 */
@Composable
internal fun Modifier.progressiveBlurBottom(): Modifier {
    val context = androidx.compose.ui.platform.LocalContext.current
    if (!BackdropGate.runtimeProgressiveEnabled(context)) return this
    return this.blur {
        blurRadiusSpec =
            androidx.compose.ui.graphics.blur.BlurRadiusSpec.verticalGradient(
                stops = listOf(
                    androidx.compose.ui.graphics.blur.BlurStop(0f, 0.dp),
                    androidx.compose.ui.graphics.blur.BlurStop(0.55f, 0.dp),
                    androidx.compose.ui.graphics.blur.BlurStop(1f, 24.dp),
                ))
    }
}

/**
 * Compose 1.13 Dialog 窗口模糊属性：门禁通过时 blurBehind +
 * backgroundBlur + 圆角 windowShape，scrim 减淡；不满足返回
 * 默认属性（现有外观不变）。Popup 同口径见 [yuePopupProperties]。
 */
@Composable
internal fun yueDialogProperties(
    usePlatformDefaultWidth: Boolean = true,
): androidx.compose.ui.window.DialogProperties {
    val context = androidx.compose.ui.platform.LocalContext.current
    val blur = BackdropGate.runtimeWindowBlurEnabled(context)
    return androidx.compose.ui.window.DialogProperties(
        usePlatformDefaultWidth = usePlatformDefaultWidth,
        blurBehindRadius = if (blur) 24.dp else 0.dp,
        backgroundBlurRadius = if (blur) 24.dp else 0.dp,
        scrimAlpha = if (blur) 0.25f else 0.32f,
        windowShape = RoundedCornerShape(20.dp),
    )
}

@Composable
internal fun yuePopupProperties(
): androidx.compose.ui.window.PopupProperties {
    val context = androidx.compose.ui.platform.LocalContext.current
    val blur = BackdropGate.runtimeWindowBlurEnabled(context)
    return androidx.compose.ui.window.PopupProperties(
        blurBehindRadius = if (blur) 24.dp else 0.dp,
        scrimAlpha = if (blur) 0.25f else 0.32f,
    )
}

/**
 * 设计稿 .srow 行卡（订阅/规则/添加源/诊断/主题/模式切换共用）：
 * 圆角 16、内边距 12/14、半透明玻璃底 + 细描边，选中态金边金底，
 * 右侧 small 为灰色小字。禁止裸 Text 行与实白底。
 */
@Composable
internal fun MineInfoRow(title: String, subtitle: String? = null,
    detail: String? = null, selected: Boolean = false,
    modifier: Modifier = Modifier, subtitleMaxLines: Int = 2,
    onClick: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp)
            .then(if (selected) Modifier.clip(RoundedCornerShape(16.dp))
                .background(scheme.primary.copy(alpha = 0.13f))
                .border(1.dp, scheme.primary.copy(alpha = 0.65f),
                    RoundedCornerShape(16.dp))
            else Modifier.glassSurface(RoundedCornerShape(16.dp)))
            .then(if (onClick != null) Modifier.clickable { onClick() }
                else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            subtitle?.let {
                Text(it, fontSize = 12.sp, maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp))
            }
        }
        detail?.let {
            Text(it, fontSize = 12.sp, maxLines = 1,
                color = if (selected) scheme.primary
                    else scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 10.dp))
        }
    }
}

/** 设计稿 .btn.gold：金胶囊主按钮（表单行内/整宽共用）。 */
@Composable
internal fun MineGoldPill(text: String, enabled: Boolean = true,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor =
                MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
            disabledContentColor =
                MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.7f)),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)) {
        Text(text, fontSize = 14.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
    }
}

/** 设计稿 .btn：玻璃胶囊次按钮，透明底 + 细描边，无白底。 */
@Composable
internal fun MineGlassPill(text: String, enabled: Boolean = true,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp,
            MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)) {
        Text(text, fontSize = 14.sp)
    }
}

/** 设计稿 .grp：分组小标题（12sp 灰，上下留白）。 */
@Composable
internal fun MineGroupLabel(text: String) {
    Text(text, fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 14.dp, bottom = 8.dp)
            .padding(horizontal = 2.dp))
}

internal fun androidx.compose.ui.graphics.Color.luminance(): Float =
    0.2126f * red + 0.7152f * green + 0.0722f * blue


/** 页面背景：深空/暖白渐变，延伸到状态栏之下与系统栏融合。 */
@Composable
internal fun Modifier.yueBackground(): Modifier {
    val dark = MaterialTheme.colorScheme.background.luminance() <= 0.5f
    return this.background(Brush.linearGradient(
        if (dark) listOf(Color(0xFF191B26), Color(0xFF0E0F14), Color(0xFF1C1710))
        else listOf(Color(0xFFF6F3EC), Color(0xFFF1EFE9), Color(0xFFECE9E1)))) // 浅色去纯白起头（P2-47）
}

/** 胶囊 chip：选中影院金填充，未选半透明玻璃。
 *  disabled 态颜色与 enabled 完全一致：加载更多等场景切换 enabled 时
 *  文字/底色/边框不做颜色动画（曾致分类行文字变白闪动）。material3
 *  1.3.1 无 disabledSelectedLabelColor，disabled 时 label 一律取
 *  disabledLabelColor，故按 selected 分别给 onPrimary/onSurface。 */
@Composable
internal fun YueChip(selected: Boolean, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true,
    label: @Composable () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, modifier = modifier, enabled = enabled,
        shape = RoundedCornerShape(999.dp),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = Color.Transparent,
            disabledLabelColor = if (selected)
                MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurface,
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            disabledSelectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary),
        border = FilterChipDefaults.filterChipBorder(
            enabled = enabled, selected = selected,
            borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
            selectedBorderColor = Color.Transparent,
            disabledBorderColor =
                MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
            disabledSelectedBorderColor = Color.Transparent),
        label = label)
}

/** 胶囊玻璃输入框：搜索与表单统一形态。 */
@Composable
internal fun GlassTextField(value: String, onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier, label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null, singleLine: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    imeAction: ImeAction = ImeAction.Default,
    onImeAction: (() -> Unit)? = null) {
    OutlinedTextField(value, onValueChange, modifier = modifier,
        label = label, placeholder = placeholder, singleLine = singleLine,
        visualTransformation = visualTransformation,
        // 键盘动作键（P3-1）：搜索框设 ImeAction.Search 并绑定执行
        keyboardOptions = KeyboardOptions(imeAction = imeAction),
        keyboardActions = KeyboardActions(
            onSearch = { onImeAction?.invoke() },
            onDone = { onImeAction?.invoke() },
            onGo = { onImeAction?.invoke() }),
        shape = RoundedCornerShape(999.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)))
}

/**
 * 覆盖层触摸拦截（P1-26）：详情/播放覆盖在常驻 Home 之上，空白区点击在此
 * 吞掉，不穿透误触首页条目。必须用 clickable 而非 pointerInput 全消费：
 * 后者在 Main pass 吞掉全部 position change，子级 verticalScroll/LazyColumn
 * 的拖动被吃掉，详情/诊断/订阅/规则/添加源/目录等页全部无法上下滑动。
 * clickable 的 tap 检测在拖动超阈值时自动取消，滚动/子控件点击不受影响。
 */
internal fun Modifier.consumeAllTouches(): Modifier = this.clickable(
    interactionSource = androidx.compose.foundation.interaction
        .MutableInteractionSource(),
    indication = null, role = null) {}

