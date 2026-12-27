package com.kingzcheung.xime.plugin.core.lua.rime

/**
 * host.rime.list 返回的一项（路径相对 Rime 用户目录）。
 */
data class RimeFileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val mtime: Long = 0,
)

/**
 * host.rime.folder.list 返回的一项（用户通过系统目录选择器授权的文件夹）。
 */
data class RimeFolderEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long = 0,
)

/**
 * host.rime.schemas 返回的一项。
 * language 是 CyIME 识别出的语言代码（zh、ja、en…），enabled 是用户是否启用了它。
 */
data class RimeSchemaInfo(
    val id: String,
    val name: String,
    val language: String,
    val enabled: Boolean,
    /** InputScheme id：pinyin / double_pinyin / wubi / external … */
    val scheme: String,
)

/**
 * Rime Lua 扩展管理 API。只在 manifest 声明 `capabilities.rime: true` 时注入 `host.rime`。
 *
 * 设计给「输入增强」这类管理 Rime Lua 脚本的插件使用：
 * - 在 CyIME 的 Rime 用户目录内读写（不能越界；路径校验由宿主完成）；
 * - 列出方案、触发重新部署；
 * - 设置「大写字母送进 Rime」的模式（candidate / always / off）；
 * - 通过用户选过的 SAF 目录读取/写入外部功能文件。
 */
interface RimeHostApi {
    /** 列出相对 [path] 下的文件和目录；[path] 为空表示 Rime 用户目录根。失败返回 null。 */
    fun list(path: String): List<RimeFileEntry>?

    /** 读 Rime 用户目录下的文本文件（UTF-8），失败返回 null。 */
    fun read(path: String): String?

    /** 写 Rime 用户目录下的文本文件（UTF-8），必要时创建父目录。 */
    fun write(path: String, text: String): Boolean

    /** 删 Rime 用户目录下的文件或目录（目录会递归删除）。 */
    fun delete(path: String): Boolean

    fun exists(path: String): Boolean

    fun mkdir(path: String): Boolean

    /** 已安装的方案（含语言、是否启用）。 */
    fun schemas(): List<RimeSchemaInfo>

    /** 异步触发一次完整重新部署（宿主后台线程排队执行，不阻塞插件）。提交成功返回 true。 */
    fun deploy(): Boolean

    /**
     * 设置某个方案的大写键路由：
     * - `"off"`：交给 CyIME 原来的逻辑；
     * - `"candidate"`：有候选时把大写键（上滑/长按输出的 A-Z）送进 Rime；
     * - `"always"`：不管有没有候选都送进 Rime。
     */
    fun setCapitalsMode(schemaId: String, mode: String): Boolean

    /**
     * 设置某个方案「有候选时先送进 Rime」的单个字符集合（如 `"0123456789[]"`，传空串关闭）。
     * 这样上滑/数字行/长按得到的数字和括号会先交给 Rime 的 Lua 处理器，而不是在
     * ImeKeyboardCallbacks 里被当成字面上屏。
     */
    fun setCommitChars(schemaId: String, chars: String): Boolean

    /**
     * 打开/关闭某个方案预编辑编码里 CyIME 自绘的光标（闪烁竖线）。
     * 光标本来只在 Rime 给出的 caret 位置显示；可编辑拼音/笔画方案有自己的编辑光标，不受此设置影响。
     */
    fun setPreeditCursor(schemaId: String, enabled: Boolean): Boolean

    fun folderList(uri: String): List<RimeFolderEntry>?

    fun folderRead(uri: String, name: String): String?

    fun folderWrite(uri: String, name: String, text: String): Boolean
}
