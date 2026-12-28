package com.yueying.player.data.source.park

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yueying.player.data.net.Http
import com.yueying.player.data.net.SourceCookieJar
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Hentai-Park 插件宿主 MVP（成人限定）：隐形 WebView 一源一实例按需创建、
 * 空闲回收、全局并发上限、单源调用串行队列带硬超时；插件 JS 只能经桥
 * 访问 http/store/cookies/crypto，http 在 Kotlin 侧按 manifest domains
 * 白名单强制校验（逐跳重定向复检），WebView 本身禁导航/禁文件/禁直连网络。
 *
 * 安装纪律：用户填插件 URL（https、限大小）或仓库 index.json 浏览安装；
 * 安装前沙盒读 manifest 展示名称/版本/域名/sha256/降级能力确认；
 * 脚本落盘 filesDir/park_plugins/；更新只更新已装、绝不自动新增；
 * 插件源 id 恒 park- 前缀，模式隔离 fail-closed（普通模式名称都不出现）。
 * 不打包任何上游插件/运行时，垫片为自写兼容实现（见 ParkShim）。
 */
object ParkPlugins {
    private const val DIR = "park_plugins"
    private val lock = Any()

    data class Installed(
        val manifest: ParkManifest,
        val scriptFile: File,
        val sha256: String,
        val originUrl: String?,
        val repoUrl: String?,
    )

    /** 安装前确认信息（沙盒解析结果，未落盘）。 */
    data class PendingInstall(
        val manifest: ParkManifest,
        val script: String,
        val sha256: String,
        val originUrl: String,
        val repoUrl: String?,
        val isUpdate: Boolean,
        val oldVersion: String?,
    )

    private fun root(context: Context) = File(context.filesDir, DIR)
    private fun scriptFile(context: Context, key: String) =
        File(root(context), "$key.js")
    private fun metaFile(context: Context, key: String) =
        File(root(context), "$key.meta.json")

    /**
     * 读已装插件：逐条容错（单条损坏只丢该源）；脚本 sha256 与 meta 不符
     * 视为被篡改/损坏，跳过该源（不执行未确认内容）。
     */
    fun load(context: Context): List<Installed> {
        val dir = root(context)
        val files = dir.listFiles { f -> f.name.endsWith(".meta.json") }
            ?: return emptyList()
        return files.mapNotNull { meta ->
            runCatching {
                val o = Json.parseToJsonElement(meta.readText()).jsonObject
                val manifestJson = o["manifest"]?.jsonPrimitive?.contentOrNull
                    ?: return@runCatching null
                val manifest = parseParkManifest(manifestJson)
                val script = scriptFile(context, manifest.key)
                if (!script.exists() || script.length() > PARK_MAX_SCRIPT_BYTES) {
                    return@runCatching null
                }
                val sha = parkSha256Hex(script.readBytes())
                val recorded = o["sha256"]?.jsonPrimitive?.contentOrNull
                if (recorded != null && recorded != sha) return@runCatching null
                Installed(manifest, script, sha,
                    o["originUrl"]?.jsonPrimitive?.contentOrNull,
                    o["repoUrl"]?.jsonPrimitive?.contentOrNull)
            }.getOrNull()
        }.sortedBy { it.manifest.name }
    }

    fun adapters(context: Context): List<SourceAdapter> {
        val installed = load(context)
        ParkImageRules.set(installed.mapNotNull { it.manifest.imageDecrypt })
        return installed.map { ParkAdapter(context.applicationContext, it) }
    }

    /** 下载插件脚本（https、限大小、sha256 可选校验）并沙盒读 manifest，待用户确认。 */
    suspend fun prepareInstall(
        context: Context, url: String, repoUrl: String? = null,
        expectedSha256: String? = null,
    ): PendingInstall {
        val clean = url.trim()
        require(clean.startsWith("https://")) { "插件地址必须是 https" }
        val resp = withTimeoutOrNull(30_000) {
            Http.getOnce(clean, emptyMap(), downloadClient)
        } ?: throw SourceException(SourceError.TIMEOUT, "下载插件超时")
        val bytes = resp.bodyBytes
        require(bytes.size in 1..PARK_MAX_SCRIPT_BYTES) {
            "插件脚本大小异常（${bytes.size / 1024}KB，上限 ${PARK_MAX_SCRIPT_BYTES / 1024}KB）"
        }
        val sha = parkSha256Hex(bytes)
        if (expectedSha256 != null && expectedSha256.lowercase() != sha) {
            throw IllegalArgumentException("插件 sha256 与仓库索引不一致，拒绝安装")
        }
        val script = bytes.toString(Charsets.UTF_8)
        val manifest = ParkSandbox.readManifest(context, script)
        val existing = load(context).firstOrNull { it.manifest.key == manifest.key }
        return PendingInstall(manifest, script, sha, clean, repoUrl,
            isUpdate = existing != null, oldVersion = existing?.manifest?.version)
    }

    /** 拉取仓库 index.json（https、限大小），只浏览不自动安装。 */
    suspend fun fetchIndex(url: String): List<ParkIndexEntry> {
        val clean = url.trim()
        require(clean.startsWith("https://")) { "仓库地址必须是 https" }
        val resp = withTimeoutOrNull(30_000) {
            Http.getOnce(clean, emptyMap(), downloadClient)
        } ?: throw SourceException(SourceError.TIMEOUT, "拉取仓库索引超时")
        require(resp.bodyBytes.size <= PARK_MAX_INDEX_BYTES) { "仓库索引过大" }
        return parseParkIndex(resp.body, clean)
    }

    /** 确认安装：脚本+meta 原子落盘（先写临时文件再改名），更新同 key 覆盖。 */
    fun confirmInstall(context: Context, pending: PendingInstall): Installed =
        synchronized(lock) {
            val dir = root(context).apply { mkdirs() }
            val key = pending.manifest.key
            val tmpScript = File(dir, "$key.js.tmp")
            tmpScript.writeText(pending.script)
            val script = scriptFile(context, key)
            if (!tmpScript.renameTo(script)) {
                script.writeText(pending.script); tmpScript.delete()
            }
            val meta = buildJsonObject {
                put("manifest", pending.manifest.rawJson)
                put("sha256", pending.sha256)
                put("originUrl", pending.originUrl)
                pending.repoUrl?.let { put("repoUrl", it) }
                put("installedAt", System.currentTimeMillis())
            }
            val tmpMeta = File(dir, "$key.meta.json.tmp")
            tmpMeta.writeText(meta.toString())
            val metaF = metaFile(context, key)
            if (!tmpMeta.renameTo(metaF)) {
                metaF.writeText(meta.toString()); tmpMeta.delete()
            }
            ParkHost.evict(key) // 更新后旧实例作废，下次调用重建
            Installed(pending.manifest, script, pending.sha256,
                pending.originUrl, pending.repoUrl)
        }

    /** 卸载：删脚本/meta/store，回收 WebView 实例。 */
    fun remove(context: Context, key: String) = synchronized(lock) {
        ParkHost.evict(key)
        scriptFile(context, key).delete()
        metaFile(context, key).delete()
        File(root(context), "store-$key.json").delete()
        ParkImageRules.set(load(context).mapNotNull { it.manifest.imageDecrypt })
    }

    /**
     * 检查已装插件更新：只查已装 key 在其仓库 index 中的新版，
     * 绝不自动新增、绝不自动落盘（返回待确认列表，UI 逐个确认）。
     */
    suspend fun checkUpdates(context: Context): List<ParkIndexEntry> {
        val installed = load(context)
        val byRepo = installed.filter { it.repoUrl != null }.groupBy { it.repoUrl!! }
        val out = mutableListOf<ParkIndexEntry>()
        for ((repo, list) in byRepo) {
            val index = runCatchingCancellable { fetchIndex(repo) }.getOrNull()
                ?: continue
            for (inst in list) {
                val entry = index.firstOrNull { it.key == inst.manifest.key }
                    ?: continue
                if (compareParkVersions(entry.version, inst.manifest.version) > 0) {
                    out += entry
                }
            }
        }
        return out
    }

    private val downloadClient: OkHttpClient by lazy {
        Http.client.newBuilder()
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}

/** 沙盒读 manifest：独立 WebView、桥 http 全拒，只执行 register 抽取声明。 */
internal object ParkSandbox {
    suspend fun readManifest(context: Context, script: String): ParkManifest {
        val json = ParkHost.runInWebView(context, script, sandbox = true) { webView ->
            suspendCancellableCoroutine<String?> { cont ->
                webView.evaluateJavascript(
                    "window.__parkManifestJson ? window.__parkManifestJson() : null"
                ) { value ->
                    if (cont.isActive) cont.resume(decodeJsString(value))
                }
            }
        } ?: throw IllegalArgumentException("插件未调用 Park.register 或脚本执行失败")
        return parseParkManifest(json)
    }

    /** evaluateJavascript 返回值是 JSON 编码字符串（或 "null"）。 */
    internal fun decodeJsString(value: String?): String? {
        if (value == null || value == "null") return null
        return runCatching {
            Json.parseToJsonElement(value).jsonPrimitive.contentOrNull
        }.getOrNull()
    }
}

/**
 * WebView 宿主池：一源一实例、全局并发上限 2、单源串行、空闲 60s 回收。
 * 调用硬超时（默认 25s，sourceCall 总预算在其外层再封顶）：超时即销毁
 * 实例（JS 可能死循环）并抛 TIMEOUT，下次调用重建。
 */
internal object ParkHost {
    private const val MAX_CONCURRENT = 2
    private const val IDLE_DESTROY_MS = 60_000L
    private const val CALL_TIMEOUT_MS = 25_000L

    private val semaphore = Semaphore(MAX_CONCURRENT)
    private val instances = ConcurrentHashMap<String, Instance>()
    private val mainHandler = Handler(Looper.getMainLooper())

    class Instance(
        val key: String,
        val webView: WebView,
        val bridge: ParkBridge,
        val mutex: Mutex = Mutex(),
        @Volatile var lastUsedAt: Long = System.currentTimeMillis(),
        @Volatile var initialized: Boolean = false,
    )

    fun evict(key: String) {
        instances.remove(key)?.let { destroy(it) }
    }

    private fun destroy(inst: Instance) {
        inst.bridge.detach()
        mainHandler.post {
            runCatching {
                inst.webView.stopLoading()
                inst.webView.webViewClient = WebViewClient()
                inst.webView.removeJavascriptInterface("__ParkBridge")
                (inst.webView.parent as? android.view.ViewGroup)
                    ?.removeView(inst.webView)
                inst.webView.destroy()
            }
        }
    }

    private fun scheduleIdleDestroy(inst: Instance) {
        mainHandler.postDelayed({
            if (instances[inst.key] === inst &&
                System.currentTimeMillis() - inst.lastUsedAt >= IDLE_DESTROY_MS &&
                !inst.mutex.isLocked) {
                instances.remove(inst.key)
                destroy(inst)
            }
        }, IDLE_DESTROY_MS + 1_000)
    }

    /**
     * 在空白页 WebView 中注入垫片+插件脚本后执行 [block]。
     * 沙盒模式桥 http 全拒、store/cookies 空操作。
     */
    suspend fun <T> runInWebView(
        context: Context, script: String, sandbox: Boolean,
        manifest: ParkManifest? = null,
        block: suspend (WebView) -> T,
    ): T = withContext(Dispatchers.Main) {
        val bridge = ParkBridge(context.applicationContext, manifest, sandbox)
        val webView = createWebView(context, bridge)
        try {
            loadBlankAndInject(webView, script)
            block(webView)
        } finally {
            bridge.detach()
            runCatching {
                webView.stopLoading()
                webView.webViewClient = WebViewClient()
                webView.removeJavascriptInterface("__ParkBridge")
                webView.destroy()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, bridge: ParkBridge): WebView {
        val webView = WebView(context)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            blockNetworkLoads = true // 插件网络只能经桥走 OkHttp 白名单
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest,
            ): Boolean = true // 禁一切导航（空白页宿主）

            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest,
            ): WebResourceResponse =
                WebResourceResponse("text/plain", "utf-8",
                    ByteArrayInputStream(ByteArray(0)))
        }
        webView.addJavascriptInterface(bridge, "__ParkBridge")
        bridge.webView = webView
        return webView
    }

    /** 加载 about:blank 后依次注入垫片与插件脚本（evaluateJavascript 原样执行）。 */
    private suspend fun loadBlankAndInject(webView: WebView, script: String) {
        suspendCancellableCoroutine<Unit> { cont ->
            val client = webView.webViewClient
            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView, request: WebResourceRequest,
                ): Boolean = true

                override fun shouldInterceptRequest(
                    view: WebView, request: WebResourceRequest,
                ): WebResourceResponse =
                    client.shouldInterceptRequest(view, request)
                        ?: WebResourceResponse("text/plain", "utf-8",
                            ByteArrayInputStream(ByteArray(0)))

                override fun onPageFinished(view: WebView, url: String?) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            webView.loadDataWithBaseURL("about:blank", "<html><body></body></html>",
                "text/html", "utf-8", null)
        }
        eval(webView, ParkShim.JS)
        eval(webView, script)
    }

    private suspend fun eval(webView: WebView, js: String): String? =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(js) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }

    /**
     * 调用插件方法（串行+并发上限+硬超时）。返回插件结果 JSON 元素。
     * 插件抛错按错误码映射 SourceException；超时销毁实例。
     */
    suspend fun call(
        context: Context, installed: ParkPlugins.Installed,
        method: String, args: JsonArray,
    ): JsonElement {
        val manifest = installed.manifest
        return semaphore.withPermit {
            val inst = instanceFor(context, installed)
            inst.mutex.withLock {
                inst.lastUsedAt = System.currentTimeMillis()
                try {
                    if (!inst.initialized && "init" in manifest.methods) {
                        invoke(inst, "init", JsonArray(emptyList()), 10_000)
                    }
                    inst.initialized = true
                    invoke(inst, method, args, CALL_TIMEOUT_MS)
                } finally {
                    inst.lastUsedAt = System.currentTimeMillis()
                    scheduleIdleDestroy(inst)
                }
            }
        }
    }

    private suspend fun instanceFor(
        context: Context, installed: ParkPlugins.Installed,
    ): Instance {
        instances[installed.manifest.key]?.let { return it }
        val script = withContext(Dispatchers.IO) {
            installed.scriptFile.readText()
        }
        return withContext(Dispatchers.Main) {
            instances[installed.manifest.key]?.let { return@withContext it }
            val bridge = ParkBridge(context.applicationContext,
                installed.manifest, sandbox = false)
            val webView = createWebView(context, bridge)
            loadBlankAndInject(webView, script)
            val inst = Instance(installed.manifest.key, webView, bridge)
            instances[installed.manifest.key] = inst
            inst
        }
    }

    private suspend fun invoke(
        inst: Instance, method: String, args: JsonArray, timeoutMs: Long,
    ): JsonElement {
        val callId = inst.bridge.nextCallId()
        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<String> { cont ->
                inst.bridge.registerCall(callId) { json ->
                    if (cont.isActive) cont.resume(json)
                }
                cont.invokeOnCancellation { inst.bridge.unregisterCall(callId) }
                val argsJson = args.toString()
                mainHandler.post {
                    inst.webView.evaluateJavascript(
                        "window.__parkCall($callId, ${JsonPrimitive(method)}, " +
                            "${JsonPrimitive(argsJson)})", null)
                }
            }
        }
        if (result == null) {
            // JS 可能死循环/挂起：销毁实例，下次调用重建，不留僵尸 WebView
            evict(inst.key)
            throw SourceException(SourceError.TIMEOUT,
                "插件调用超时（${timeoutMs / 1000}s）：$method")
        }
        val o = runCatching { Json.parseToJsonElement(result).jsonObject }
            .getOrElse {
                throw SourceException(SourceError.PARSE, "插件返回格式无效")
            }
        if (o["ok"]?.jsonPrimitive?.contentOrNull != "true") {
            throw parkErrorToSource(
                o["code"]?.jsonPrimitive?.contentOrNull,
                o["message"]?.jsonPrimitive?.contentOrNull ?: "插件调用失败",
                o["status"]?.jsonPrimitive?.intOrNull,
            )
        }
        return o["result"] ?: JsonNull
    }
}

/**
 * JS 桥：http 异步（回调 __parkHttpDone/Error）、store/cookies/crypto 同步。
 * http 白名单在此强制：初始 URL 与每跳重定向都须在 manifest domains 内，
 * 越界直接报错不发请求；请求头过滤（Host/Cookie/Content-Length 等由
 * OkHttp/按源 Cookie 罐管理，插件不能伪造）；响应体上限沿 Http 8MB。
 */
internal class ParkBridge(
    private val appContext: Context,
    private val manifest: ParkManifest?,
    private val sandbox: Boolean,
) {
    @Volatile var webView: WebView? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callSeq = java.util.concurrent.atomic.AtomicLong(0)
    private val pendingCalls = ConcurrentHashMap<Long, (String) -> Unit>()
    @Volatile private var detached = false

    fun nextCallId(): Long = callSeq.incrementAndGet()
    fun registerCall(id: Long, cb: (String) -> Unit) { pendingCalls[id] = cb }
    fun unregisterCall(id: Long) { pendingCalls.remove(id) }
    fun detach() { detached = true; pendingCalls.clear() }

    @JavascriptInterface
    fun onResult(callId: Long, json: String) {
        pendingCalls.remove(callId)?.invoke(json)
    }

    // ---- http ----
    @JavascriptInterface
    fun http(id: Long, optsJson: String) {
        if (sandbox || manifest == null) {
            postHttpError(id, "CONFIG", "沙盒模式禁止网络请求", null)
            return
        }
        scope.launch {
            try {
                val result = executeHttp(optsJson)
                postJs("window.__parkHttpDone($id, ${JsonPrimitive(result)})")
            } catch (e: SourceException) {
                postHttpError(id, parkCodeOf(e), e.message ?: "请求失败", e.httpStatus)
            } catch (e: Exception) {
                postHttpError(id, "NETWORK", "网络请求失败：${e.message ?: e.javaClass.simpleName}", null)
            }
        }
    }

    private fun parkCodeOf(e: SourceException): String = when (e.kind) {
        SourceError.NETWORK -> "NETWORK"
        SourceError.TIMEOUT -> "TIMEOUT"
        SourceError.NOT_FOUND -> "NOT_FOUND"
        SourceError.LOGIN_REQUIRED -> "LOGIN_REQUIRED"
        SourceError.BLOCKED -> "BLOCKED"
        SourceError.PARSE -> "PARSE"
        SourceError.CONFIG -> "CONFIG"
        SourceError.HTTP -> "HTTP"
        SourceError.UNSUPPORTED -> "UNSUPPORTED"
        SourceError.EMPTY -> "PARSE"
        SourceError.UNKNOWN -> "NETWORK"
    }

    private fun postHttpError(id: Long, code: String, message: String, status: Int?) {
        val json = buildJsonObject {
            put("code", code); put("message", message)
            status?.let { put("status", it) }
        }.toString()
        postJs("window.__parkHttpError($id, ${JsonPrimitive(json)})")
    }

    private fun postJs(js: String) {
        if (detached) return
        val wv = webView ?: return
        wv.post { if (!detached) runCatching { wv.evaluateJavascript(js, null) } }
    }

    private val client: OkHttpClient by lazy {
        Http.client.newBuilder()
            .cookieJar(SourceCookieJar.shared("park:" + (manifest?.key ?: "sandbox")))
            .followRedirects(false) // 手动逐跳校验白名单
            .followSslRedirects(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private suspend fun executeHttp(optsJson: String): String {
        val m = manifest!!
        val opts = Json.parseToJsonElement(optsJson).jsonObject
        var url = opts["url"]?.jsonPrimitive?.contentOrNull
            ?: throw SourceException(SourceError.CONFIG, "http 请求缺少 url")
        (opts["params"] as? JsonObject)?.let { params ->
            val qs = params.entries.mapNotNull { (k, v) ->
                val p = v as? JsonPrimitive ?: return@mapNotNull null
                if (p is JsonNull) null
                else URLEncoder.encode(k, "UTF-8") + "=" +
                    URLEncoder.encode(p.content, "UTF-8")
            }.joinToString("&")
            if (qs.isNotEmpty()) url += (if ('?' in url) "&" else "?") + qs
        }
        val method = (opts["method"]?.jsonPrimitive?.contentOrNull ?: "GET")
            .uppercase()
        if (method !in setOf("GET", "POST", "HEAD", "PUT", "DELETE", "PATCH")) {
            throw SourceException(SourceError.CONFIG, "不支持的请求方法 $method")
        }
        val followRedirects =
            opts["followRedirects"]?.jsonPrimitive?.contentOrNull != "false"
        val timeoutMs = (opts["timeout"]?.jsonPrimitive?.intOrNull ?: 15_000)
            .coerceIn(1_000, 20_000).toLong()
        val responseType = opts["responseType"]?.jsonPrimitive?.contentOrNull
        // 请求体：json / form / body / bodyBase64 四选一（multipart MVP 不支持）
        val (bodyBytes, defaultContentType) = when {
            opts["json"] != null && opts["json"] !is JsonNull ->
                opts["json"].toString().toByteArray(Charsets.UTF_8) to "application/json"
            opts["form"] is JsonObject ->
                (opts["form"] as JsonObject).entries.mapNotNull { (k, v) ->
                    (v as? JsonPrimitive)?.content?.let {
                        URLEncoder.encode(k, "UTF-8") + "=" +
                            URLEncoder.encode(it, "UTF-8")
                    }
                }.joinToString("&").toByteArray(Charsets.UTF_8) to
                    "application/x-www-form-urlencoded"
            opts["bodyBase64"]?.jsonPrimitive?.contentOrNull != null -> {
                val b64 = opts["bodyBase64"]!!.jsonPrimitive.content
                require(b64.length <= 3 * 1024 * 1024) { "请求体过大" }
                Base64.getDecoder().decode(b64) to "application/octet-stream"
            }
            opts["body"]?.jsonPrimitive?.contentOrNull != null ->
                opts["body"]!!.jsonPrimitive.content
                    .toByteArray(Charsets.UTF_8) to "text/plain"
            opts["multipart"] != null ->
                throw SourceException(SourceError.UNSUPPORTED,
                    "multipart 上传宿主 MVP 暂不支持")
            else -> null to null
        }
        if (bodyBytes != null && bodyBytes.size > 2 * 1024 * 1024) {
            throw SourceException(SourceError.CONFIG, "请求体超过 2MB 上限")
        }
        val headers = (opts["headers"] as? JsonObject)?.entries
            ?.mapNotNull { (k, v) ->
                val value = (v as? JsonPrimitive)?.contentOrNull
                    ?: return@mapNotNull null
                // 插件不能伪造 Host/Cookie/长度类头；Cookie 由按源罐管理
                if (k.lowercase() in setOf("host", "cookie", "content-length",
                        "connection", "transfer-encoding")) null
                else k to value.replace("\r", "").replace("\n", "")
            }?.toMap() ?: emptyMap()

        var currentUrl = url
        var currentMethod = method
        var currentBody = bodyBytes
        var hops = 0
        while (true) {
            if (!parkUrlAllowed(currentUrl, m.domains)) {
                throw SourceException(SourceError.BLOCKED,
                    "请求地址超出插件声明域名，已拦截：${hostOf(currentUrl)}")
            }
            val request = Request.Builder().url(currentUrl).apply {
                header("User-Agent", PARK_UA)
                headers.forEach { (k, v) -> header(k, v) }
                val ct = headers.entries.firstOrNull {
                    it.key.equals("Content-Type", true)
                }?.value ?: defaultContentType ?: "application/octet-stream"
                when {
                    currentMethod == "GET" || currentMethod == "HEAD" ->
                        method(currentMethod, null)
                    currentBody != null ->
                        method(currentMethod, currentBody.toRequestBody(ct.toMediaType()))
                    else -> method(currentMethod, ByteArray(0).toRequestBody(ct.toMediaType()))
                }
            }.build()
            val resp = withTimeoutOrNull(timeoutMs) {
                Http.execute(request, client)
            } ?: throw SourceException(SourceError.TIMEOUT, "请求超时 $currentUrl")
            val location = resp.header("Location")
            if (followRedirects && resp.status in setOf(301, 302, 303, 307, 308) &&
                location != null) {
                if (++hops > 5) throw SourceException(
                    SourceError.NETWORK, "重定向次数过多")
                val next = runCatching {
                    java.net.URI(currentUrl).resolve(location).toString()
                }.getOrNull() ?: throw SourceException(
                    SourceError.PARSE, "重定向地址无效")
                if (resp.status == 303 ||
                    ((resp.status == 301 || resp.status == 302) &&
                        currentMethod == "POST")) {
                    currentMethod = "GET"; currentBody = null
                }
                currentUrl = next
                continue
            }
            val bodyText = if (responseType == "base64") {
                Base64.getEncoder().encodeToString(resp.bodyBytes)
            } else resp.body
            return buildJsonObject {
                put("status", resp.status)
                put("url", currentUrl)
                put("body", bodyText)
                put("headers", buildJsonObject {
                    resp.headers.forEach { (k, v) ->
                        put(k.lowercase(), v.joinToString(", "))
                    }
                })
            }.toString()
        }
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull() ?: url.take(60)

    // ---- store（filesDir/park_plugins/store-<key>.json，同步读写）----
    private val storeLock = Any()
    private fun storeFile(): File? {
        val key = manifest?.key ?: return null
        return File(File(appContext.filesDir, "park_plugins"), "store-$key.json")
    }

    @JavascriptInterface
    fun storeGet(key: String): String? {
        if (sandbox) return null
        val f = storeFile() ?: return null
        synchronized(storeLock) {
            if (!f.exists()) return null
            val o = runCatching {
                Json.parseToJsonElement(f.readText()).jsonObject
            }.getOrNull() ?: return null
            return o[key]?.toString()
        }
    }

    @JavascriptInterface
    fun storeSet(key: String, valueJson: String) {
        if (sandbox) return
        val f = storeFile() ?: return
        synchronized(storeLock) {
            val current = if (f.exists()) runCatching {
                Json.parseToJsonElement(f.readText()).jsonObject
            }.getOrNull() else null
            val merged = buildJsonObject {
                current?.forEach { (k, v) -> if (k != key) put(k, v) }
                put(key, runCatching { Json.parseToJsonElement(valueJson) }
                    .getOrDefault(JsonNull))
            }
            if (merged.toString().length > 1024 * 1024) return // store 上限 1MB
            f.parentFile?.mkdirs()
            f.writeText(merged.toString())
        }
    }

    // ---- cookies（按源 Cookie 罐）----
    private fun jar(): SourceCookieJar? =
        if (sandbox || manifest == null) null
        else SourceCookieJar.shared("park:" + manifest.key)

    @JavascriptInterface
    fun cookiesGet(url: String): String {
        val jar = jar() ?: return "{}"
        if (manifest != null && !parkUrlAllowed(url, manifest.domains)) return "{}"
        val httpUrl = runCatching {
            okhttp3.HttpUrl.Builder()
                .scheme(if (url.startsWith("http://")) "http" else "https")
                .host(java.net.URI(url).host ?: return "{}")
                .build()
        }.getOrNull() ?: return "{}"
        return buildJsonObject {
            jar.loadForRequest(httpUrl).forEach { put(it.name, it.value) }
        }.toString()
    }

    @JavascriptInterface
    fun cookiesSet(url: String, valuesJson: String) {
        val jar = jar() ?: return
        if (manifest != null && !parkUrlAllowed(url, manifest.domains)) return
        val values = runCatching {
            Json.parseToJsonElement(valuesJson).jsonObject
        }.getOrNull() ?: return
        val header = values.entries.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { "$k=$it" }
        }.joinToString("; ")
        if (header.isNotEmpty()) jar.importHeader(url, header)
    }

    @JavascriptInterface
    fun cookiesClear(url: String) {
        jar()?.clearFor(url)
    }

    // ---- crypto（同步）----
    @JavascriptInterface
    fun cryptoMd5(text: String): String = digestHex("MD5", text)

    @JavascriptInterface
    fun cryptoMd5List(json: String): String = digestList("MD5", json)

    @JavascriptInterface
    fun cryptoSha256(text: String): String = digestHex("SHA-256", text)

    @JavascriptInterface
    fun cryptoSha256List(json: String): String = digestList("SHA-256", json)

    private fun digestHex(algo: String, text: String): String =
        MessageDigest.getInstance(algo).digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun digestList(algo: String, json: String): String {
        val arr = runCatching { Json.parseToJsonElement(json).jsonArray }
            .getOrDefault(JsonArray(emptyList()))
        return buildJsonArray {
            arr.take(1000).forEach { el ->
                add(JsonPrimitive(digestHex(algo,
                    el.jsonPrimitive.contentOrNull ?: "")))
            }
        }.toString()
    }

    @JavascriptInterface
    fun cryptoHmacSha256(key: String, text: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** aesEcbDecrypt(base64, key)：key 为 UTF-8 字符串（16/24/32 字节），返回明文文本。 */
    @JavascriptInterface
    fun cryptoAesEcbDecrypt(base64: String, key: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"))
        return cipher.doFinal(Base64.getDecoder().decode(base64))
            .toString(Charsets.UTF_8)
    }

    /** aesGcm encrypt/decrypt：hex 输入输出字节数组 JSON（协议形态）。 */
    @JavascriptInterface
    fun cryptoAesGcm(mode: String, dataHex: String, keyHex: String,
                     ivHex: String, aadHex: String): String {
        fun hex(s: String): ByteArray {
            val clean = s.trim()
            require(clean.length % 2 == 0 && clean.length <= 8192) { "hex 长度无效" }
            return ByteArray(clean.length / 2) {
                clean.substring(it * 2, it * 2 + 2).toInt(16).toByte()
            }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            if (mode == "encrypt") Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(hex(keyHex), "AES"),
            GCMParameterSpec(128, hex(ivHex)))
        if (aadHex.isNotBlank()) cipher.updateAAD(hex(aadHex))
        val out = cipher.doFinal(hex(dataHex))
        return buildJsonArray {
            out.forEach { add(JsonPrimitive(it.toInt() and 0xFF)) }
        }.toString()
    }

    @JavascriptInterface
    fun cryptoDigestBytes(algo: String, bytesJson: String): String {
        val name = when (algo.lowercase()) {
            "sha1", "sha-1" -> "SHA-1"
            "sha256", "sha-256" -> "SHA-256"
            "md5" -> "MD5"
            else -> throw IllegalArgumentException("不支持的摘要算法 $algo")
        }
        val arr = Json.parseToJsonElement(bytesJson).jsonArray
        require(arr.size <= 2 * 1024 * 1024) { "digestBytes 超过 2MiB 上限" }
        val bytes = ByteArray(arr.size) {
            (arr[it].jsonPrimitive.intOrNull ?: 0).toByte()
        }
        val out = MessageDigest.getInstance(name).digest(bytes)
        return buildJsonArray {
            out.forEach { add(JsonPrimitive(it.toInt() and 0xFF)) }
        }.toString()
    }

    @JavascriptInterface
    fun cryptoRandomBytes(n: Int): String {
        require(n in 1..65536) { "randomBytes 长度须为 1–65536" }
        val bytes = ByteArray(n).also { SecureRandom().nextBytes(it) }
        return buildJsonArray {
            bytes.forEach { add(JsonPrimitive(it.toInt() and 0xFF)) }
        }.toString()
    }

    @JavascriptInterface
    fun cryptoUuid(): String = UUID.randomUUID().toString()

    companion object {
        private const val PARK_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    }
}

/**
 * 插件源适配器：走同一 SourceAdapter 契约（注册表包 GuardedAdapter，
 * 健康评分/快照/模式过滤与手写源同通道）。
 * 映射：categories=feeds、list=feed、search=search、detail=detail、
 * resolve=videos、article=detail.blocks / chapter / textChapter。
 */
class ParkAdapter(
    private val appContext: Context,
    private val installed: ParkPlugins.Installed,
) : SourceAdapter {
    private val park: ParkManifest get() = installed.manifest
    override val manifest: SourceManifest = park.toSourceManifest()

    /** WebView 宿主延迟高于原生：源级预算放宽（sourceCall 取 max）。 */
    override val callBudgetMs: Long get() = 30_000

    override suspend fun categories(): List<Category> = parkCategories(park)

    override suspend fun list(query: ListQuery): Page<Item> {
        if ("feed" !in park.methods) throw SourceException(
            SourceError.UNSUPPORTED, "插件未实现 feed 列表")
        val feedKey = query.categoryId?.takeIf { it.isNotEmpty() }
            ?: park.defaultFeed ?: park.feeds.firstOrNull()?.key ?: ""
        val req = buildJsonObject {
            put("page", query.page)
            query.cursor?.let { put("cursor", it) }
            put("options", buildJsonObject {})
        }
        val result = ParkHost.call(appContext, installed, "feed",
            buildJsonArray { add(JsonPrimitive(feedKey)); add(req) })
        return parkPageFromJson(result, park)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        if ("search" !in park.methods) throw SourceException(
            SourceError.UNSUPPORTED, "插件未实现 search")
        val req = buildJsonObject {
            put("keyword", query.keyword)
            put("page", query.page)
            put("filters", buildJsonObject {})
        }
        val result = ParkHost.call(appContext, installed, "search",
            buildJsonArray { add(req) })
        return parkPageFromJson(result, park)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        if ("detail" !in park.methods) throw SourceException(
            SourceError.UNSUPPORTED, "插件未实现 detail")
        val result = ParkHost.call(appContext, installed, "detail",
            buildJsonArray { add(JsonPrimitive(ref.rawId)) })
        return parkDetailFromJson(result, park, ref.rawId)
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        if ("videos" !in park.methods) throw SourceException(
            SourceError.UNSUPPORTED,
                if ("webVideo" in park.methods) "该插件仅支持网页播放，宿主 MVP 暂不支持"
                else "插件未实现 videos 取流")
        val result = ParkHost.call(appContext, installed, "videos",
            buildJsonArray {
                add(JsonPrimitive(episode.itemId))
                add(JsonPrimitive(episode.episodeId))
            })
        return parkStreamsFromJson(result)
    }

    override suspend fun article(ref: ItemRef): List<ContentBlock> {
        // article 型：detail.blocks；comic/novel：先 detail 取章节，
        // 无章节信息时 chapter(id,'_')/textChapter(id,'_') 单章直取。
        if (park.type == "article" || park.type == "novel" &&
            "textChapter" !in park.methods) {
            val result = ParkHost.call(appContext, installed, "detail",
                buildJsonArray { add(JsonPrimitive(ref.rawId)) })
            val blocks = parkBlocksFromDetail(result)
            if (blocks.isNotEmpty()) return blocks
            throw SourceException(SourceError.EMPTY, "插件详情未返回正文块")
        }
        val method = when {
            "chapter" in park.methods -> "chapter"
            "textChapter" in park.methods -> "textChapter"
            else -> null
        }
        if (method != null) {
            // 章节列表在 detail.chapters；article() 无章节参数，
            // MVP 取首章并以 Heading 标注多章（完整选章走详情剧集+resolve 不适用图文，
            // 多章图文逐章阅读后置，见 docs/PARK_HOST.md）
            val detailJson = ParkHost.call(appContext, installed, "detail",
                buildJsonArray { add(JsonPrimitive(ref.rawId)) })
            val chapters = ((detailJson as? JsonObject)
                ?.get("chapters") as? JsonArray).orEmpty()
                .mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val cid = o["id"]?.jsonPrimitive?.contentOrNull
                        ?: o["id"]?.jsonPrimitive?.intOrNull?.toString()
                        ?: return@mapNotNull null
                    cid to (o["title"]?.jsonPrimitive?.contentOrNull ?: cid)
                }
            val single = (detailJson as? JsonObject)
                ?.get("singleChapterId")?.jsonPrimitive?.contentOrNull
            if (chapters.size <= 1) {
                val cid = chapters.firstOrNull()?.first ?: single ?: "_"
                val result = ParkHost.call(appContext, installed, method,
                    buildJsonArray {
                        add(JsonPrimitive(ref.rawId)); add(JsonPrimitive(cid))
                    })
                return parkChapterBlocks(result)
            }
            // 多章：逐章拉取合并（上限 20 章防失控），Heading 切分供阅读器分章
            val out = mutableListOf<ContentBlock>()
            for ((cid, title) in chapters.take(20)) {
                out += ContentBlock.Heading(title)
                val result = ParkHost.call(appContext, installed, method,
                    buildJsonArray {
                        add(JsonPrimitive(ref.rawId)); add(JsonPrimitive(cid))
                    })
                out += parkChapterBlocks(result)
                    .filterNot { it is ContentBlock.Heading }
            }
            if (chapters.size > 20) {
                out += ContentBlock.Paragraph(
                    "（共 ${chapters.size} 章，MVP 仅加载前 20 章）")
            }
            return out
        }
        val result = ParkHost.call(appContext, installed, "detail",
            buildJsonArray { add(JsonPrimitive(ref.rawId)) })
        val blocks = parkBlocksFromDetail(result)
        if (blocks.isNotEmpty()) return blocks
        throw SourceException(SourceError.UNSUPPORTED, "插件未实现图文正文")
    }
}
