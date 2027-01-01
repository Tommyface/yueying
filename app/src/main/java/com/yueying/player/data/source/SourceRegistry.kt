package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.StartupGuard
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.SourceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/**
 * 适配器注册表（P1-11）：manifest.adapter 工厂键 + options 声明式分发，
 * 无 id->适配器 if/when 链。新代码源 = 写适配器类 + 在 [codeFactories]
 * 登记一行 + sources.json 填 "adapter":"code:<key>"；模板/规则源只改清单。
 * 域名只在 manifest.baseUrls 出现一次（适配器内兜底域名仅作清单缺失保险）。
 */
object SourceRegistry {
    /** code:<key> 工厂表：key 与 sources.json 的 adapter 字段对应。 */
    private val codeFactories: Map<String, (SourceManifest) -> SourceAdapter> = mapOf(
        "madou" to { m -> MadouAdapter(m.withArticle()) },
        "mirages" to { m -> MiragesAdapter(m.withArticle()) },
        "heiliao" to { m -> HeiliaoAdapter(m.withArticle()) },
        "baoliao51" to { m -> Baoliao51Adapter(m.withArticle()) },
        "chunse" to { m -> ChunseAdapter(m) },
        "duanju51" to { m -> Duanju51Adapter(m) },
        "duanju91" to { m -> Duanju91Adapter(m) },
        "chengguo" to { m -> ChengguoAdapter(m) },
        "ai2048" to { m -> Ai2048Adapter(m) },
        "hongdou" to { m -> HongdouAdapter(m) },
        "huanggua" to { m -> HuangguaAdapter(m) },
        "huangguo" to { m -> HuangguoAdapter(m) },
        "yeguo" to { m -> YeguoAdapter(m) },
        "aihuangdou" to { m -> AihuangdouAdapter(m) },
        "bilio" to { m -> BilioAdapter(m) },
        "huangju" to { m -> HuangjuAdapter(m) },
        "hema" to { m -> HemaAdapter(m) },
        "huakui" to { m -> HuakuiAdapter(m) },
        "huaguo" to { m -> HuaguoAdapter(m) },
        "jinpai" to { m -> JinpaiAdapter(m) },
        "huangdou" to { m -> HuangdouAdapter(m) },
        "huangguoac" to { m -> HuangguoacAdapter(m) },
        "huangguo-video" to { m -> HuangguoVideoAdapter(m) },
        "languo" to { m -> LanguoAdapter(m) },
        "huangguoai" to { m -> HuangguoAiAdapter(m) },
        "huangguo-legacy" to { m -> HuangguoLegacyAdapter(m) },
        "xiangjiao" to { m -> XiangjiaoAdapter(m) },
        "lissav" to { m -> LissavAdapter(m) },
    )

    /** 图文源能力并集（清单已声明 ARTICLE 时幂等；旧清单无 capabilities 时补齐）。 */
    private fun SourceManifest.withArticle(): SourceManifest =
        copy(capabilities = capabilities + Capability.ARTICLE)

    /**
     * 旧清单兼容映射（P1-11）：sources.json 无 adapter 字段（旧版清单/回滚）
     * 时按 id 查表推导工厂键，行为与旧 when 链一致；新清单恒走 manifest
     * 声明，本表只作兼容、不再新增条目。未接入源不在表内 -> null。
     */
    private val legacyFactoryKeys = mapOf(
        "ck" to "template:maccms", "gdlsp" to "template:maccms",
        "kxgav" to "template:maccms", "msnii" to "template:maccms",
        "pgxdy" to "template:maccms", "xrbsp" to "template:maccms",
        "xiaoji" to "template:maccms", "senlin" to "template:maccms",
        "zy155" to "template:maccms", "naixx" to "template:maccms",
        "changzhang" to "template:maccms", "lizhi" to "template:jsonapi",
        "madou" to "code:madou", "911bl" to "code:mirages",
        "heiliao" to "code:heiliao", "baoliao51" to "code:baoliao51",
        "chunse" to "code:chunse", "huangguo-official" to "code:duanju51",
        "duanju91" to "code:duanju91", "chengguo" to "code:chengguo",
        "2048ai" to "code:ai2048", "hongdou" to "code:hongdou",
        "huanggua" to "code:huanggua", "huangguo" to "code:huangguo",
        "yeguo" to "code:yeguo", "aihuangdou" to "code:aihuangdou",
        "bilio9" to "code:bilio", "huangju" to "code:huangju",
        "hema" to "code:hema", "huaguo" to "code:huaguo",
        "huakui" to "code:huakui",
        "jinpai" to "code:jinpai", "huangdou" to "code:huangdou",
        "huangguoac" to "code:huangguoac",
        "huangguo-video" to "code:huangguo-video",
        "languo" to "code:languo", "huangguoai" to "code:huangguoai",
        "huangguo-legacy" to "code:huangguo-legacy",
    )
    private val legacyMacCmsOptions = mapOf(
        "ck" to mapOf("apiPath" to "/api.php/provide/vod/"),
        "xiaoji" to mapOf("apiPath" to "/provide/vod/"),
        "gdlsp" to mapOf("apiPath" to "/api/json.php"),
        "kxgav" to mapOf("apiPath" to "/api/json.php"),
        "msnii" to mapOf("apiPath" to "/api/json.php"),
        "pgxdy" to mapOf("apiPath" to "/api/json.php"),
        "xrbsp" to mapOf("apiPath" to "/api/json.php"),
        "senlin" to mapOf("defaultType" to "20"),
        "zy155" to mapOf("defaultType" to "38"),
        "naixx" to mapOf("defaultType" to "29"),
        "changzhang" to mapOf("defaultType" to "5"),
    )

    // 下线统一走 sources.json 的 enabled=false（红果/囧次元/星芽已置 false，P1-12），
    // 不再维护硬编码 disabledIds 双轨。

    /** 启动刷新与手动切订阅共用一把锁，防旧订阅结果覆盖新订阅（P1-8）。 */
    private val tvBoxMutex = Mutex()

    /** 最近一次构建的降级错误（诊断页展示，P2-43）：某文件损坏只丢对应源，不全空。 */
    @Volatile var lastBuildErrors: List<String> = emptyList()
        private set

    /** IO 线程构建（P2-43）：assets/规则 sha256/TVBox/手动缓存不在首帧主线程。 */
    suspend fun adaptersAsync(
        context: Context, safeMode: Boolean = StartupGuard.safeMode,
    ): List<SourceAdapter> =
        withContext(Dispatchers.IO) { adapters(context, safeMode) }

    /**
     * 构建全部适配器。safeMode（S 批启动安全模式）：只建内置源 +
     * 内置规则，跳过热更新规则包/TVBox/手动/导入源——上次启动在
     * 加载外部源时中断，本次先保证能进 App 删问题源。
     * 正常模式下每类外部源加载前推进 StartupGuard 阶段，
     * 崩溃后下次启动能定位是哪一类源出的问题。
     */
    fun adapters(context: Context, safeMode: Boolean = StartupGuard.safeMode):
        List<SourceAdapter> {
        val errors = mutableListOf<String>()
        if (safeMode) {
            errors += "安全模式：已跳过订阅/手动/导入源与热更新规则" +
                (StartupGuard.interruptedStage?.let { "（上次中断于「$it」）" } ?: "")
        }
        val manifests = runCatching { BuiltinSources.load(context) }
            .onFailure { errors += "内置源清单：${it.message}" }
            .getOrDefault(emptyList())
        if (!safeMode) StartupGuard.stage(context, "加载规则包")
        val rules = runCatching {
            DeclarativeAdapter.loadRules(context, builtinOnly = safeMode)
        }
            .onFailure { errors += "声明式规则：${it.message}" }
            .getOrDefault(emptyMap())
        // 主力源域名/参数外置（阶段三 + 批次I）：生效规则包的 domains
        // 与 profiles 在构建适配器前统一应用于 manifest（域名换池、
        // 适配器参数并进 options），代码/模板/规则源统一生效；
        // 安全模式跳过热更新包（与规则同纪律），无覆盖时 manifest 原样。
        val activePack = if (safeMode) null else runCatching {
            RulePack.activePack(context)
        }.getOrNull()
        val domainOverrides = activePack?.domains ?: emptyMap()
        val profileOverrides = activePack?.profiles ?: emptyMap()
        // 全局条目（批次J）：`_global.img_proxy` 下发图片反代地址，
        // 换 Worker 域名不用发版；缺省/安全模式 = 不启用，行为与接入前一致
        runCatching {
            com.yueying.player.data.ImageProxy.configure(
                profileOverrides[ProfileOverrides.GLOBAL_ID]?.get("img_proxy"))
        }
        // 用户删除的内置源（任务C 禁用名单）：正常/安全模式都过滤，
        // 安全模式只跳外部源、不把已删内置源放回来；恢复走管理页。
        val disabledBuiltin = runCatching {
            SourceDeletion.disabledBuiltinIds(context)
        }.getOrDefault(emptySet())
        val builtin = manifests.filter { it.enabled && it.id !in disabledBuiltin }
            .map {
                ProfileOverrides.applyTo(
                    DomainOverrides.applyTo(it, domainOverrides), profileOverrides)
            }
            .mapNotNull { manifest ->
                runCatching { buildAdapter(manifest, rules) }
                    .onFailure { errors += "${manifest.name}：${it.message}" }
                    .getOrNull()
            }
        // 外部源逐条构建防护：单个坏 manifest 的适配器构造抛错只丢该源，
        // 绝不拖垮整表（旧逻辑 tvbox/custom/localRules 未逐条 runCatching，
        // 一条坏源让全部源为空且守卫被清、安全模式永不触发）
        fun buildExternal(
            manifests: List<SourceManifest>,
            rulesFor: (SourceManifest) -> Map<String, kotlinx.serialization.json.JsonObject> =
                { emptyMap() },
        ): List<SourceAdapter> = manifests.mapNotNull { m ->
            runCatching { buildAdapter(m, rulesFor(m)) }
                .onFailure { errors += "${m.name}：${it.message}" }
                .getOrNull()
        }
        fun applyChallenge(list: List<SourceAdapter>): List<SourceAdapter> =
            list.also { l ->
                l.forEach { a -> runCatching { ChallengeStore.applyTo(context, a) } }
            }
        if (safeMode) {
            lastBuildErrors = errors
            return applyChallenge(builtin.distinctBy { it.manifest.id })
        }
        // TVBox 订阅导入的 MacCMS 站（本地缓存，启动即显示；刷新在首页异步进行）
        StartupGuard.stage(context, "加载 TVBox 订阅缓存")
        val tvbox = buildExternal(
            runCatching { TvBoxImport.loadCached(context) }
                .onFailure { errors += "TVBox 缓存：${it.message}" }
                .getOrDefault(emptyList()))
        // 用户手动添加的裸 MacCMS 源（本地持久化）
        StartupGuard.stage(context, "加载手动源")
        val custom = buildExternal(
            runCatching { CustomSources.load(context) }
                .onFailure { errors += "手动源：${it.message}" }
                .getOrDefault(emptyList()))
        // 规则编辑器自建源（M 批 #16）：本地规则并入声明式管线
        StartupGuard.stage(context, "加载本地规则源")
        val localEntries = runCatching { LocalRules.load(context) }
            .onFailure { errors += "本地规则源：${it.message}" }
            .getOrDefault(emptyList())
        val localRules = buildExternal(localEntries.map { it.manifest }) { m ->
            localEntries.firstOrNull { it.manifest.id == m.id }
                ?.let { mapOf(it.manifest.id to it.rule) } ?: emptyMap()
        }
        // Hentai-Park 插件源（成人限定，park- 前缀 fail-closed）：
        // 脚本落盘 filesDir，启动只读 manifest 不启 WebView；安全模式跳过。
        StartupGuard.stage(context, "加载 Park 插件")
        val park = runCatching {
            com.yueying.player.data.source.park.ParkPlugins.adapters(context)
                .map { GuardedAdapter(it) }
        }.onFailure { errors += "Park 插件：${it.message}" }
            .getOrDefault(emptyList())
        // 用户导入的 m3u/txt 播放列表源（本地索引，默认成人模式）
        StartupGuard.stage(context, "加载导入列表")
        val playlists = runCatching { PlaylistImport.load(context) }
            .onFailure { errors += "导入列表：${it.message}" }
            .getOrDefault(emptyList())
            .mapNotNull { p ->
                runCatching { GuardedAdapter(p) } // 出口校验（M 批 #19）
                    .onFailure { errors += "${p.manifest.name}：${it.message}" }
                    .getOrNull()
            }
        lastBuildErrors = errors
        // 黄豆 + 同库导入列表合并为一个入口（导入源 origin 命中黄豆镜像池）：
        // 统一剧集信息、签名线路优先、免费集直链兜底（见 HuangdouMergedAdapter）。
        // 未命中同库的导入列表保持独立源。
        val huangdou = builtin.firstOrNull { it.unwrap() is HuangdouAdapter }
            ?.unwrap() as? HuangdouAdapter
        val mergedPlaylists = if (huangdou == null) emptyList() else playlists.filter { pl ->
            val host = runCatching {
                java.net.URI(pl.manifest.baseUrls.firstOrNull() ?: "").host
            }.getOrNull()
            host != null && huangdou.manifest.baseUrls.any {
                runCatching { java.net.URI(it).host }.getOrNull() == host
            }
        }
        // 合并构造失败回退未合并列表，不拖垮整表
        val merged: List<SourceAdapter> = runCatching {
            if (huangdou != null && mergedPlaylists.isNotEmpty()) {
                builtin.map {
                    if (it.unwrap() === huangdou)
                        GuardedAdapter(HuangdouMergedAdapter(huangdou, mergedPlaylists.mapNotNull { it.unwrap() as? PlaylistAdapter }))
                    else it
                } + tvbox + custom + localRules + park +
                    playlists.filterNot { it in mergedPlaylists }
            } else {
                builtin + tvbox + custom + localRules + park + playlists
            }
        }.getOrElse { builtin + tvbox + custom + localRules + park + playlists }
        // 出口按 id 去重（P1-15）：同 id 源只留首个，防抽屉/分组 Lazy 重复键
        // 手动验证 Cookie 回填（M 批 #17）：重启后恢复已验证状态
        return applyChallenge(merged.distinctBy { it.manifest.id })
    }

    private fun buildAdapter(
        manifest: SourceManifest,
        rules: Map<String, kotlinx.serialization.json.JsonObject>,
    ): SourceAdapter? {
        val factoryKey = manifest.adapter ?: legacyFactoryKeys[manifest.id]
            ?: if (manifest.id in rules) "rule" else return null
        val options = manifest.options.ifEmpty {
            legacyMacCmsOptions[manifest.id] ?: emptyMap()
        }
        return when {
            factoryKey == "template:maccms" -> MacCmsAdapter(
                manifest,
                defaultType = options["defaultType"],
                apiPath = options["apiPath"] ?: "/api.php/provide/vod/",
            )
            // P2-22：JsonApi 配置在 manifest options（新源只加配置），
            // 代码 CONFIGS 只作旧清单兜底
            factoryKey == "template:jsonapi" ->
                JsonApiAdapter.fromManifest(manifest)
            // P2-21：RSS/Atom 模板，options 配 feedPath/categories 等；
            // 条目正文走 article()，能力并集 ARTICLE
            factoryKey == "template:rss" ->
                RssAdapter(manifest.withArticle())
            factoryKey == "rule" ->
                rules[manifest.id]?.let { DeclarativeAdapter(manifest, it) }
            factoryKey.startsWith("code:") ->
                codeFactories[factoryKey.removePrefix("code:")]?.invoke(manifest)
            else -> null // 未知工厂键：诊断页「未接入」可见，不静默造错适配器
        }?.let { GuardedAdapter(it) } // 出口校验统一包裹（M 批 #19）
    }

    /** 某订阅缓存的 TVBox 适配器（切换订阅时先显示缓存，再异步刷新）。 */
    fun cachedTvBox(
        context: Context,
        sub: TvBoxImport.Subscription = TvBoxImport.current(context),
    ): List<SourceAdapter> =
        runCatching { TvBoxImport.loadCached(context, sub) }
            .getOrDefault(emptyList()).distinctBy { it.id }
            .mapNotNull { m -> runCatching { buildAdapter(m, emptyMap()) }.getOrNull() }

    /** 异步刷新 TVBox 订阅，返回刷新后的 TVBox 适配器（失败保留该订阅缓存）。
     *  整订阅已被用户删除停用时直接返回空（启动自动刷新不复活已删
     *  订阅，任务C）；显式重新导入走 [refreshTvBoxFresh]。 */
    suspend fun refreshTvBox(
        context: Context,
        sub: TvBoxImport.Subscription = TvBoxImport.current(context),
    ): List<SourceAdapter> = tvBoxMutex.withLock {
        if (SourceDeletion.isTvBoxSubscriptionDeleted(context, sub.url)) {
            return@withLock emptyList()
        }
        // 不写启动守卫阶段：网络刷新是异步长任务（拉配置+逐站探测
        // 可达数分钟），不是启动砖机窗口；旧版写守卫且清守卫排在
        // 刷新后，刷新中退出下次必误报安全模式。刷新结果只落缓存，
        // 下次启动加载缓存那一步仍在守卫窗口内。
        val fresh = runCatchingCancellable { TvBoxImport.refresh(context, sub) }.getOrNull()
        // 刷新期间用户删了整订阅/单站：结果作废/再过滤，不复活已删源；
        // 刷新刚写回的缓存一并清掉，不留已删订阅站点残留
        if (SourceDeletion.isTvBoxSubscriptionDeleted(context, sub.url)) {
            runCatching { TvBoxImport.deleteSubscription(context, sub) }
            return@withLock emptyList()
        }
        val manifests = fresh?.takeIf { it.isNotEmpty() }
            ?: runCatching { TvBoxImport.loadCached(context, sub) }
                .getOrDefault(emptyList())
        SourceDeletion.filterTvBoxSites(context, sub.url, manifests)
            .distinctBy { it.id }
            .mapNotNull { m -> runCatching { buildAdapter(m, emptyMap()) }.getOrNull() }
    }

    /**
     * 切订阅专用：只认本次刷新成功且非空，失败/为空返回 null 不回退缓存，
     * 调用方据此决定是否落盘新订阅（P1-9，先验证后 setCurrent）。
     */
    suspend fun refreshTvBoxFresh(
        context: Context,
        sub: TvBoxImport.Subscription,
    ): List<SourceAdapter>? = tvBoxMutex.withLock {
        // 显式切换/重新导入不拦截整订阅删除标记（成功后 setCurrent
        // 清标记恢复）；单站黑名单仍过滤，逐站删除不复活
        runCatchingCancellable { TvBoxImport.refresh(context, sub) }.getOrNull()
            ?.let { SourceDeletion.filterTvBoxSites(context, sub.url, it) }
            ?.takeIf { it.isNotEmpty() }
            ?.distinctBy { it.id }
            ?.mapNotNull { m -> runCatching { buildAdapter(m, emptyMap()) }.getOrNull() }
    }

    fun allManifests(context: Context): List<SourceManifest> =
        runCatching { BuiltinSources.load(context) }.getOrDefault(emptyList())

    /** 已被用户删除（禁用名单）的内置源 manifest（管理页恢复列表；
     *  只列清单 enabled 的，下线源恢复了也不显示、不列）。 */
    fun deletedBuiltinManifests(context: Context): List<SourceManifest> {
        val disabled = runCatching { SourceDeletion.disabledBuiltinIds(context) }
            .getOrDefault(emptySet())
        if (disabled.isEmpty()) return emptyList()
        return allManifests(context).filter { it.enabled && it.id in disabled }
    }

    /** enabled=true 但无适配器/规则的内置源（诊断页「未接入」，不再静默丢弃，P1-12）。
     *  诊断页组合期调用，清单解析失败降级为空，绝不打崩恢复路径。 */
    fun unconnected(context: Context, adapters: List<SourceAdapter>): List<SourceManifest> =
        runCatching {
            val known = adapters.map { it.manifest.id }.toSet()
            // 用户已删内置源不算「未接入」（任务C）
            val disabled = SourceDeletion.disabledBuiltinIds(context)
            BuiltinSources.load(context).filter {
                it.enabled && it.id !in known && it.id !in disabled
            }
        }.getOrDefault(emptyList())

    /** 当前规则包版本（0 = 内置 assets 规则）。 */
    fun ruleVersion(context: Context): Int =
        runCatching { RulePack.activeVersion(context) }.getOrDefault(0)

    /**
     * 从 URL 热更新规则包（声明式规则 + 主力源域名覆盖）：sha256
     * 校验 + 逐源试解析，成功才启用，失败不切换（回滚到上一版）。
     * 返回新版本号，失败抛异常带原因。试解析只覆盖未禁用源，
     * 避免已下线源（如囧次元 403）拖垮整包。域名覆盖用该源真实
     * 适配器（应用新池后）在新域名上拉列表验证，非空才通过；
     * 无适配器的源返回 false（不可试，见 RulePack.update）。
     */
    suspend fun updateRules(
        context: Context, url: String, onProgress: ((String) -> Unit)? = null,
    ): Int {
        // 已删内置源不参与试解析：其新域名失效不该拖垮整包更新（任务C）
        val disabled = runCatching { SourceDeletion.disabledBuiltinIds(context) }
            .getOrDefault(emptySet())
        val manifests = BuiltinSources.load(context)
            .filter { it.enabled && it.id !in disabled }
        // 域名试解析构建适配器用的规则：内置 + 当前生效包（新包规则
        // 由 RulePack 规则试解析单独验，不在此预用未启用规则）
        val currentRules = runCatching {
            DeclarativeAdapter.loadRules(context)
        }.getOrDefault(emptyMap())
        return RulePack.update(context, url, manifests, onProgress) { effective ->
            val adapter = buildAdapter(effective, currentRules)
                ?: return@update false
            val page = adapter.list(
                com.yueying.player.domain.model.ListQuery(page = 1))
            if (page.items.isEmpty()) {
                throw IllegalArgumentException("新域名列表为空")
            }
            true
        }
    }

    /** 当前生效规则包域名覆盖的源 id 集（诊断页计数用；无包为空）。 */
    fun domainOverrideIds(context: Context): Set<String> =
        runCatching { RulePack.activePack(context)?.domains?.keys }
            .getOrNull() ?: emptySet()

    /** 当前生效规则包参数覆盖的源 id 集（诊断页计数用；无包为空）。 */
    fun profileOverrideIds(context: Context): Set<String> =
        runCatching { RulePack.activePack(context)?.profiles?.keys }
            .getOrNull() ?: emptySet()

    /**
     * 从本地文件导入规则包（批次I）：zip 容器或单 JSON 均可。
     * 校验与试解析纪律与 [updateRules] 完全一致（同一 [RulePack] 通道）。
     */
    suspend fun importRulesFromBytes(
        context: Context,
        bytes: ByteArray,
        onProgress: ((String) -> Unit)? = null,
    ): Int {
        val disabled = runCatching { SourceDeletion.disabledBuiltinIds(context) }
            .getOrDefault(emptySet())
        val manifests = BuiltinSources.load(context)
            .filter { it.enabled && it.id !in disabled }
        val currentRules = runCatching {
            DeclarativeAdapter.loadRules(context)
        }.getOrDefault(emptyMap())
        return RulePack.installFromBytes(context, bytes, manifests, onProgress) { effective ->
            val adapter = buildAdapter(effective, currentRules)
                ?: return@installFromBytes false
            val page = adapter.list(
                com.yueying.player.domain.model.ListQuery(page = 1))
            if (page.items.isEmpty()) {
                throw IllegalArgumentException("覆盖后列表为空")
            }
            true
        }
    }

    /** 手动回滚规则包到上一版（无上一版则回内置），返回回滚后版本号。 */
    fun rollbackRules(context: Context): Int = RulePack.rollback(context)
}
