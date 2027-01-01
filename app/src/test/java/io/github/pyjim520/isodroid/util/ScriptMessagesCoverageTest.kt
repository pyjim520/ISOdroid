package io.github.pyjim520.isodroid.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 离线回归：保证脚本错误文案的「映射 -> 中英文资源 -> 生产脚本字面量」三层不脱节。
 *
 * 纯 JVM 测试：不加载 Android 资源、不实例化 ScriptMessages，只读仓库明文文件，
 * 因此不需要 Robolectric，也不依赖编译出来的 R。
 *
 * 会判红的真实故障：
 *  1. ScriptMessages 新增了映射，但 strings.xml 或 values-zh-rCN 少了 key，或文案为空；
 *  2. 生产脚本新增/改写了用户可见的 "Error: ..." 字面量，却忘了在 ScriptMessages 里映射；
 *  3. 解析用的正则失效（条目数骤降），防止测试空转通过。
 */
class ScriptMessagesCoverageTest {

    // 相对于模块目录 app；locate() 兼容 user.dir 是模块目录、仓库根或其他层级。
    private val scriptMessagesPath = "src/main/java/io/github/pyjim520/isodroid/util/ScriptMessages.kt"
    private val stringsEnPath = "src/main/res/values/strings.xml"
    private val stringsZhPath = "src/main/res/values-zh-rCN/strings.xml"

    /**
     * 用户开启/关闭/挂载/弹出路径上的生产脚本，外加它们共同 source 的 gadget_common.sh
     * （bind_gadget / gadget_ensure_function 的错误就是从这条共享库冒出来的）。
     */
    private val scripts = listOf(
        "src/main/assets/scripts/turn_on_gadget.sh",
        "src/main/assets/scripts/turn_off_gadget.sh",
        "src/main/assets/scripts/eject_item.sh",
        "src/main/assets/scripts/mount_item.sh",
        "src/main/assets/scripts/force_eject_item.sh",
        "src/main/assets/scripts/pure_storage.sh",
        "src/main/assets/scripts/gadget_common.sh"
    )

    /**
     * 白名单：脚本里会 echo、但不会出现在用户可见失败路径上的底层诊断串。
     *
     * 当前为空：上面这些脚本里所有静态 "Error: ..." 字面量都已映射到用户可读文案。
     * 新增豁免必须写明原因；用户开启/关闭/挂载/弹出时会显示的消息不得豁免。
     */
    private val allowedInternalErrors: Set<String> = emptySet()

    /** pure_storage.sh 的 fail() 包装：`fail() { echo "Error: $1"; exit 1; }`，真实消息由调用点给出。 */
    private val failWrapperTemplate = "Error: \$1"

    /**
     * 含 $ 变量的模板不能整体进 exact 表，由 ScriptMessages.display 里的动态规则接管。
     * 每条锚点都必须仍存在于 ScriptMessages.kt 源码中（正则或 Prefixed 前缀）。
     */
    private val dynamicRuleAnchors = listOf(
        "Selection exceeds LUN limit",
        "still holds media",
        "flags did not take effect",
        "Error: Backing file not found: ",
        "Error: Could not set read-only flag on LUN ",
        "Error: Could not set cdrom flag on LUN ",
        "Error: Could not install ",
        "Error: Cannot bind UDC "
    )

    private val exactEntry = Regex("\"([^\"]+)\"\\s+to\\s+R\\.string\\.([A-Za-z0-9_]+)")
    private val prefixedEntry = Regex("Prefixed\\(\"([^\"]+)\",\\s*R\\.string\\.([A-Za-z0-9_]+)\\)")
    private val resourceRef = Regex("R\\.string\\.([A-Za-z0-9_]+)")
    private val echoError = Regex("echo\\s+\"(Error:[^\"]+)\"")
    private val failPreinstallError = Regex("fail_preinstall\\s+\"(Error:[^\"]+)\"")
    private val failCall = Regex("\\bfail\\s+\"([^\"]+)\"")

    /** 从当前工作目录往上/往下都试一遍，找不到就带着 user.dir 和尝试过的路径判红。 */
    private fun locate(relPath: String): File {
        val candidates = listOf(
            File(relPath),
            File("app/$relPath"),
            File("../$relPath"),
            File("../app/$relPath")
        )
        candidates.firstOrNull { it.isFile }?.let { return it }
        fail(
            "找不到 $relPath（user.dir=${File("").absolutePath}）；已尝试：" +
                candidates.joinToString(" | ") { it.absolutePath }
        )
        throw AssertionError("unreachable: $relPath")
    }

    private fun readText(relPath: String): String = locate(relPath).readText(Charsets.UTF_8)

    /** 用 JDK 自带解析器收集 `<string name="...">text</string>`，并关闭 DOCTYPE/外部实体。 */
    private fun parseStrings(relPath: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.isXIncludeAware = false
        factory.isExpandEntityReferences = false

        val nodes = factory.newDocumentBuilder()
            .parse(locate(relPath))
            .getElementsByTagName("string")

        val result = LinkedHashMap<String, String>()
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as Element
            result[element.getAttribute("name")] = element.textContent.trim()
        }
        return result
    }

    /** 解析 `exact` 表里的 `"Error: ..." to R.string.xxx` 精确映射。 */
    private fun parseExactEntries(source: String): Map<String, String> =
        exactEntry.findAll(source).associate { it.groupValues[1] to it.groupValues[2] }

    /** 解析 `prefixed` 表里的 `Prefixed("Error: ...", R.string.xxx)` 前缀规则。 */
    private fun parsePrefixedEntries(source: String): List<Pair<String, String>> =
        prefixedEntry.findAll(source).map { it.groupValues[1] to it.groupValues[2] }.toList()

    /**
     * 提取脚本里用户会看到的 Error 字面量：
     *  - `echo "Error: ..."` 直接输出；
     *  - `fail_preinstall "Error: ..."` 会经 `echo "$MESSAGE"` 输出；
     *  - `fail "..."`（pure_storage.sh）由 fail() 统一加上 `Error: ` 前缀。
     */
    private fun scriptErrorCandidates(relPath: String): Set<String> {
        val text = readText(relPath)
        val result = LinkedHashSet<String>()
        echoError.findAll(text).forEach { result += it.groupValues[1] }
        failPreinstallError.findAll(text).forEach { result += it.groupValues[1] }
        failCall.findAll(text).forEach { result += "Error: " + it.groupValues[1].trim() }
        return result
    }

    @Test
    fun bothLocalesDeclareTheSameStringNamesAndNoEmptyText() {
        val en = parseStrings(stringsEnPath)
        val zh = parseStrings(stringsZhPath)

        assertTrue(
            "EN strings.xml 解析到的 key 数量异常（解析器可能没读到文件）: ${en.size}",
            en.size >= 200
        )
        assertEquals("中英文 string name 集合必须一致", en.keys.sorted(), zh.keys.sorted())

        val empty = en.keys.filter { en[it].isNullOrBlank() || zh[it].isNullOrBlank() }
        assertTrue("以下 key 在中英文任一资源里文案为空: $empty", empty.isEmpty())
    }

    @Test
    fun scriptMessagesReferencesResolveInBothLocales() {
        val source = readText(scriptMessagesPath)
        val en = parseStrings(stringsEnPath)
        val zh = parseStrings(stringsZhPath)

        val refs = resourceRef.findAll(source).map { it.groupValues[1] }.toSet()
        assertTrue("ScriptMessages.kt 中 R.string 引用数量异常: ${refs.size}", refs.size >= 70)

        val missing = refs.filter { en[it].isNullOrBlank() || zh[it].isNullOrBlank() }
        assertTrue("ScriptMessages.kt 引用了缺失或为空的中英文资源: $missing", missing.isEmpty())
    }

    @Test
    fun exactMapEntriesAllHaveEnglishAndChineseText() {
        val source = readText(scriptMessagesPath)
        val exact = parseExactEntries(source)

        assertTrue("exact 映射条目数异常（正则可能失效）: ${exact.size}", exact.size >= 70)

        val en = parseStrings(stringsEnPath)
        val zh = parseStrings(stringsZhPath)
        val unresolved = exact.values.filter { en[it].isNullOrBlank() || zh[it].isNullOrBlank() }.distinct()
        assertTrue("exact 映射指向了缺失或为空的中英文资源: $unresolved", unresolved.isEmpty())
    }

    @Test
    fun reviewedUserVisibleScriptErrorsAreMappedToTheirResources() {
        val exact = parseExactEntries(readText(scriptMessagesPath))
        val en = parseStrings(stringsEnPath)
        val zh = parseStrings(stringsZhPath)

        val expected = mapOf(
            // 审查确认的四条
            "Error: Invalid read-only flag in selection" to "msg_err_invalid_ro_flag",
            "Error: Invalid cdrom flag in selection" to "msg_err_invalid_cdrom_flag",
            "Error: Selection argument count mismatch" to "msg_err_selection_args",
            "Error: No UDC controller found" to "msg_err_no_udc",
            // 同一轮扫描发现、位于用户开启/挂载路径上的三条
            "Error: Missing backing path in selection" to "msg_err_missing_backing",
            "Error: Could not set read-only flag" to "msg_err_set_ro_flag",
            "Error: Could not set CD-ROM flag" to "msg_err_set_cdrom_flag",
            // gadget_ensure_function 的失败，复用既有文案
            "Error: Cannot set up mass_storage (unbind first)" to "msg_err_setup_mass_storage"
        )

        expected.forEach { (message, resource) ->
            assertEquals("脚本错误串映射错误: $message", resource, exact[message])
            assertTrue("EN 缺少文案: $resource", !en[resource].isNullOrBlank())
            assertTrue("ZH 缺少文案: $resource", !zh[resource].isNullOrBlank())
        }
    }

    @Test
    fun userVisibleScriptErrorLiteralsAreAllMapped() {
        val source = readText(scriptMessagesPath)
        val exactKeys = parseExactEntries(source).keys
        val prefixed = parsePrefixedEntries(source)
        assertTrue("prefixed 规则数量异常: ${prefixed.size}", prefixed.size >= 5)

        val staticMessages = sortedSetOf<String>()
        val dynamicTemplates = sortedSetOf<String>()
        val uncovered = sortedMapOf<String, MutableSet<String>>()

        for (scriptPath in scripts) {
            val scriptName = File(scriptPath).name
            for (message in scriptErrorCandidates(scriptPath)) {
                if (message.contains('$')) {
                    // 含变量的动态拼接串交给动态规则，不按整串匹配。
                    dynamicTemplates += message
                    continue
                }
                staticMessages += message
                val covered = message in exactKeys || prefixed.any { (prefix, _) -> message.startsWith(prefix) }
                if (!covered && message !in allowedInternalErrors) {
                    uncovered.getOrPut(message) { sortedSetOf() }.add(scriptName)
                }
            }
        }

        assertTrue(
            "提取到的静态脚本错误串数量异常（正则可能失效）: ${staticMessages.size}",
            staticMessages.size >= 30
        )

        if (uncovered.isNotEmpty()) {
            val detail = uncovered.entries.joinToString("\n") { "  ${it.key}  <- ${it.value.joinToString()}" }
            fail(
                "以下用户可见脚本错误串未在 ScriptMessages.exact / prefixed 中映射，" +
                    "请补映射（或写明理由后加入 allowedInternalErrors）：\n$detail"
            )
        }

        val unhandledDynamic = dynamicTemplates.filterNot { template ->
            template == failWrapperTemplate || dynamicRuleAnchors.any { template.contains(it) }
        }
        assertTrue(
            "含变量的错误模板缺少 ScriptMessages 里的动态规则锚点: $unhandledDynamic",
            unhandledDynamic.isEmpty()
        )

        val missingAnchors = dynamicRuleAnchors.filterNot { source.contains(it) }
        assertTrue(
            "ScriptMessages.kt 缺少动态规则锚点（动态错误会回退成英文原文）: $missingAnchors",
            missingAnchors.isEmpty()
        )
    }
}
