package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.net.Http
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.SourceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 声明式规则包热更新（M2）。
 *
 * 包格式（单个 JSON 文件，托管在任意静态 URL）：
 * {
 *   "version": 3,
 *   "rules": { "heitao": { ...规则... }, "mxdm": { ...规则... } },
 *   "domains": { "huangdou": ["https://new-mirror.example", ...] },
 *   "sha256": "<规范化 JSON 的 SHA-256 十六进制>"
 * }
 * rules（声明式规则）与 domains（主力源域名覆盖池，阶段三，
 * 见 [DomainOverrides]/docs/DOMAIN_EXTERNALIZE.md）至少一段非空，
 * 可只带 domains 纯换域名。sha256 口径：无 domains（缺省/空对象）
 * 时为 rules 规范化 JSON（旧包兼容）；带 domains 时为
 * {"domains":...,"rules":...} 整体规范化 JSON（rules 缺省按 {}
 * 计），域名覆盖同受哈希与可选签名保护，不可单独篡改。
 * 规范化 JSON = 键排序、无空白、UTF-8，发布端可用
 * python: hashlib.sha256(json.dumps(obj, sort_keys=True,
 *   separators=(',',':'), ensure_ascii=False).encode()).hexdigest()
 *
 * 存储：filesDir/rules/current.json（生效）+ previous.json（回滚）。
 * assets/rules 为内置基线（version 0），本地包按源 id 覆盖同名规则，
 * 未覆盖的源继续用内置规则。
 *
 * 启用纪律：下载 → sha256 校验 → 版本须大于当前 → 结构校验 →
 * 逐源试解析（真实拉一次列表且非空）→ 全部通过才原子切换；
 * 任一步失败不切换，旧包继续生效（即回滚到上一版）。
 *
 * 签名（P1-12，可选签名、兼容旧包）：包可带
 *   "sigAlg":"ES256", "keyId":"<密钥标识>", "signature":"<Base64 DER 签名>"
 * 签名对象 = UTF-8 "yueying-rulepack-v1\n<version>\n<sha256hex>"，
 * 算法 ECDSA P-256 + SHA-256（Java SHA256withECDSA，minSdk 26 可用）。
 * 语义（无密钥分发渠道时的取舍，详见 files/RULEPACK_SIGNING.md）：
 *  - 无签名字段的旧包：照旧接受（sha256 只防损坏），不破坏存量托管；
 *  - 带签名的包：必须 keyId 命中 [RulePackKeys] 钉住的公钥且验签通过，
 *    无可信公钥/验签失败一律拒绝——不给「签了但没验」的假安全感；
 *  - 因此发布端要启用签名，先生成密钥对、把公钥 SPKI Base64 钉进
 *    [RulePackKeys] 随 App 发版，私钥只留发布机（不进仓库）。
 * 未签名包的缓解仍在 DeclarativeAdapter：规则 base/referer 须与
 * manifest 同域、Cookie 不发跨域、正则限长限复杂度；URL 只填可信托管。
 */
object RulePack {
    /** 字段链键（P2-21）：这些键的值按选择器规格校验 XPath/JSONPath/管道。 */
    private val SELECTOR_KEYS = setOf(
        "card", "selector", "title", "cover", "desc", "id", "subtitle",
        "label", "href", "jsonPath", "dataPath",
    )

    data class Pack(
        val version: Int,
        val rules: Map<String, JsonObject>,
        /** 是否带签名且已验签通过（无签名字段的旧包为 false）。 */
        val signed: Boolean = false,
        val keyId: String? = null,
        /** per-source 域名覆盖池（阶段三）；空 = 无覆盖，行为同旧包。 */
        val domains: Map<String, List<String>> = emptyMap(),
        /**
         * per-source 适配器参数覆盖（批次I）；空 = 无覆盖。
         * 键白名单见 [ProfileOverrides.ALLOWED_KEYS]，构建适配器时并入
         * manifest.options。
         */
        val profiles: Map<String, Map<String, String>> = emptyMap(),
    )

    /** 包大小上限：规则为声明式 JSON，5MB 足够；防损坏/恶意大文件读入 OOM。 */
    private const val MAX_PACK_BYTES = 5 * 1024 * 1024

    private fun dir(context: Context) = File(context.filesDir, "rules").apply { mkdirs() }
    private fun currentFile(context: Context) = File(dir(context), "current.json")
    private fun previousFile(context: Context) = File(dir(context), "previous.json")

    /** 读取并校验一个包文件；不存在/损坏/校验失败返回 null。 */
    private fun readPack(file: File): Pack? = runCatching {
        if (!file.exists() || file.length() > MAX_PACK_BYTES) return null
        parsePack(file.readText())
    }.getOrNull()

    /** 解析包文本并校验 sha256 + 结构；失败抛 IllegalArgumentException 带原因。 */
    fun parsePack(text: String): Pack {
        if (text.length > MAX_PACK_BYTES) {
            throw IllegalArgumentException("规则包过大（上限 5MB）")
        }
        val root = Json.parseToJsonElement(text).jsonObject
        val version = root["version"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: throw IllegalArgumentException("规则包缺少 version")
        // 内置基线为 v0：本地包 version<=0 不合法（恢复旧备份也不该
        // 出现），否则 activeVersion=0 与「用内置」无法区分、更新判定错乱
        if (version < 1) throw IllegalArgumentException("规则包 version 不合法：$version")
        // rules/domains 至少一段非空：纯域名包可不带 rules（阶段三），
        // 纯规则旧包不带 domains，两段皆空/皆缺拒绝
        val rulesObj = root["rules"]?.let { runCatching { it.jsonObject }.getOrNull() }
        if (root["rules"] != null && rulesObj == null) {
            throw IllegalArgumentException("规则包 rules 不是对象")
        }
        val domainsObj = root["domains"]
            ?.let { runCatching { it.jsonObject }.getOrNull() }
        if (root["domains"] != null && domainsObj == null) {
            throw IllegalArgumentException("规则包 domains 不是对象")
        }
        val profilesObj = root["profiles"]
            ?.let { runCatching { it.jsonObject }.getOrNull() }
        if (root["profiles"] != null && profilesObj == null) {
            throw IllegalArgumentException("规则包 profiles 不是对象")
        }
        val hasDomains = domainsObj?.isNotEmpty() == true
        val hasProfiles = profilesObj?.isNotEmpty() == true
        if (rulesObj.isNullOrEmpty() && !hasDomains && !hasProfiles) {
            throw IllegalArgumentException("规则包 rules/domains/profiles 均为空")
        }
        val expected = root["sha256"]?.jsonPrimitive?.contentOrNull?.lowercase()
            ?: throw IllegalArgumentException("规则包缺少 sha256")
        // sha256 口径三段式（向后兼容）：
        //  带 profiles -> canonical({domains, profiles, rules})  【批次I】
        //  仅带 domains -> canonical({domains, rules})           【阶段三】
        //  旧包        -> canonical(rules)                      【M2】
        // 只加字段不改旧口径：存量托管包不必重签、继续可用。
        val actual = when {
            hasProfiles -> sha256Hex(canonical(JsonObject(mapOf(
                "domains" to (domainsObj ?: JsonObject(emptyMap())),
                "profiles" to profilesObj!!,
                "rules" to (rulesObj ?: JsonObject(emptyMap())),
            ))))
            hasDomains -> sha256Hex(canonical(JsonObject(mapOf(
                "domains" to domainsObj!!,
                "rules" to (rulesObj ?: JsonObject(emptyMap())),
            ))))
            else -> sha256Hex(canonical(rulesObj!!))
        }
        if (actual != expected) throw IllegalArgumentException("规则包 sha256 校验失败")
        // 可选签名（P1-12）：有签名必验、无可信公钥必拒；无签名兼容旧包
        val signature = root["signature"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        val keyId = root["keyId"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        if (signature != null) {
            val alg = root["sigAlg"]?.jsonPrimitive?.contentOrNull
            if (alg != "ES256") {
                throw IllegalArgumentException("规则包签名算法不支持：$alg（仅 ES256）")
            }
            if (keyId == null || keyId !in RulePackKeys.trustedKeys) {
                throw IllegalArgumentException(
                    "规则包带签名但无可信公钥（keyId=$keyId），拒绝启用；" +
                        "钉公钥方法见 RULEPACK_SIGNING.md")
            }
            if (!verifySignature(version, expected, keyId, signature)) {
                throw IllegalArgumentException("规则包签名校验失败（keyId=$keyId）")
            }
        }
        val rules = (rulesObj ?: JsonObject(emptyMap())).mapValues { (id, el) ->
            val rule = runCatching { el.jsonObject }.getOrNull()
                ?: throw IllegalArgumentException("规则 $id 不是对象")
            validateRule(id, rule)
            rule
        }
        // 域名覆盖格式校验（https/池大小/host 合规，见 DomainOverrides）：
        // 任一条目不合规整包拒绝，与规则结构校验同一纪律
        val domains = if (hasDomains) DomainOverrides.parse(domainsObj!!)
            else emptyMap()
        // 适配器参数覆盖（键白名单/值长度/控制字符，见 ProfileOverrides）；
        // 同样任一条目不合规整包拒绝
        val profiles = if (hasProfiles) ProfileOverrides.parse(profilesObj!!)
            else emptyMap()
        return Pack(version, rules, signed = signature != null,
            keyId = keyId, domains = domains, profiles = profiles)
    }

    /** 结构校验：声明式引擎必需的 list/detail/play 三段齐全。 */
    private fun validateRule(id: String, rule: JsonObject) {
        for (section in listOf("list", "detail", "play")) {
            val obj = rule[section]?.let { runCatching { it.jsonObject }.getOrNull() }
                ?: throw IllegalArgumentException("规则 $id 缺少 $section")
            if (section == "list" && obj["path"] == null && obj["card"] == null) {
                throw IllegalArgumentException("规则 $id 的 list 缺少 path/card")
            }
        }
        // 字段级安全校验（P1-13）：正则限长限复杂度、path/cookie/base 限长，
        // 校验不过整包不启用（运行时 DeclarativeAdapter 还有同域/Cookie 闸兜底）。
        fun walk(el: JsonElement, key: String?) {
            when (el) {
                is JsonObject -> el.forEach { (k, v) -> walk(v, k) }
                is JsonArray -> el.forEach { walk(it, key) }
                is JsonPrimitive -> if (el.isString) {
                    val s = el.content
                    when (key) {
                        "idRegex", "playRegex" -> if (!DeclarativeAdapter.isSafeRegex(s))
                            throw IllegalArgumentException("规则 $id 的 $key 正则不合规（限长/复杂度）")
                        "path", "pagedPath", "base", "referer" ->
                            if (s.length > 2048)
                                throw IllegalArgumentException("规则 $id 的 $key 过长")
                        "cookie" -> if (s.length > 512)
                            throw IllegalArgumentException("规则 $id 的 cookie 过长")
                        "card", "selector" -> if (s.length > 256)
                            throw IllegalArgumentException("规则 $id 的 $key 选择器过长")
                    }
                    // P2-21：XPath/JSONPath/变换管道合法性（字段链键内），
                    // 不合规整包不启用，与正则同一纪律
                    if (key != null && key in SELECTOR_KEYS) {
                        if (s.length > 512)
                            throw IllegalArgumentException(
                                "规则 $id 的 $key 字段规格过长")
                        val (head, pipeline) =
                            FieldTransforms.splitPipeline(s)
                        FieldTransforms.validate(pipeline)?.let {
                            throw IllegalArgumentException(
                                "规则 $id 的 $key $it")
                        }
                        when {
                            head.startsWith("xpath:") ->
                                if (!XPathLite.isValid(
                                        head.removePrefix("xpath:")))
                                    throw IllegalArgumentException(
                                        "规则 $id 的 $key XPath 不合规")
                            head.startsWith("jsonpath:") ->
                                if (!JsonPath.isValid(
                                        head.removePrefix("jsonpath:")))
                                    throw IllegalArgumentException(
                                        "规则 $id 的 $key JSONPath 不合规")
                            JsonPath.isJsonPath(head) ->
                                if (!JsonPath.isValid(head))
                                    throw IllegalArgumentException(
                                        "规则 $id 的 $key JSONPath 不合规")
                        }
                    }
                }
                else -> Unit
            }
        }
        walk(rule, null)
    }

    // 生效包缓存（P2-43）：按两文件 mtime+length 失效，组合期反复读
    // ruleVersion 不再每次读文件算 sha256
    @Volatile private var cachedStamp: String? = null
    @Volatile private var cachedPack: Pack? = null

    private fun stamp(context: Context): String {
        val cur = currentFile(context); val prev = previousFile(context)
        return "${cur.lastModified()}/${cur.length()}/${prev.lastModified()}/${prev.length()}"
    }

    /** 当前生效包：current 损坏时自动回退 previous，再不行返回 null（用内置）。 */
    fun activePack(context: Context): Pack? {
        val stamp = stamp(context)
        if (stamp == cachedStamp) return cachedPack
        val pack = readPack(currentFile(context)) ?: readPack(previousFile(context))
        cachedStamp = stamp; cachedPack = pack
        return pack
    }

    fun activeVersion(context: Context): Int = activePack(context)?.version ?: 0

    /** 是否可回滚：有有效 previous，或有 current（回滚即删 current 回内置）。UI 据此禁用按钮。 */
    fun hasPrevious(context: Context): Boolean =
        readPack(previousFile(context)) != null || currentFile(context).exists()

    /** 原子写：tmp + fsync + rename，进程被杀不留半截包（P2-36）。 */
    private fun writeAtomic(file: File, text: String) {
        // tmp 名带唯一后缀：更新/恢复/回滚并发时共用同一 tmp 会互相写坏
        val tmp = File(file.parentFile,
            file.name + ".tmp-" + java.util.UUID.randomUUID())
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush(); out.fd.sync()
        }
        if (!tmp.renameTo(file)) { // 个别文件系统 rename 覆盖失败时兜底
            tmp.copyTo(file, overwrite = true); tmp.delete()
        }
    }

    /**
     * 从 URL 更新规则包。manifests 为允许试解析的源（已排除禁用源）；
     * 包内未知 id 的规则/域名覆盖直接丢弃不入库，试解析含列表+详情
     * 抽样、总时限 60s。成功返回新版本号；失败抛异常且不切换
     * （旧包继续生效）。
     *
     * [domainTrial] 为域名覆盖试解析（阶段三）：入参为已应用覆盖池
     * 的 manifest，返回 true=试解析通过、false=该源无适配器不可试
     * （未签名包丢弃该覆盖、签名包拒绝整包），试解析失败抛异常
     * 则整包不启用。包带 domains 而未提供 [domainTrial] 时拒绝
     * 启用——域名覆盖不许未经试解析生效（fail-closed）。
     * 同源同时带规则时由规则试解析覆盖（用应用覆盖后的 manifest），
     * 不再重复域名试解析。
     */
    suspend fun update(
        context: Context,
        url: String,
        manifests: List<SourceManifest>,
        onProgress: ((String) -> Unit)? = null,
        domainTrial: (suspend (SourceManifest) -> Boolean)? = null,
    ): Int {
        val resp = Http.get(url.trim())
        // zip 容器（批次I）：解包后拼回与单 JSON 包同构的文本，
        // sha256/签名/结构校验全部复用下面的 parsePack
        val text = if (RulePackBundle.isZip(resp.bodyBytes)) {
            RulePackBundle.unpack(resp.bodyBytes)
        } else resp.body
        return install(context, text, manifests, onProgress, domainTrial)
    }

    /**
     * 从本地文件（或任意字节）导入：zip 容器与单 JSON 都支持。
     * 安全模型不变：同一套 sha256/签名/结构校验 + 逐源真实试解析。
     */
    suspend fun installFromBytes(
        context: Context,
        bytes: ByteArray,
        manifests: List<SourceManifest>,
        onProgress: ((String) -> Unit)? = null,
        domainTrial: (suspend (SourceManifest) -> Boolean)? = null,
    ): Int {
        val text = if (RulePackBundle.isZip(bytes)) {
            RulePackBundle.unpack(bytes)
        } else String(bytes, Charsets.UTF_8)
        return install(context, text, manifests, onProgress, domainTrial)
    }

    /** 包文本落到生效位置（update / installFromBytes 共用）。 */
    private suspend fun install(
        context: Context,
        text: String,
        manifests: List<SourceManifest>,
        onProgress: ((String) -> Unit)?,
        domainTrial: (suspend (SourceManifest) -> Boolean)?,
    ): Int {
        val pack = parsePack(text)
        val current = activeVersion(context)
        if (pack.version <= current) {
            throw IllegalArgumentException("规则包版本 ${pack.version} 不高于当前 v$current，未更新")
        }
        // 未知 id 规则/域名覆盖丢弃不入库（P2-35）：将来同 id manifest
        // 出现不会自动激活未验规则/覆盖
        val byId = manifests.associateBy { it.id }
        val known = pack.rules.filterKeys { it in byId }
        var knownDomains = pack.domains.filterKeys { it in byId }
        var knownProfiles = pack.profiles.filterKeys { it in byId }
        // 签名包不裁剪（裁剪即破坏签名）：含未知 id 直接拒绝，
        // 发布端应只签当前清单已知的源；未签名包维持丢弃未知 id 的旧行为。
        if (pack.signed && (known.size != pack.rules.size ||
                knownDomains.size != pack.domains.size ||
                knownProfiles.size != pack.profiles.size)) {
            throw IllegalArgumentException(
                "签名规则包包含未知源条目 " +
                    "${(pack.rules.keys + pack.domains.keys + pack.profiles.keys) - byId.keys}，未更新")
        }
        if (known.isEmpty() && knownDomains.isEmpty() && knownProfiles.isEmpty()) {
            throw IllegalArgumentException(
                "规则包无已知源规则/域名/参数覆盖（未知 id 已丢弃），未更新")
        }
        if ((knownDomains.isNotEmpty() || knownProfiles.isNotEmpty()) && domainTrial == null) {
            throw IllegalArgumentException(
                "规则包带域名/参数覆盖但无试解析通道，拒绝启用，已回滚到 v$current")
        }
        // 试解析：逐源列表非空 + 首条 detail 抽样（标题可解析），任一失败整包不启用；
        // 总时限 60s 封顶，不串行挂数分钟（P2-35）
        val deadline = System.currentTimeMillis() + 60_000
        for ((index, entry) in known.entries.withIndex()) {
            val (id, rule) = entry
            // 同源带域名覆盖时规则试解析即在新域名上验（同域白名单随
            // manifest 换池），覆盖与规则一并通过才启用
            val manifest = DomainOverrides.applyTo(byId.getValue(id), knownDomains)
            onProgress?.invoke("试解析 $id（${index + 1}/${known.size}）")
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) {
                throw IllegalArgumentException("规则试解析总时限已到，已回滚到 v$current")
            }
            val adapter = DeclarativeAdapter(manifest, rule)
            val page = withTimeoutOrNull(minOf(15_000, remain)) {
                runCatchingCancellable { adapter.list(ListQuery(page = 1)) }
            }?.getOrElse {
                throw IllegalArgumentException("规则 $id 试解析失败：${it.message}，已回滚到 v$current")
            } ?: throw IllegalArgumentException("规则 $id 试解析超时，已回滚到 v$current")
            val first = page.items.firstOrNull()
                ?: throw IllegalArgumentException("规则 $id 试解析列表为空，已回滚到 v$current")
            val remain2 = deadline - System.currentTimeMillis()
            if (remain2 <= 0) {
                throw IllegalArgumentException("规则试解析总时限已到，已回滚到 v$current")
            }
            val detail = withTimeoutOrNull(minOf(15_000, remain2)) {
                runCatchingCancellable { adapter.detail(first.ref) }
            }?.getOrElse {
                throw IllegalArgumentException(
                    "规则 $id 详情试解析失败：${it.message}，已回滚到 v$current")
            } ?: throw IllegalArgumentException("规则 $id 详情试解析超时，已回滚到 v$current")
            if (detail.item.title.isBlank() || detail.item.title == first.ref.rawId ||
                detail.lines.all { it.episodes.isEmpty() }) {
                throw IllegalArgumentException(
                    "规则 $id 详情试解析无标题/剧集，已回滚到 v$current")
            }
        }
        // 域名/参数覆盖试解析（阶段三 + 批次I）：未被规则试解析覆盖的
        // 源逐源在「新域名池 + 新参数」上真实拉列表（domainTrial 由
        // SourceRegistry 注入，用该源真实适配器）；不可试（无适配器）
        // 未签名丢弃/签名拒绝，试解析失败/超时整包不启用。
        // 与规则试解析共用 60s 总时限。
        val coveredIds = (knownDomains.keys + knownProfiles.keys) - known.keys
        if (coveredIds.isNotEmpty()) {
            var untrialable = mutableSetOf<String>()
            for ((index, id) in coveredIds.withIndex()) {
                onProgress?.invoke(
                    "试解析覆盖 $id（${index + 1}/${coveredIds.size}）")
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) {
                    throw IllegalArgumentException(
                        "覆盖试解析总时限已到，已回滚到 v$current")
                }
                val effective = ProfileOverrides.applyTo(
                    DomainOverrides.applyTo(byId.getValue(id), knownDomains),
                    knownProfiles)
                val ok = withTimeoutOrNull(minOf(15_000, remain)) {
                    runCatchingCancellable { domainTrial!!(effective) }
                }?.getOrElse {
                    throw IllegalArgumentException(
                        "域名/参数覆盖 $id 试解析失败：${it.message}，" +
                            "已回滚到 v$current")
                } ?: throw IllegalArgumentException(
                    "域名/参数覆盖 $id 试解析超时，已回滚到 v$current")
                if (!ok) untrialable += id
            }
            if (untrialable.isNotEmpty()) {
                if (pack.signed) {
                    throw IllegalArgumentException(
                        "签名规则包覆盖含不可试解析源 $untrialable，未更新")
                }
                knownDomains = knownDomains.filterKeys { it !in untrialable }
                knownProfiles = knownProfiles.filterKeys { it !in untrialable }
                if (known.isEmpty() && knownDomains.isEmpty() &&
                    knownProfiles.isEmpty()) {
                    throw IllegalArgumentException(
                        "规则包覆盖均不可试解析，未更新")
                }
            }
        }
                knownDomains = knownDomains.filterKeys { it !in untrialable }
                if (known.isEmpty() && knownDomains.isEmpty()) {
                    throw IllegalArgumentException(
                        "规则包域名覆盖均不可试解析，未更新")
                }
            }
        }
                knownDomains = knownDomains.filterKeys { it !in untrialable }
                knownProfiles = knownProfiles.filterKeys { it !in untrialable }
            }
        }
        // 只落盘已知源规则/域名/参数覆盖（重算 sha256），未知 id 不进包
        // 签名包原文落盘（签名/字段原样保留，重启读包再验签）；
        // 未签名包只落已知条目并重算 sha256（无覆盖时与旧格式一致）。
        val stored = if (pack.signed) text else {
            val rulesJsonObj = JsonObject(known)
            val domainsJsonObj = JsonObject(knownDomains.mapValues { (_, pool) ->
                kotlinx.serialization.json.JsonArray(
                    pool.map { JsonPrimitive(it) })
            })
            val profilesJsonObj = JsonObject(knownProfiles.mapValues { (_, kv) ->
                JsonObject(kv.mapValues { (k, v) -> JsonPrimitive(v) })
            })
            when {
                // 带参数覆盖：三段共同参与哈希（与 parsePack 同口径）
                knownProfiles.isNotEmpty() -> {
                    val body = JsonObject(mapOf(
                        "domains" to domainsJsonObj,
                        "profiles" to profilesJsonObj,
                        "rules" to rulesJsonObj,
                    ))
                    "{\"version\":${pack.version}," +
                        "\"rules\":${canonical(rulesJsonObj)}," +
                        "\"domains\":${canonical(domainsJsonObj)}," +
                        "\"profiles\":${canonical(profilesJsonObj)}," +
                        "\"sha256\":\"${sha256Hex(canonical(body))}\"}"
                }
                knownDomains.isNotEmpty() -> {
                    val body = JsonObject(mapOf(
                        "domains" to domainsJsonObj,
                        "rules" to rulesJsonObj,
                    ))
                    "{\"version\":${pack.version}," +
                        "\"rules\":${canonical(rulesJsonObj)}," +
                        "\"domains\":${canonical(domainsJsonObj)}," +
                        "\"sha256\":\"${sha256Hex(canonical(body))}\"}"
                }
                else -> {
                    val rulesJson = canonical(rulesJsonObj)
                    "{\"version\":${pack.version},\"rules\":$rulesJson," +
                        "\"sha256\":\"${sha256Hex(rulesJson)}\"}"
                }
            }
        }
        // 原子切换：现包有效才降为 previous（坏包不污染 previous），新包 tmp+rename
        withContext(Dispatchers.IO) {
            val cur = currentFile(context)
            if (cur.exists()) {
                if (readPack(cur) != null) {
                    writeAtomic(previousFile(context), cur.readText())
                } else {
                    cur.delete() // current 已损坏：删除，不换进 previous
                }
            }
            writeAtomic(cur, stored)
        }
        // 主动失效缓存：同秒内更新且新旧包等长时 mtime+length 戳不变，
        // 只靠戳会继续用旧包（版本号却已报新）
        cachedStamp = null; cachedPack = null
        return pack.version
    }

    /** 备份导出（P0-1）：当前生效包原文，无本地包（用内置）返回 null。 */
    fun exportCurrent(context: Context): String? {
        val cur = currentFile(context)
        if (readPack(cur) != null) return cur.readText()
        val prev = previousFile(context)
        return if (readPack(prev) != null) prev.readText() else null
    }

    /**
     * 备份导入恢复（P0-1）：sha256+结构校验通过才启用（同 parsePack 纪律），
     * 不要求版本高于当前（换机恢复旧包是合法场景）；现包有效则降为 previous
     * 可回滚。返回恢复的版本号，校验失败抛异常且不切换。
     */
    fun restorePack(context: Context, text: String): Int {
        val pack = parsePack(text)
        val cur = currentFile(context)
        if (cur.exists() && readPack(cur) != null) {
            writeAtomic(previousFile(context), cur.readText())
        }
        writeAtomic(cur, text)
        cachedStamp = null; cachedPack = null
        return pack.version
    }

    /**
     * 手动回滚：current 与 previous 互换；无 previous 时删除 current 回到内置规则。
     * 返回回滚后的版本号（0 = 内置）。
     */
    fun rollback(context: Context): Int {
        val cur = currentFile(context); val prev = previousFile(context)
        val prevPack = readPack(prev)
        if (prevPack == null) {
            // previous 不存在/损坏：删坏包与 current 回内置，不把坏包互换进来
            cur.delete(); prev.delete()
            cachedStamp = null; cachedPack = null
            return 0
        }
        val curPack = readPack(cur)
        val prevText = prev.readText()
        if (curPack != null) {
            // 两包都有效才互换（可再回滚回来），原子写防半截
            val curText = cur.readText()
            writeAtomic(cur, prevText)
            writeAtomic(prev, curText)
        } else {
            // current 损坏/缺失：坏包删除不进 previous，previous 升为 current 后删 previous，
            // 再回滚即回内置，不会出现坏包来回换、最后删光的路径
            writeAtomic(cur, prevText)
            prev.delete()
        }
        cachedStamp = null; cachedPack = null
        return prevPack.version
    }

    /**
     * ES256 验签（纯函数，可离线测）：[signatureBase64] 为 DER 编码 ECDSA 签名，
     * 公钥取 [RulePackKeys] 中 keyId 对应的 SPKI Base64。任何异常都判失败。
     */
    fun verifySignature(
        version: Int, sha256Hex: String, keyId: String, signatureBase64: String,
        trustedKeys: Map<String, String> = RulePackKeys.trustedKeys,
    ): Boolean = runCatching {
        val spki = trustedKeys[keyId] ?: return false
        val publicKey = java.security.KeyFactory.getInstance("EC")
            .generatePublic(java.security.spec.X509EncodedKeySpec(
                java.util.Base64.getDecoder().decode(spki)))
        val verifier = java.security.Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey)
        verifier.update(signedPayload(version, sha256Hex))
        verifier.verify(java.util.Base64.getDecoder().decode(signatureBase64))
    }.getOrDefault(false)

    /** 签名对象：域分隔前缀 + 版本 + 规则哈希，防跨用途/降版本重放。 */
    fun signedPayload(version: Int, sha256Hex: String): ByteArray =
        "yueying-rulepack-v1\n$version\n${sha256Hex.lowercase()}"
            .toByteArray(Charsets.UTF_8)

    // ---- 规范化 JSON + SHA-256 ----

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 与 python json.dumps(sort_keys=True, separators=(',',':'), ensure_ascii=False) 对齐。 */
    fun canonical(el: JsonElement): String = when (el) {
        is JsonNull -> "null"
        is JsonObject -> el.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { "${quote(it.key)}:${canonical(it.value)}" }
        is JsonArray -> el.joinToString(",", "[", "]") { canonical(it) }
        is JsonPrimitive -> if (el.isString) quote(el.content) else el.content
    }

    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
}

/**
 * 规则包可信公钥（P1-12）：keyId -> EC P-256 公钥 SPKI 的 Base64。
 * 当前为空 = 尚未启用签名分发（不虚构公钥）：未签名旧包照旧可用，
 * 带签名的包会被拒绝。启用步骤见 files/RULEPACK_SIGNING.md：
 * 发布机生成密钥对 -> 公钥填到这里随 App 发版 -> 私钥离线保管、
 * 只在发布机签包。换钥时新增 keyId 并保留旧钥一版，旧包仍可验。
 */
object RulePackKeys {
    val trustedKeys: Map<String, String> = emptyMap()
    // 示例（勿直接启用示例值）：
    // val trustedKeys = mapOf("2026-01" to "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE...")
}
