# 悦影 R8 保守规则（批次A，release isMinifyEnabled/isShrinkResources）。
#
# 原则：只 keep「靠名字找回来」的入口——反射探测、JS 桥、Room 生成类、
# 枚举名持久化；其余靠各库自带 consumer rules（Compose/Media3/Room/
# OkHttp/Coil 均随 AAR 附带），不在此整包 keep，否则 R8 白开。
# 每条注明理由；新增反射/JS 桥/序列化模型时同步补这里并真机验证
# release 包（手动流水线包不走 R8，验证不了本文件）。

# ---- 崩溃栈可读性 ----
# CrashLog 落盘堆栈靠类名/行号定位；保留行号表，源文件名统一别名。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---- 注解/签名元数据 ----
# Compose 运行时、Kotlin 元数据与泛型签名在反射/运行时解析时需要；
# JavascriptInterface 注解本身也靠保留注解被 WebView 识别。
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions

# ---- 枚举名持久化 ----
# ThemeMode/Capability/ContentType/SyncStatus 等以 name() 落
# SharedPreferences/Room/快照 JSON，读回走 valueOf(name)；混淆改名
# 会让旧数据解析失败（多处 runCatching 兜底会静默降级，更难查）。
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ---- Room ----
# Room.databaseBuilder 按「数据库类名 + _Impl」反射实例化 KSP 生成类，
# DAO 实现同理；实体字段靠生成代码直访。room-runtime 自带 consumer
# rules 之外再显式保本仓 db 包，防生成类被改名后启动即崩。
-keep class com.yueying.player.data.db.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-dontwarn androidx.room.paging.**

# ---- Media3 / DASH 反射探测 ----
# PlayerScreen.dashSupported 以 Class.forName 探测
# DashMediaSource$Factory 是否打包（P2-18，依赖未声明时恒 false）；
# DefaultMediaSourceFactory 内部同样按类名字符串反射加载各 Factory。
# media3 自带 consumer rules 保其内部反射面；这里额外保 dash 包，
# 依赖一旦加入不被 R8 当未引用类删掉/改名。dash 未打包时本规则
# 无匹配类，R8 不报错；dontwarn 防缺类警告刷屏。
-keep class androidx.media3.exoplayer.dash.** { *; }
-dontwarn androidx.media3.exoplayer.dash.**

# ---- Park 插件 JS 桥 ----
# ParkBridge 经 addJavascriptInterface("__ParkBridge") 注入 WebView，
# 插件 JS（ParkShim）按方法名调用 @JavascriptInterface 方法，
# WebView 以反射按名分发；方法改名 = 插件全线失效且无编译期报错。
-keep class com.yueying.player.data.source.park.ParkBridge { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# ---- kotlinx.serialization ----
# 现状只用 Json 元素 API（parseToJsonElement/buildJsonObject 手工
# 取字段），全仓无 @Serializable 模型，字段名不靠反射。故只保
# 运行时包不被过度内联改名；将来引入 @Serializable 模型时，
# 必须按官方规则补 $$serializer 与 Companion 的 keep 并验证。
-keep class kotlinx.serialization.** { *; }
-keep,includedescriptorclasses class com.yueying.**$$serializer { *; }
-dontwarn kotlinx.serialization.**

# ---- 入口 Activity ----
# Manifest 引用本会被 R8 自动 keep；显式写明防将来改名/拆分时
# PiP 回调（onPictureInPictureModeChanged 等系统按名回调）被裁。
-keep class com.yueying.player.MainActivity { *; }

# ---- Parcelable ----
# 系统跨进程按 CREATOR 字段名反射还原；当前若无自有 Parcelable
# 亦无害，防将来新增时漏配。
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator CREATOR;
}

# ---- OkHttp 可选平台类 ----
# OkHttp 以反射探测 Conscrypt/BouncyCastle/OpenJSSE，未打包时
# 只是缺类警告；官方规则即 dontwarn，不 keep 整包。
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn okhttp3.internal.platform.**

# ---- ProfileInstaller ----
# ProfileInstallReceiver/Initializer 由其 AAR manifest 声明、
# consumer rules 自保；显式 dontwarn 防可选 API 警告。
-dontwarn androidx.profileinstaller.**
