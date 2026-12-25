package com.kingzcheung.xime.plugin.core.lua

import com.kingzcheung.xime.plugin.core.config.PluginConfigStore
import com.kingzcheung.xime.plugin.core.lua.rime.RimeFileEntry
import com.kingzcheung.xime.plugin.core.lua.rime.RimeFolderEntry
import com.kingzcheung.xime.plugin.core.lua.rime.RimeHostApi
import com.kingzcheung.xime.plugin.core.lua.rime.RimeSchemaInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.jse.JsePlatform
import java.io.File

/**
 * 输入增强插件 main.lua + capabilities.rime 的集成测试（LuaJ 沙箱 + 内存 Rime 宿主机）。
 *
 * 插件工作区与本仓库同级（E:\cyime\input-enhance\plugin）；没有该目录时跳过，
 * 因此把宿主补丁合到别处或上游仓库单独跑测试时不会失败。
 */
class InputEnhancePluginTest {

    private class MemoryConfigStore(initial: Map<String, String> = emptyMap()) : PluginConfigStore {
        val data = LinkedHashMap(initial)
        override fun get(key: String): String? = data[key]
        override fun set(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun keys(): Set<String> = data.keys.toSet()
    }

    private class FakeRimeHost(seed: Map<String, String>) : RimeHostApi {
        val files = LinkedHashMap(seed)
        var deployCalls = 0
        val capitals = HashMap<String, String>()
        val commitChars = HashMap<String, String>()
        val treeUri = "content://test/tree/cyime-enhance"
        var folderFiles: Map<String, String> = emptyMap()

        private fun directoryPrefix(path: String): String {
            val clean = path.trim('/')
            return if (clean.isEmpty()) "" else "$clean/"
        }

        private fun existsAsDirectory(path: String): Boolean {
            val prefix = directoryPrefix(path)
            return prefix.isNotEmpty() && files.keys.any { it.startsWith(prefix) }
        }

        override fun list(path: String): List<RimeFileEntry>? {
            val prefix = directoryPrefix(path)
            if (prefix.isNotEmpty() && !existsAsDirectory(path)) return null
            val entries = LinkedHashMap<String, RimeFileEntry>()
            for ((p, text) in files) {
                if (!p.startsWith(prefix)) continue
                val rest = p.substring(prefix.length)
                val slash = rest.indexOf('/')
                if (slash < 0) {
                    entries[p] = RimeFileEntry(rest, p, false, text.toByteArray().size.toLong())
                } else {
                    val dirName = rest.substring(0, slash)
                    val dirPath = if (prefix.isEmpty()) dirName else "$prefix$dirName"
                    entries.putIfAbsent(dirPath, RimeFileEntry(dirName, dirPath, true))
                }
            }
            return entries.values.sortedBy { it.name }
        }

        override fun read(path: String): String? = files[path]
        override fun write(path: String, text: String): Boolean {
            files[path] = text
            return true
        }
        override fun delete(path: String): Boolean {
            val p = path.trim('/')
            val prefix = "$p/"
            val before = files.size
            files.keys.removeAll { it == p || it.startsWith(prefix) }
            return files.size != before
        }
        override fun exists(path: String): Boolean {
            val p = path.trim('/')
            return p.isEmpty() || files.containsKey(p) || files.keys.any { it.startsWith("$p/") }
        }
        override fun mkdir(path: String): Boolean = true
        override fun schemas(): List<RimeSchemaInfo> = listOf(
            RimeSchemaInfo("rime_ice", "雾凇拼音", "zh", true, "pinyin"),
        )
        override fun deploy(): Boolean { deployCalls++; return true }
        override fun setCapitalsMode(schemaId: String, mode: String): Boolean {
            capitals[schemaId] = mode; return true
        }
        override fun setCommitChars(schemaId: String, chars: String): Boolean {
            commitChars[schemaId] = chars; return true
        }
        override fun folderList(uri: String): List<RimeFolderEntry>? =
            if (uri == treeUri) folderFiles.map { (name, text) ->
                RimeFolderEntry(name, false, text.toByteArray().size.toLong())
            } else null
        override fun folderRead(uri: String, name: String): String? =
            if (uri == treeUri) folderFiles[name] else null
        override fun folderWrite(uri: String, name: String, text: String): Boolean {
            if (uri != treeUri) return false
            folderFiles = folderFiles + (name to text)
            return true
        }
    }

    private fun pluginDirectory(): File {
        val candidates = listOfNotNull(
            System.getProperty("cyime.inputEnhancePluginDir")?.let(::File),
            File("../../input-enhance/plugin"),
            File("../input-enhance/plugin"),
        )
        val dir = candidates.firstOrNull { File(it, "main.lua").isFile }
        assumeTrue("未找到 input-enhance/plugin，跳过输入增强集成测试", dir != null)
        return dir!!
    }

    private fun newRuntime(host: FakeRimeHost, store: MemoryConfigStore): LuaScriptRuntime {
        val dir = pluginDirectory()
        return LuaScriptRuntime(
            pluginId = "com.kingzcheung.xime.plugin.input_enhance",
            pluginDir = dir,
            entryScript = "main.lua",
            configStore = store,
            rimeHostApi = host,
        )
    }

    private fun LuaScriptRuntime.configChanged(key: String, value: String) {
        call("onConfigChanged", LuaValue.valueOf(key), LuaValue.valueOf(value))
    }

    /** 设置页会先写 configStore，再回调插件；测试里也按这个顺序。 */
    private fun LuaScriptRuntime.setFeature(store: MemoryConfigStore, feature: String, enabled: Boolean) {
        val value = enabled.toString()
        store.data["feature_$feature"] = value
        configChanged("feature_$feature", value)
    }

    private val baseFiles = linkedMapOf(
        "rime_ice.schema.yaml" to "schema:\n  schema_id: rime_ice\n  name: 雾凇拼音\n",
        "rime_ice.custom.yaml" to "# user settings\npatch:\n  menu/page_size: 7\n",
        "snow_sipin.schema.yaml" to "schema:\n  schema_id: snow_sipin\n  name: 冰雪四拼\n",
        "default.yaml" to "schema_list:\n  - schema: rime_ice\n",
        "lua/rime_ice.lua" to "-- original script\n",
    )

    @Test
    fun `onLoad backs up and schema exposes built-in switches and folder`() {
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore()
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            assertEquals("true", store.data["backup_initial_done"])
            assertEquals(baseFiles["rime_ice.custom.yaml"], host.files["cyime_input_enhance/backups/initial/rime_ice.custom.yaml"])
            assertEquals(baseFiles["lua/rime_ice.lua"], host.files["cyime_input_enhance/backups/initial/lua/rime_ice.lua"])
            assertNotNull(host.files["cyime_input_enhance/backups/initial/manifest.txt"])
            assertFalse(host.files.keys.any { it.startsWith("lua/cyime_input_enhance/") })

            val schema = rt.callChecked("getSettingsSchema")
            val types = HashMap<String, String>()
            for (i in 1..schema.length()) {
                types[schema.get(i).get("key").tojstring()] = schema.get(i).get("type").tojstring()
            }
            assertEquals("switch", types["feature_select_character"])
            assertEquals("switch", types["feature_repeat_rules"])
            assertEquals("switch", types["feature_insert_repeat"])
            assertEquals("switch", types["feature_position"])
            assertEquals("switch", types["feature_uppercase_commit"])
            assertEquals("switch", types["feature_snow_capitals"])
            assertEquals("folder", types["featureDir"])
            assertEquals("text", types["select_first_key"])
            assertEquals("text", types["select_last_key"])
            for (digit in "0123456789") {
                assertEquals("select", types["digit_${digit}_action"])
            }
            // 整包覆盖首次备份的按钮在 0.1.1 实测会破坏 Rime 构建缓存，最终包不再暴露。
            assertFalse(types.containsKey("restoreInitial"))
        } finally {
            rt.close()
        }
    }

    @Test
    fun `toggle features syncs files routing and restores all managed changes`() {
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore()
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            val original = host.files.getValue("rime_ice.custom.yaml")

            rt.setFeature(store, "select_character", true)
            assertEquals(1, host.deployCalls)
            assertEquals("off", host.capitals["rime_ice"])
            assertEquals("[]", host.commitChars["rime_ice"])
            assertTrue(host.files.containsKey("lua/cyime_input_enhance/select_character.lua"))
            assertTrue(host.files.getValue("lua/cyime_input_enhance/config.lua").contains("order = { \"select_character\" }"))
            val once = host.files.getValue("rime_ice.custom.yaml")
            assertTrue(once.contains("menu/page_size: 7"))
            assertTrue(once.contains("\"engine/processors/@before 0\": lua_processor@*cyime_input_enhance.bootstrap"))
            assertEquals(1, Regex("BEGIN CYIME INPUT ENHANCE").findAll(once).count())

            rt.setFeature(store, "repeat_rules", true)
            assertEquals(2, host.deployCalls)
            assertEquals("candidate", host.capitals["rime_ice"])
            assertTrue(host.files.getValue("lua/cyime_input_enhance/config.lua")
                .contains("order = { \"select_character\", \"repeat_rules\" }"))
            val twice = host.files.getValue("rime_ice.custom.yaml")
            assertEquals(1, Regex("BEGIN CYIME INPUT ENHANCE").findAll(twice).count())
            assertEquals(1, Regex("END CYIME INPUT ENHANCE").findAll(twice).count())

            rt.setFeature(store, "insert_repeat", true)
            rt.setFeature(store, "position", true)
            assertEquals("0123456789[]".toSet(), host.commitChars.getValue("rime_ice").toSet())
            assertTrue(host.files.containsKey("lua/cyime_input_enhance/insert_repeat.lua"))
            assertTrue(host.files.containsKey("lua/cyime_input_enhance/position.lua"))

            rt.setFeature(store, "uppercase_commit", true)
            assertEquals("always", host.capitals["rime_ice"])
            assertTrue(host.files.getValue("lua/cyime_input_enhance/config.lua").contains("uppercase_fallback = true"))

            // 关闭单个功能只删自己的文件并从顺序/字符路由里移除，不动其它功能。
            rt.setFeature(store, "select_character", false)
            assertFalse(host.files.containsKey("lua/cyime_input_enhance/select_character.lua"))
            assertTrue(host.files.containsKey("lua/cyime_input_enhance/repeat_rules.lua"))
            assertEquals("0123456789".toSet(), host.commitChars.getValue("rime_ice").toSet())
            assertFalse(host.files.getValue("lua/cyime_input_enhance/config.lua").contains("select_character"))

            for (feature in listOf("repeat_rules", "insert_repeat", "position", "uppercase_commit")) {
                rt.setFeature(store, feature, false)
            }
            assertFalse(host.files.keys.any { it.startsWith("lua/cyime_input_enhance/") })
            assertEquals(original, host.files["rime_ice.custom.yaml"])
            assertEquals("off", host.capitals["rime_ice"])
            assertEquals("", host.commitChars["rime_ice"])
            assertTrue(host.deployCalls >= 7)
        } finally {
            rt.close()
        }
    }

    @Test
    fun `custom rule text is parsed into lua config and invalid text is reported`() {
        val rules = """
            # custom
            A = {w}{w}
            V = {w}1{w}
            X = {w}哈哈{w}
            C = {w}了{w} @min=2 @max=3
        """.trimIndent()
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore(mapOf("repeat_rules" to rules))
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            rt.setFeature(store, "repeat_rules", true)
            val configText = host.files.getValue("lua/cyime_input_enhance/config.lua")
            val globals = JsePlatform.standardGlobals()
            val config = globals.load(configText, "@config").call()
            val parsed = config.get("repeat_rules")
            assertEquals("{w}1{w}", parsed.get("V").get("pattern").tojstring())
            assertEquals("{w}哈哈{w}", parsed.get("X").get("pattern").tojstring())
            assertEquals(2, parsed.get("C").get("min").toint())
            assertEquals(3, parsed.get("C").get("max").toint())
            assertTrue(parsed.get("O").isnil()) // 自定义文本未写 O 时不应偷偷带入默认 O 规则

            store.data["repeat_rules"] = "这一行没有等号"
            val errors = rt.callChecked("applyAll")
            assertFalse(errors.isnil())
            assertTrue(errors.tojstring().contains("缺少 '='"))
        } finally {
            rt.close()
        }
    }

    @Test
    fun `external feature metadata drives switch discovery and host routing`() {
        val host = FakeRimeHost(baseFiles)
        host.folderFiles = mapOf(
            "hello_repeat.lua" to """
                -- cyime-input-enhance
                -- id: hello_repeat
                -- name: 示例重复
                -- description: test external feature
                -- hook: processor
                -- order: 200
                -- capitals: candidate
                -- chars: 123[]
            """.trimIndent() + "\nreturn { func = function() return 2 end }\n",
        )
        val store = MemoryConfigStore(mapOf("featureDir" to host.treeUri))
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            val schema = rt.callChecked("getSettingsSchema")
            val keys = (1..schema.length()).map { schema.get(it).get("key").tojstring() }
            assertTrue(keys.contains("feature_hello_repeat"))

            rt.setFeature(store, "hello_repeat", true)
            assertEquals("candidate", host.capitals["rime_ice"])
            assertEquals("123[]", host.commitChars["rime_ice"])
            assertTrue(host.files.containsKey("lua/cyime_input_enhance/hello_repeat.lua"))
            assertTrue(host.files.getValue("lua/cyime_input_enhance/config.lua")
                .contains("order = { \"hello_repeat\" }"))

            rt.setFeature(store, "hello_repeat", false)
            assertEquals("off", host.capitals["rime_ice"])
            assertEquals("", host.commitChars["rime_ice"])
            assertFalse(host.files.keys.any { it.startsWith("lua/cyime_input_enhance/") })
        } finally {
            rt.close()
        }
    }

    @Test
    fun `snow capitals feature routes uppercase to the schema without plugin fallback`() {
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore()
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())

            // 只开四拼大写续码：host 必须把大写键交给 Rime（always），
            // 但不能同时启用插件的「无候选大写直出」fallback，否则会在续码途中截走大写。
            rt.setFeature(store, "snow_capitals", true)
            assertEquals("always", host.capitals["rime_ice"])
            assertTrue(host.files.containsKey("lua/cyime_input_enhance/snow_capitals.lua"))
            val config = host.files.getValue("lua/cyime_input_enhance/config.lua")
            assertTrue(config.contains("order = { \"snow_capitals\" }"))
            assertTrue(config.contains("uppercase_fallback = false"))
            val snow = host.files.getValue("lua/cyime_input_enhance/snow_capitals.lua")
            assertTrue(snow.contains("context:push_input(upper:lower())"))
            // o 引导：即使没开「定位补码」，冰雪四拼修正自己也要把数字送进 Rime，
            // 否则 o4f60 / o123 会被宿主当普通数字直接上屏。
            assertEquals("0123456789".toSet(), host.commitChars.getValue("rime_ice").toSet())
            assertTrue(host.files.getValue("lua/cyime_input_enhance/bootstrap.lua")
                .contains("if result == kPassThrough then return kNoop end"))

            // 4 码满后必须先调用 snow_capitals；即使同时开着重复/插入/大写直出，
            // 它也自己消费按键，后面这些大写规则没有机会执行。
            for (feature in listOf("repeat_rules", "insert_repeat", "uppercase_commit")) {
                rt.setFeature(store, feature, true)
            }
            val withAll = host.files.getValue("lua/cyime_input_enhance/config.lua")
            assertTrue(withAll.contains("order = { \"snow_capitals\", \"repeat_rules\", \"insert_repeat\", \"uppercase_commit\" }"))
            assertTrue(withAll.contains("uppercase_fallback = true"))

            for (feature in listOf("snow_capitals", "repeat_rules", "insert_repeat", "uppercase_commit")) {
                rt.setFeature(store, feature, false)
            }
            assertEquals("off", host.capitals["rime_ice"])
            assertFalse(host.files.keys.any { it.startsWith("lua/cyime_input_enhance/") })
        } finally {
            rt.close()
        }
    }

    @Test
    fun `digit actions and select character keys have defaults and can be configured`() {
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore()
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            rt.setFeature(store, "position", true)
            rt.setFeature(store, "select_character", true)
            val defaults = host.files.getValue("lua/cyime_input_enhance/config.lua")
            for ((digit, action) in mapOf(
                "0" to "radical", "1" to "move:1", "2" to "select:2", "3" to "select:3",
                "4" to "move:2", "5" to "move:3", "6" to "move:4", "7" to "move:end",
                "8" to "select:4", "9" to "select:5",
            )) {
                assertTrue(defaults.contains("[\"$digit\"] = \"$action\""))
            }
            assertTrue(defaults.contains("select_first_key = \"[\""))
            assertTrue(defaults.contains("select_last_key = \"]\""))
            assertEquals("0123456789[]".toSet(), host.commitChars.getValue("rime_ice").toSet())

            store.data["digit_1_action"] = "select:4"
            store.data["digit_2_action"] = "radical"
            store.data["digit_7_action"] = "move:9"
            store.data["select_first_key"] = ","
            store.data["select_last_key"] = "."
            rt.callChecked("applyAll")
            val custom = host.files.getValue("lua/cyime_input_enhance/config.lua")
            assertTrue(custom.contains("[\"1\"] = \"select:4\""))
            assertTrue(custom.contains("[\"2\"] = \"radical\""))
            assertTrue(custom.contains("[\"7\"] = \"move:9\""))
            assertTrue(custom.contains("select_first_key = \",\""))
            assertTrue(custom.contains("select_last_key = \".\""))
            assertEquals("0123456789,.".toSet(), host.commitChars.getValue("rime_ice").toSet())

            // 0.1.5 的旧值 "u" 迁移为部首筛选（拼音辅助码）。
            store.data["digit_2_action"] = "u"
            rt.callChecked("applyAll")
            assertTrue(host.files.getValue("lua/cyime_input_enhance/config.lua")
                .contains("[\"2\"] = \"radical\""))

            store.data["digit_5_action"] = "move:99"
            val errors = rt.callChecked("applyAll")
            assertFalse(errors.isnil())
            assertTrue(errors.tojstring().contains("数字键 5 的动作无效"))
        } finally {
            rt.close()
        }
    }

    @Test
    fun `snow capitals lua appends uppercase as a lowercase continuation after four codes`() {
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore()
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            rt.setFeature(store, "snow_capitals", true)
            val globals = JsePlatform.standardGlobals()
            // Rime 的 Lua 自带 utf8 库；LuaJ 的 standardGlobals 没有，这里只补 ASCII 测试需要的 char。
            globals.set("utf8", globals.load("return { char = string.char }").call())
            val rules = globals.load(host.files.getValue("lua/cyime_input_enhance/rules.lua"), "@rules").call()
            val source = host.files.getValue("lua/cyime_input_enhance/snow_capitals.lua")
                .replace("local rules = require \"cyime_input_enhance.rules\"", "local rules = ...")
            val snow = globals.load(source, "@snow_capitals").call(rules)
            globals.set("snow", snow)
            val results = globals.load(
                """
                local function ev(code)
                  return {
                    keycode = code,
                    release = function() return false end, ctrl = function() return false end,
                    alt = function() return false end, super = function() return false end,
                    shift = function() return false end, caps = function() return false end,
                  }
                end
                local function ctx(input, popping, ascii)
                  local c = {
                    input = input,
                    get_option = function(self, name)
                      if name == "popping" then return popping end
                      if name == "ascii_mode" then return ascii end
                      return false
                    end,
                    composition = { toSegmentation = function()
                      return { back = function() return { start = 0, _end = #input } end }
                    end },
                  }
                  c.push_input = function(self, s) self.pushed = s end
                  return c
                end
                local results = {}
                local function run(name, code, input, popping, ascii, schema)
                  local context = ctx(input, popping, ascii)
                  results[name] = snow.func(ev(code), {
                    engine = { context = context, schema = { schema_id = schema or "snow_sipin" } },
                  })
                  results[name .. "_push"] = context.pushed or ""
                end
                run("valid", 71, "whrm", true, false)
                run("fourCodesThreeInitials", 71, "bfqi", true, false)
                run("beoaRepeatA", 65, "beoa", true, false)
                run("svmeRepeatA", 65, "svme", true, false)
                run("whrmAppendA", 65, "whrm", true, false)
                run("whrmaAppendA", 65, "whrma", true, false)
                run("repeatW", 87, "zlvv", true, false)
                run("poppingOff", 87, "zlvv", false, false)
                run("oDigit", 49, "o4f60", true, false)
                run("oUppercase", 71, "oabc", true, false)
                run("short", 71, "whr", true, false)
                run("lower", 103, "whrm", true, false)
                run("ascii", 71, "whrm", true, true)
                run("otherSchema", 71, "whrm", true, false, "rime_ice")
                return results
                """.trimIndent(),
                "@snow_capitals_test",
            ).call()
            // 声母数 >= 4 时，插件自己把大写转小写追加并消费按键，不依赖 Snow 版本的 abbreviation 守卫。
            assertEquals(1, results.get("valid").toint())
            assertEquals("g", results.get("valid_push").tojstring())
            // bfqi 虽然四个小写字母，但只有 b/f/q 三个声母，大写应留给重复规则。
            assertEquals(2, results.get("fourCodesThreeInitials").toint())
            assertEquals("", results.get("fourCodesThreeInitials_push").tojstring())
            // beoa 只有 1 个声母、svme 只有 3 个声母：大写 A 不能续码，必须放行给重复（笨笨 / 为什么为什么）。
            assertEquals(2, results.get("beoaRepeatA").toint())
            assertEquals("", results.get("beoaRepeatA_push").tojstring())
            assertEquals(2, results.get("svmeRepeatA").toint())
            assertEquals("", results.get("svmeRepeatA_push").tojstring())
            // whrm 有 4 个声母：大写 A 转小写 a 续码（whrma → 中华人民啊）；whrma 仍含 4 个声母，继续可续码。
            assertEquals(1, results.get("whrmAppendA").toint())
            assertEquals("a", results.get("whrmAppendA_push").tojstring())
            assertEquals(1, results.get("whrmaAppendA").toint())
            assertEquals("a", results.get("whrmaAppendA_push").tojstring())
            // 用户案例：zlvv 首选「再来试试」后按 W，应是 zlvvw 的续码，不能走 W 重复。
            assertEquals(1, results.get("repeatW").toint())
            assertEquals("w", results.get("repeatW_push").tojstring())
            // 不依赖 context:get_option("popping")：用户的真实 Snow 方案可能取不到该开关。
            assertEquals(1, results.get("poppingOff").toint())
            assertEquals("w", results.get("poppingOff_push").tojstring())
            // o 引导中，数字键要放行给方案（跳过定位补码等）；大写续码不能误作用在 o 引导上。
            assertEquals(3, results.get("oDigit").toint())
            assertEquals("", results.get("oDigit_push").tojstring())
            assertEquals(2, results.get("oUppercase").toint())
            assertEquals(2, results.get("short").toint())
            assertEquals("", results.get("short_push").tojstring())
            assertEquals(2, results.get("lower").toint())
            assertEquals(2, results.get("ascii").toint())
            assertEquals(2, results.get("otherSchema").toint())
        } finally {
            rt.close()
        }
    }
}
