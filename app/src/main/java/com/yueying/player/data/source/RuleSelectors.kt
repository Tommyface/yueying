package com.yueying.player.data.source

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLDecoder

/**
 * 规则选择器扩展（P2-21）：JSONPath / XPath 子集 + 字段变换管道。
 *
 * 此前声明式规则只有 CSS 选择器链 + 正则，补全 URL、解码、截取等字段
 * 处理散落在各适配器里。本文件把三件事收编为纯函数，供声明式规则
 * （DeclarativeAdapter）、JsonApi 模板与 RSS 模板共用，可离线单测：
 *
 * 1. [JsonPath]：轻量 JSONPath 子集（不引第三方库，立项 §3 的
 *    「JSONPath 轻量实现」）：`$`、`.name`、`['name']`、`[n]`（负数
 *    从尾）、`[*]`、`..name` 递归下降、`[?(@.field=='v')]` 等值过滤。
 *    `.name` 作用于数组时映射每个元素（与主流 JSONPath 一致）。
 * 2. [XPathLite]：XPath 子集，作用于 Jsoup DOM：`//tag`、`/tag`、
 *    `.//tag`、`*`，谓词 `[@a='v']`、`[@a]`、`[contains(@a,'v')]`、
 *    `[contains(text(),'v')]`、`[n]`（同父第 n 个），末步 `/@attr`
 *    或 `/text()` 取字符串。函数/轴/并集等完整 XPath 不支持。
 * 3. [FieldTransforms]：字段变换管道。字段规格 = 选择器 + 可选管道，
 *    管道以 `|>` 分隔（CSS 的 `|=` 属性运算符不受影响），如
 *    `img@data-src|>absUrl`、`$.title|>trim|>stripPrefix(【)`、
 *    `a@href|>regexExtract(/detail/(\d+)/)`。
 *
 * 安全纪律与规则正则一致（P1-13）：选择器/管道限长，管道里的正则
 * 必须过 [DeclarativeAdapter.isSafeRegex]，不过则该变换跳过（不抛错
 * 拖垮整源）；规则包校验（RulePack）另有整包拦截。
 */
object JsonPath {

    private sealed interface Step {
        data class Child(val name: String) : Step
        data class Index(val index: Int) : Step
        data object Wildcard : Step
        data class Recursive(val name: String) : Step
        data class Filter(val field: String, val value: String) : Step
    }

    /** 结果上限：防 `..` / `[*]` 在大 JSON 上爆炸。 */
    private const val MAX_RESULTS = 1000

    fun isJsonPath(spec: String): Boolean {
        val s = spec.trim()
        return s == "$" || s.startsWith("$.") || s.startsWith("$[") ||
            s.startsWith("$..")
    }

    fun isValid(expr: String): Boolean =
        expr.length in 1..256 && parse(expr) != null

    private fun parse(expr: String): List<Step>? {
        val s = expr.trim()
        if (!s.startsWith("$")) return null
        val steps = mutableListOf<Step>()
        var i = 1
        while (i < s.length) {
            when {
                s.startsWith("..", i) -> {
                    i += 2
                    val name = readName(s, i) ?: return null
                    steps += Step.Recursive(name.first)
                    i = name.second
                }
                s[i] == '.' -> {
                    i++
                    if (i < s.length && s[i] == '*') {
                        steps += Step.Wildcard
                        i++
                    } else {
                        val name = readName(s, i) ?: return null
                        steps += Step.Child(name.first)
                        i = name.second
                    }
                }
                s[i] == '[' -> {
                    val close = findCloseBracket(s, i) ?: return null
                    val inner = s.substring(i + 1, close).trim()
                    steps += parseBracket(inner) ?: return null
                    i = close + 1
                }
                else -> return null
            }
        }
        return steps
    }

    /** 字段名：字母/数字/下划线/连字符/中文等非分隔符连续段。 */
    private fun readName(s: String, start: Int): Pair<String, Int>? {
        var i = start
        while (i < s.length && s[i] != '.' && s[i] != '[' && s[i] != ']') i++
        val name = s.substring(start, i).trim()
        return if (name.isEmpty()) null else name to i
    }

    private fun findCloseBracket(s: String, open: Int): Int? {
        var quote: Char? = null
        for (i in open + 1 until s.length) {
            val c = s[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '\'' || c == '"' -> quote = c
                c == ']' -> return i
            }
        }
        return null
    }

    private fun parseBracket(inner: String): Step? = when {
        inner == "*" -> Step.Wildcard
        inner.toIntOrNull() != null -> Step.Index(inner.toInt())
        inner.length >= 2 &&
            ((inner.first() == '\'' && inner.last() == '\'') ||
                (inner.first() == '"' && inner.last() == '"')) ->
            Step.Child(inner.substring(1, inner.length - 1))
        inner.startsWith("?(") && inner.endsWith(")") -> {
            // [?(@.field=='v')] / [?(@.field==123)]
            val body = inner.substring(2, inner.length - 1).trim()
            val m = Regex("""@\.([^\s=]+)\s*==\s*(.+)""").matchEntire(body)
                ?: return null
            val raw = m.groupValues[2].trim()
            val value = if (raw.length >= 2 &&
                ((raw.first() == '\'' && raw.last() == '\'') ||
                    (raw.first() == '"' && raw.last() == '"'))
            ) raw.substring(1, raw.length - 1) else raw
            Step.Filter(m.groupValues[1], value)
        }
        else -> null
    }

    /** 求值；表达式不合规返回空表（字段失效，不抛错）。 */
    fun eval(root: JsonElement, expr: String): List<JsonElement> {
        val steps = parse(expr) ?: return emptyList()
        var current = listOf(root)
        for (step in steps) {
            val next = mutableListOf<JsonElement>()
            for (el in current) {
                when (step) {
                    is Step.Child -> when (el) {
                        is JsonObject -> el[step.name]?.let { next += it }
                        is JsonArray -> el.forEach { child ->
                            (child as? JsonObject)?.get(step.name)
                                ?.let { next += it }
                        }
                        else -> Unit
                    }
                    is Step.Index -> (el as? JsonArray)?.let { arr ->
                        val idx = if (step.index < 0) {
                            arr.size + step.index
                        } else step.index
                        arr.getOrNull(idx)?.let { next += it }
                    }
                    Step.Wildcard -> when (el) {
                        is JsonArray -> next.addAll(el)
                        is JsonObject -> next.addAll(el.values)
                        else -> Unit
                    }
                    is Step.Recursive -> collectRecursive(el, step.name, next)
                    is Step.Filter -> {
                        val candidates = (el as? JsonArray)?.toList()
                            ?: listOf(el)
                        candidates.forEach { cand ->
                            val v = (cand as? JsonObject)?.get(step.field)
                                ?.let { scalar(it) }
                            if (v == step.value) next += cand
                        }
                    }
                }
                if (next.size >= MAX_RESULTS) break
            }
            current = next.take(MAX_RESULTS)
            if (current.isEmpty()) break
        }
        return current
    }

    private fun collectRecursive(
        root: JsonElement,
        name: String,
        out: MutableList<JsonElement>,
    ) {
        // 迭代栈防深层 JSON 递归爆栈；先序与文档顺序一致
        val stack = ArrayDeque<JsonElement>()
        stack.addLast(root)
        while (stack.isNotEmpty() && out.size < MAX_RESULTS) {
            when (val el = stack.removeLast()) {
                is JsonObject -> {
                    el[name]?.let { out += it }
                    // 逆序入栈保持文档顺序
                    el.values.reversed().forEach { stack.addLast(it) }
                }
                is JsonArray -> el.reversed().forEach { stack.addLast(it) }
                else -> Unit
            }
        }
    }

    /** 标量转字符串：字符串/数字/布尔取内容，null/对象/数组为 null。 */
    fun scalar(el: JsonElement): String? = when (el) {
        is JsonNull -> null
        is JsonPrimitive -> el.contentOrNull
        else -> null
    }

    /** 首个标量结果（字段取值常用形态）。 */
    fun firstString(root: JsonElement, expr: String): String? =
        eval(root, expr).firstNotNullOfOrNull { scalar(it) }
            ?.takeIf { it.isNotBlank() }
}

/**
 * XPath 子集（见文件头）。选择器在规则里写 `xpath://div[@class='item']//a/@href`，
 * 前缀由调用方剥掉后传入本对象。
 */
object XPathLite {

    private data class Step(
        val descendant: Boolean,
        val tag: String,
        val predicates: List<Predicate>,
    )

    private sealed interface Predicate {
        data class AttrEquals(val attr: String, val value: String) : Predicate
        data class AttrExists(val attr: String) : Predicate
        data class AttrContains(val attr: String, val value: String) : Predicate
        data class TextContains(val value: String) : Predicate
        data class Position(val index: Int) : Predicate
    }

    fun isValid(expr: String): Boolean =
        expr.length in 1..256 && parse(expr) != null

    /** 末步为 /@attr 或 /text() 时返回 (元素表达式, 取值方式)。 */
    private fun splitTail(expr: String): Pair<String, String?> {
        val s = expr.trim()
        val attr = Regex("""/@([\w:.-]+)$""").find(s)
        if (attr != null) {
            return s.substring(0, attr.range.first) to "@" + attr.groupValues[1]
        }
        if (s.endsWith("/text()")) {
            return s.removeSuffix("/text()") to "text()"
        }
        return s to null
    }

    private fun parse(expr: String): List<Step>? {
        var s = splitTail(expr).first.trim()
        if (s.startsWith(".")) s = s.substring(1)
        if (s.isEmpty()) return null
        val steps = mutableListOf<Step>()
        var i = 0
        var descendant = false
        if (s.startsWith("//")) {
            descendant = true
            i = 2
        } else if (s.startsWith("/")) {
            i = 1
        }
        while (i < s.length) {
            // 读一步：到下一个深度 0 的 '/' 为止（谓词内可含 '/'）
            var depth = 0
            var quote: Char? = null
            var j = i
            while (j < s.length) {
                val c = s[j]
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '\'' || c == '"' -> quote = c
                    c == '[' -> depth++
                    c == ']' -> depth--
                    c == '/' && depth == 0 -> break
                }
                j++
            }
            val raw = s.substring(i, j).trim()
            if (raw.isEmpty()) return null
            steps += parseStep(descendant, raw) ?: return null
            descendant = false
            if (j < s.length) {
                if (s.startsWith("//", j)) {
                    descendant = true
                    i = j + 2
                } else {
                    i = j + 1
                }
                if (i >= s.length) return null
            } else {
                i = j
            }
        }
        return if (steps.isEmpty()) null else steps
    }

    private fun parseStep(descendant: Boolean, raw: String): Step? {
        val bracket = raw.indexOf('[')
        val tag = (if (bracket < 0) raw else raw.substring(0, bracket)).trim()
        if (tag.isEmpty() || !tag.all { it.isLetterOrDigit() || it in "_-*:" }) {
            return null
        }
        val predicates = mutableListOf<Predicate>()
        var rest = if (bracket < 0) "" else raw.substring(bracket)
        while (rest.isNotEmpty()) {
            if (!rest.startsWith("[")) return null
            var depth = 0
            var quote: Char? = null
            var end = -1
            for (k in rest.indices) {
                val c = rest[k]
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '\'' || c == '"' -> quote = c
                    c == '[' -> depth++
                    c == ']' -> {
                        depth--
                        if (depth == 0) {
                            end = k
                            break
                        }
                    }
                }
            }
            if (end < 0) return null
            predicates += parsePredicate(rest.substring(1, end).trim())
                ?: return null
            rest = rest.substring(end + 1).trim()
        }
        return Step(descendant, tag.lowercase(), predicates)
    }

    private fun unquote(raw: String): String? {
        val s = raw.trim()
        return if (s.length >= 2 &&
            ((s.first() == '\'' && s.last() == '\'') ||
                (s.first() == '"' && s.last() == '"'))
        ) s.substring(1, s.length - 1) else null
    }

    private fun parsePredicate(body: String): Predicate? {
        body.toIntOrNull()?.let {
            return if (it >= 1) Predicate.Position(it) else null
        }
        Regex("""position\(\)\s*=\s*(\d+)""").matchEntire(body)?.let {
            val n = it.groupValues[1].toInt()
            return if (n >= 1) Predicate.Position(n) else null
        }
        Regex("""contains\(\s*@([\w:.-]+)\s*,\s*(.+)\)""").matchEntire(body)
            ?.let { m ->
                val v = unquote(m.groupValues[2]) ?: return null
                return Predicate.AttrContains(m.groupValues[1], v)
            }
        Regex("""contains\(\s*text\(\)\s*,\s*(.+)\)""").matchEntire(body)
            ?.let { m ->
                val v = unquote(m.groupValues[1]) ?: return null
                return Predicate.TextContains(v)
            }
        Regex("""@([\w:.-]+)\s*=\s*(.+)""").matchEntire(body)?.let { m ->
            val v = unquote(m.groupValues[2]) ?: return null
            return Predicate.AttrEquals(m.groupValues[1], v)
        }
        Regex("""@([\w:.-]+)""").matchEntire(body)?.let {
            return Predicate.AttrExists(it.groupValues[1])
        }
        return null
    }

    /** 选元素；表达式不合规返回空表。 */
    fun select(root: Element, expr: String): List<Element> {
        val steps = parse(expr) ?: return emptyList()
        var current = listOf(root)
        for (step in steps) {
            val candidates = mutableListOf<Element>()
            for (el in current) {
                val pool = if (step.descendant) {
                    el.getAllElements()
                } else {
                    el.children()
                }
                pool.forEach { cand ->
                    if (step.tag == "*" ||
                        cand.tagName().equals(step.tag, ignoreCase = true)
                    ) {
                        candidates += cand
                    }
                }
            }
            var filtered = candidates.distinct()
            for (pred in step.predicates) {
                filtered = when (pred) {
                    is Predicate.AttrEquals -> filtered.filter {
                        it.attr(pred.attr) == pred.value
                    }
                    is Predicate.AttrExists -> filtered.filter {
                        it.hasAttr(pred.attr)
                    }
                    is Predicate.AttrContains -> filtered.filter {
                        it.attr(pred.attr).contains(pred.value)
                    }
                    is Predicate.TextContains -> filtered.filter {
                        it.ownText().contains(pred.value) ||
                            it.text().contains(pred.value)
                    }
                    is Predicate.Position -> {
                        // 同父第 n 个（XPath 位置谓词语义）
                        val keep = filtered.groupBy { it.parent() }
                            .values.mapNotNull { it.getOrNull(pred.index - 1) }
                            .toSet()
                        filtered.filter { it in keep }
                    }
                }
            }
            current = filtered
            if (current.isEmpty()) break
        }
        return current
    }

    /** 选字符串：末步 /@attr 取属性、/text() 或无尾缀取元素文本。 */
    fun selectStrings(root: Element, expr: String): List<String> {
        val tail = splitTail(expr).second
        return select(root, expr).mapNotNull { el ->
            val v = when {
                tail == null || tail == "text()" -> el.text()
                tail.startsWith("@") -> el.attr(tail.substring(1))
                else -> el.text()
            }
            v.trim().takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * 字段变换管道（P2-21）：把此前散点的补全 URL / 正则截取 / encrypt
 * 解码收编为可组合的声明式变换。规格 `选择器|>变换|>变换(参数)`，
 * 参数可含逗号；双参变换以 `=>` 分隔（如 `replace(旧=>新)`、
 * `regexReplace(\s+=> )` 的替换串首尾空格会被 trim，需要空格时
 * 用 `regexReplace(\s+=>_)` 之类占位再 replace，或改用 strip 类）。
 *
 * 变换清单：trim / lower / upper / stripHtml / htmlUnescape /
 * urlDecode / base64Decode / encryptDecode(1|2) / absUrl /
 * regexExtract(正则) / regexExtract(正则=>组号) /
 * regexReplace(正则=>替换) / replace(旧=>新) / stripPrefix(x) /
 * stripSuffix(x) / prefix(x) / suffix(x) / splitFirst(分隔) /
 * splitLast(分隔) / firstUrl / default(x)。
 * 未知变换运行时跳过（向前兼容），规则包校验时整包拦截。
 */
object FieldTransforms {

    val KNOWN: Set<String> = setOf(
        "trim", "lower", "upper", "stripHtml", "htmlUnescape",
        "urlDecode", "base64Decode", "encryptDecode", "absUrl",
        "regexExtract", "regexReplace", "replace", "stripPrefix",
        "stripSuffix", "prefix", "suffix", "splitFirst", "splitLast",
        "firstUrl", "default",
    )

    /** 拆管道：返回 (选择器, 变换列表)。无管道时变换为空。 */
    fun splitPipeline(spec: String): Pair<String, List<String>> {
        val parts = spec.split("|>").map { it.trim() }
        return (parts.firstOrNull() ?: "") to parts.drop(1).filter {
            it.isNotEmpty()
        }
    }

    private fun nameOf(transform: String): String =
        transform.substringBefore('(').trim()

    private fun argOf(transform: String): String? {
        val open = transform.indexOf('(')
        if (open < 0 || !transform.endsWith(")")) return null
        return transform.substring(open + 1, transform.length - 1)
    }

    /** 校验管道（规则包整包拦截用）：返回错误说明，合规为 null。 */
    fun validate(pipeline: List<String>): String? {
        for (t in pipeline) {
            val name = nameOf(t)
            if (name !in KNOWN) return "未知字段变换 $name"
            if (t.length > 512) return "字段变换 $name 过长"
            if (name == "regexExtract" || name == "regexReplace") {
                val arg = argOf(t) ?: return "字段变换 $name 缺参数"
                val pattern = arg.substringBefore("=>").trim()
                if (!DeclarativeAdapter.isSafeRegex(pattern)) {
                    return "字段变换 $name 正则不合规（限长/复杂度）"
                }
            }
        }
        return null
    }

    /**
     * 依次应用变换。value 为空时只有 default 生效；结果空白返回 null
     * （与选择器链「取首个非空」语义对齐）。
     */
    fun apply(
        value: String?,
        pipeline: List<String>,
        baseUrl: String,
    ): String? {
        var current = value?.trim()?.takeIf { it.isNotEmpty() }
        for (t in pipeline) {
            val name = nameOf(t)
            val arg = argOf(t)
            if (current == null) {
                if (name == "default" && !arg.isNullOrBlank()) {
                    current = arg.trim()
                }
                continue
            }
            val v: String = current ?: continue
            current = when (name) {
                "trim" -> v.trim()
                "lower" -> v.lowercase()
                "upper" -> v.uppercase()
                "stripHtml" -> Jsoup.parse(v).text()
                "htmlUnescape" -> Parser.unescapeEntities(v, false)
                "urlDecode" -> runCatching {
                    URLDecoder.decode(v, "UTF-8")
                }.getOrDefault(v)
                "base64Decode" -> runCatching {
                    String(java.util.Base64.getMimeDecoder().decode(v),
                        Charsets.UTF_8)
                }.getOrDefault(v)
                // MacCMS encrypt 语义：1=URLDecode，2=Base64+URLDecode
                "encryptDecode" -> when (arg?.trim()) {
                    "1" -> runCatching {
                        URLDecoder.decode(v, "UTF-8")
                    }.getOrDefault(v)
                    "2" -> runCatching {
                        URLDecoder.decode(
                            String(java.util.Base64.getMimeDecoder()
                                .decode(v), Charsets.UTF_8), "UTF-8")
                    }.getOrDefault(v)
                    else -> v
                }
                "absUrl" -> absUrl(v, baseUrl)
                "regexExtract" -> {
                    val pattern = arg?.substringBefore("=>")?.trim()
                    val group = arg?.substringAfter("=>", "")
                        ?.trim()?.toIntOrNull() ?: 1
                    val regex = pattern?.let {
                        DeclarativeAdapter.safeRegex(it)
                    }
                    // 非法正则/组号只跳过该变换，保留原值，
                    // 不抛 PatternSyntaxException 拖垮整源
                    runCatching {
                        regex?.find(v.take(4096))?.groupValues
                            ?.getOrNull(group)
                    }.getOrNull() ?: v
                }
                "regexReplace" -> {
                    val pattern = arg?.substringBefore("=>")?.trim()
                    val replacement = arg?.substringAfter("=>", "")
                        ?.trim() ?: ""
                    val regex = pattern?.let {
                        DeclarativeAdapter.safeRegex(it)
                    }
                    // 替换串 $ 组引用非法/越界时 replace 抛
                    // IllegalArgumentException：降级保留原值
                    if (regex == null) v else runCatching {
                        v.replace(regex, replacement)
                    }.getOrDefault(v)
                }
                "replace" -> {
                    val from = arg?.substringBefore("=>")?.trim()
                    val to = arg?.substringAfter("=>", "")?.trim() ?: ""
                    if (from.isNullOrEmpty()) v else v.replace(from, to)
                }
                "stripPrefix" -> arg?.let { v.removePrefix(it) } ?: v
                "stripSuffix" -> arg?.let { v.removeSuffix(it) } ?: v
                "prefix" -> (arg ?: "") + v
                "suffix" -> v + (arg ?: "")
                "splitFirst" -> arg?.takeIf { it.isNotEmpty() }
                    ?.let { v.substringBefore(it) } ?: v
                "splitLast" -> arg?.takeIf { it.isNotEmpty() }
                    ?.let { v.substringAfterLast(it) } ?: v
                "firstUrl" -> Regex("""https?://[^\s"'<>]+""")
                    .find(v)?.value ?: v
                "default" -> v
                else -> v // 未知变换跳过（规则包校验另行拦截）
            }.trim().takeIf { it.isNotEmpty() }
        }
        return current
    }

    /** 相对 URL 补全（原 DeclarativeAdapter.abs 的共用版）。 */
    fun absUrl(url: String, baseUrl: String): String {
        val u = url.trim()
        return when {
            u.startsWith("http://") || u.startsWith("https://") ||
                u.startsWith("data:") -> u
            u.startsWith("//") -> {
                val scheme = baseUrl.substringBefore("://", "https")
                "$scheme:$u"
            }
            baseUrl.isBlank() -> u
            u.startsWith("/") -> originOf(baseUrl) + u
            else -> baseUrl.trimEnd('/') + "/" + u
        }
    }

    private fun originOf(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return url.trimEnd('/')
        val pathStart = url.indexOf('/', schemeEnd + 3)
        return if (pathStart < 0) url else url.substring(0, pathStart)
    }
}

/**
 * JSON 字段取值：规格可为普通字段名（`coverUrl`）、JSONPath
 * （`$.cover.url`、`$..url`），均可带变换管道。链式规格取首个非空。
 */
fun pickJsonField(
    root: JsonElement,
    specs: List<String>,
    baseUrl: String,
): String? {
    for (spec in specs) {
        if (spec.length > 512) continue
        val (head, pipeline) = FieldTransforms.splitPipeline(spec)
        val raw = when {
            head.isBlank() -> null
            JsonPath.isJsonPath(head) -> JsonPath.firstString(root, head)
            else -> (root as? JsonObject)?.get(head)
                ?.let { JsonPath.scalar(it) }
        }
        FieldTransforms.apply(raw, pipeline, baseUrl)?.let { return it }
    }
    return null
}

/**
 * JSON 数组定位：规格为 JSONPath（`$.data.items[*]` 或 `$.data.items`，
 * 结果为数组时展开元素、为多值时直接用）或旧式点路径
 * （`data.page.items`，段可为数字下标）。JsonApi/声明式 JSON 规则共用。
 */
fun jsonArrayAt(root: JsonElement, spec: String): List<JsonElement> {
    val s = spec.trim()
    if (s.isEmpty()) return emptyList()
    if (JsonPath.isJsonPath(s)) {
        val results = JsonPath.eval(root, s)
        return when {
            results.size == 1 && results[0] is JsonArray ->
                (results[0] as JsonArray).toList()
            else -> results
        }
    }
    var current: JsonElement? = root
    for (key in s.split('.')) {
        current = when (val el = current) {
            is JsonObject -> el[key]
            is JsonArray -> key.toIntOrNull()?.let { el.getOrNull(it) }
            else -> null
        } ?: return emptyList()
    }
    return (current as? JsonArray)?.toList() ?: emptyList()
}
