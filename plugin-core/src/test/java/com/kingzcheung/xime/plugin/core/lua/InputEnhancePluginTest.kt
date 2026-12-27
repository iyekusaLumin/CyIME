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
        val preeditCursors = HashMap<String, Boolean>()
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
        override fun setPreeditCursor(schemaId: String, enabled: Boolean): Boolean {
            preeditCursors[schemaId] = enabled; return true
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
            assertFalse("冰雪四拼专属功能已从通用插件移出", types.containsKey("feature_snow_capitals"))
            // 0.2.8 起编码光标开关只属于冰雪四拼支持插件，通用插件不再提供。
            assertFalse(types.containsKey("show_preedit_cursor"))
            assertEquals("folder", types["featureDir"])
            assertEquals("text", types["select_first_key"])
            assertEquals("text", types["select_last_key"])
            for (digit in "0123456789") {
                assertEquals("select_pair", types["digit_${digit}_action"])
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
            assertFalse("通用插件不再设置编码光标", host.preeditCursors.containsKey("rime_ice"))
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
            assertFalse(host.preeditCursors.containsKey("rime_ice"))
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
    fun `direct lua commit keeps selected prefix segments and replaces only current segment`() {
        val files = listOf(
            File("../../input-enhance/plugin/resources/lib/rules.lua"),
            File("../../snow-support/plugin/resources/lib/rules.lua"),
        )
        for (file in files) {
            assumeTrue("未找到 ${file.path}", file.isFile)
            val globals = JsePlatform.standardGlobals()
            globals.set("rules", globals.load(file.readText(), "@rules").call())
            val harness = """
                local function seg(status, text)
                  return {
                    status = status,
                    text = text,
                    get_selected_candidate = function(self) return { text = self.text } end,
                  }
                end
                local function run(segments)
                  local committed = {}
                  local cleared = false
                  local engine = {
                    commit_text = function(self, text) committed[#committed + 1] = text end,
                  }
                  local context = {
                    composition = {
                      toSegmentation = function(self)
                        return {
                          get_segments = function(self2) return segments end,
                        }
                      end,
                    },
                    clear = function(self) cleared = true end,
                  }
                  rules.commit(engine, context, "饿饿")
                  return table.concat(committed, "+") .. "/" .. tostring(cleared)
                end
                return table.concat({
                  run({ seg("kSelected", "好"), seg("kGuess", "饿") }),
                  run({ seg("kConfirmed", "好"), seg("kGuess", "饿") }),
                  run({ seg("kSelected", "好"), seg("kSelected", "饿") }),
                  run({ seg("kGuess", "饿") }),
                }, "|")
            """.trimIndent()
            val actual = globals.load(harness, "@rules-test").call().tojstring()
            assertEquals(
                "${file.path}: 已选定/确认的前缀要保留，最后一个待选段由规则结果替换",
                "好饿饿/true|好饿饿/true|好饿饿/true|饿饿/true",
                actual,
            )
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
                "0" to "select:6", "1" to "move:1", "2" to "select:2", "3" to "select:3",
                "4" to "move:2", "5" to "move:3", "6" to "move:4", "7" to "move:end",
                "8" to "select:4", "9" to "select:5",
            )) {
                assertTrue(defaults.contains("[\"$digit\"] = \"$action\""))
            }
            assertTrue(defaults.contains("select_first_key = \"[\""))
            assertTrue(defaults.contains("select_last_key = \"]\""))
            assertEquals("0123456789[]".toSet(), host.commitChars.getValue("rime_ice").toSet())

            store.data["digit_1_action"] = "select:4"
            store.data["digit_2_action"] = "next:2"
            store.data["digit_8_action"] = "next:1"
            store.data["digit_3_action"] = "prev:2"
            store.data["digit_7_action"] = "move:9"
            store.data["select_first_key"] = ","
            store.data["select_last_key"] = "."
            rt.callChecked("applyAll")
            val custom = host.files.getValue("lua/cyime_input_enhance/config.lua")
            assertTrue(custom.contains("[\"1\"] = \"select:4\""))
            assertTrue(custom.contains("[\"2\"] = \"next:2\""))
            assertTrue(custom.contains("[\"8\"] = \"next:1\""))
            assertTrue(custom.contains("[\"3\"] = \"prev:2\""))
            assertTrue(custom.contains("[\"7\"] = \"move:9\""))
            assertTrue(custom.contains("select_first_key = \",\""))
            assertTrue(custom.contains("select_last_key = \".\""))
            assertEquals("0123456789,.".toSet(), host.commitChars.getValue("rime_ice").toSet())

            // 通用插件不再接受冰雪专属的 radical/u，旧值回退到该键的通用默认。
            store.data["digit_2_action"] = "u"
            store.data["digit_0_action"] = "radical"
            rt.callChecked("applyAll")
            val migrated = host.files.getValue("lua/cyime_input_enhance/config.lua")
            assertTrue(migrated.contains("[\"2\"] = \"select:2\""))
            assertTrue(migrated.contains("[\"0\"] = \"select:6\""))

            store.data["digit_5_action"] = "move:99"
            val errors = rt.callChecked("applyAll")
            assertFalse(errors.isnil())
            assertTrue(errors.tojstring().contains("数字键 5 的动作无效"))
        } finally {
            rt.close()
        }
    }

    @Test
    fun `upgrade from 0-2-7 clears generic plugin legacy preedit cursor prefs`() {
        val host = FakeRimeHost(baseFiles)
        host.preeditCursors["rime_ice"] = true
        val store = MemoryConfigStore()
        store.data["show_preedit_cursor"] = "true"
        store.data["managed_cursor_schemas"] = "rime_ice"
        val rt = newRuntime(host, store)
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            assertFalse(host.preeditCursors["rime_ice"] == true)
            assertFalse(store.data.containsKey("managed_cursor_schemas"))
            assertFalse(store.data.containsKey("show_preedit_cursor"))
            val schema = rt.callChecked("getSettingsSchema")
            val keys = (1..schema.length()).map { schema.get(it).get("key").tojstring() }.toSet()
            assertFalse(keys.contains("show_preedit_cursor"))
        } finally {
            rt.close()
        }
    }

    @Test
    fun `dedicated snow plugin has its own namespace and keeps snow capitals`() {
        val dir = File("../../snow-support/plugin")
        assumeTrue("未找到 snow-support/plugin", File(dir, "main.lua").isFile)
        val host = FakeRimeHost(baseFiles)
        val store = MemoryConfigStore()
        val rt = LuaScriptRuntime(
            pluginId = "com.kingzcheung.xime.plugin.snow_support",
            pluginDir = dir,
            entryScript = "main.lua",
            configStore = store,
            rimeHostApi = host,
        )
        try {
            assertTrue(rt.load())
            assertTrue(rt.callOnLoad())
            rt.setFeature(store, "snow_capitals", true)
            assertTrue(host.files.containsKey("lua/cyime_snow_support/snow_capitals.lua"))
            assertTrue(host.files.containsKey("lua/cyime_snow_support/bootstrap.lua"))
            assertFalse(host.files.keys.any { it.startsWith("lua/cyime_input_enhance/") })
            assertTrue(host.files.getValue("lua/cyime_snow_support/config.lua")
                .contains("order = { \"snow_capitals\" }"))
            assertEquals("always", host.capitals["snow_sipin"])
            assertEquals("0123456789".toSet(), host.commitChars.getValue("snow_sipin").toSet())
            assertTrue(host.preeditCursors["snow_sipin"] == true)
            // 专用插件只能服务 snow_sipin，设置页不再陈列“应用到的方案”。
            val schema = rt.callChecked("getSettingsSchema")
            val keys = (1..schema.length()).map { schema.get(it).get("key").tojstring() }.toSet()
            assertFalse(keys.contains("schemas"))
            assertTrue(keys.contains("show_preedit_cursor"))
            store.data["show_preedit_cursor"] = "false"
            rt.configChanged("show_preedit_cursor", "false")
            assertFalse(host.preeditCursors["snow_sipin"] == true)
        } finally {
            rt.close()
        }
    }

}
