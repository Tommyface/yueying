# 低版本 Android 兼容：别直引高 API 类（批次F，v5.8.2）

真机基线与结论，写在这里免得再踩：**新版 API 的类只要出现在方法体里，
`if (Build.VERSION.SDK_INT >= X)` 挡不住 `NoClassDefFoundError`。**

## 故障现场（Redmi K20 Pro / Android 9 / SDK 28，v5.8.1 release + debug 都崩）

```
FATAL EXCEPTION: main
java.lang.NoClassDefFoundError: Failed resolution of: Landroid/graphics/RenderNode;
    at com.yueying.player.ui.YueThemeKt.glassSurface-3tXnx4A(YueTheme.kt:130)
    at com.yueying.player.ui.HomeShellKt.HomeTopBar(HomeShell.kt:120)
    at com.yueying.player.ui.HomeScreenKt.HomeScreen(HomeScreen.kt:1487)
Caused by: java.lang.ClassNotFoundException: Didn't find class "android.graphics.RenderNode"
```

崩溃点原代码：

```kotlin
val node = remember(useBackdrop) {
    if (useBackdrop) runCatching {          // ← 分支在 API 28 不会进
        android.graphics.RenderNode("yueGlassBackdrop")
    }.getOrNull() else null
}
```

门禁算得没错（`runtimeEnabled` 要求 `SDK_INT >= 37`），`runCatching` 也包着，
**照样崩**。原因：

1. `android.graphics.RenderNode` 是 **API 29** 的类，`RenderEffect` 是 **API 31**；
2. Android 9 及更早的 ART 在**方法校验阶段**会解析方法体/局部变量类型引用到的
   类，解析失败直接抛 `NoClassDefFoundError`；
3. 这一步发生在**任何指令执行之前**，所以 `if (SDK_INT >= X)` 的分支判断、
   `runCatching` 的 try/catch 都不在作用范围内。Android 10+ 的 verifier 放松了
   这个行为，所以高版本机子上一切正常，只在老机子上开机首帧就炸。

## 隔离写法（本项目约定）

高 API 类必须关进独立类，且**不进入调用方的类型签名**：

```kotlin
// 1) 独立类，标注 @RequiresApi，低版本永不加载
@RequiresApi(29)
internal object BackdropBlur29 {
    fun newNode(): Any? = runCatching { RenderNode("yueGlassBackdrop") }.getOrNull()
    fun draw(node: Any?, canvas: Canvas, /* …基本类型… */): Boolean { /* … */ }
}

// 2) 调用方只拿 Any?，用 SDK 判断决定要不要碰它
val node: Any? = remember(useBackdrop) {
    if (useBackdrop) BackdropBlur29.newNode() else null
}
```

三条硬规矩：

- 独立类的**对外签名只用 `Any` / 基本类型**，绝不把 `RenderNode`、
  `WindowInsetsController` 这类高 API 类型写进参数或返回值——否则调用方
  的方法校验又被牵连，前功尽弃；
- 探测“某个方法在不在”一律 `Class.forName("android.graphics.RenderNode")`
  按**字符串**反射，不 `import` 目标类（见 `BackdropGate.hasBackdropApi`）；
- 同一文件里再往下锁一层（如 `RenderEffect` 只在 `SDK_INT >= 31` 的方法里用），
  让 29/30 校验不到更晚的类。

## 现有实现

| 类 | 覆盖 API | 用途 |
|---|---|---|
| `ui/BackdropBlur29.kt` | 29（实际门禁 37） | 真 backdrop blur：建 RenderNode、记录 tint/描边、`drawRenderNode` |
| `ui/SystemBars30.kt` | 30 | 状态栏/导航栏图标明暗（`WindowInsetsController`） |

## 全仓清点（v5.8.2，20 处 `SDK_INT` 判断逐条过）

| 位置 | 高 API 类/方法 | 结论 |
|---|---|---|
| `YueTheme.glassSurface` | `RenderNode`(29) `RenderEffect`(31) | **已修**，移入 `BackdropBlur29` |
| `BackdropGate.hasBackdropApi` | `RenderNode`/`RenderEffect` 反射 | **已修**，改 `Class.forName` |
| `MainActivity.YueYingApp` | `WindowInsetsController`(30) | **已修**，移入 `SystemBars30` |
| `ReaderScreen` 阅读/全屏图 | `WindowInsetsController`(30) | **已修**，同上 |
| `CoverCard` 封面模糊 | Compose `Modifier.blur` | 安全：Compose 内部自行按 API 回落 |
| `PlayerScreen` PiP | `PictureInPictureParams.Builder`(26) 的 `setAutoEnterEnabled`(31) | 安全：类 26 就有，缺方法只在 31+ 执行 |
| `PlayerScreen` 广播 | `Context.RECEIVER_NOT_EXPORTED`(33) + 3 参 `registerReceiver`(26) | 安全：int 常量编译期内联 |
| `ReaderScreen` 存图 | `MediaStore.RELATIVE_PATH`/`IS_PENDING`(29) | 安全：常量编译期内联 |
| `YueTheme.progressiveBlurBottom` | Compose 1.13 blur | 安全：门禁 33+，且类型都是 Compose 自有类 |
| `PlayerScreen`/`FeedScreen` 系统栏 | `androidx.core.view.WindowInsetsControllerCompat` | 安全：compat 类，全版本可用 |

## 新增代码自检

```bash
# 1) 有没有直引高 API 类（除隔离类的文件外应为空）
grep -rn "android.graphics.RenderNode\|android.graphics.RenderEffect\|insetsController" \
    --include=*.kt app/src/main | grep -vE "BackdropBlur29|SystemBars30|^\S+: *//"
# 2) 每处 SDK_INT 门禁，看门禁体内是否出现该 API 才有的“类”（不是常量/方法）
grep -rn -A6 "SDK_INT >=" --include=*.kt app/src/main
```

补齐办法只有两条：移进 `@RequiresApi` 独立类（首选），或全程反射；
不要指望 `SDK_INT` 判断＋`runCatching` 兜底。
