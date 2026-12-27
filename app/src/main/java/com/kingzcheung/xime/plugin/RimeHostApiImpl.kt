package com.kingzcheung.xime.plugin

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.kingzcheung.xime.plugin.core.lua.rime.RimeFileEntry
import com.kingzcheung.xime.plugin.core.lua.rime.RimeFolderEntry
import com.kingzcheung.xime.plugin.core.lua.rime.RimeHostApi
import com.kingzcheung.xime.plugin.core.lua.rime.RimeSchemaInfo
import com.kingzcheung.xime.plugin.core.runtime.installer.InstallerManager
import com.kingzcheung.xime.rime.RimeConfigHelper
import com.kingzcheung.xime.rime.RimePaths
import com.kingzcheung.xime.settings.SchemaManager
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors

/**
 * host.rime 的实现（manifest capabilities.rime: true 才注入）。
 *
 * Rime 文件部分只允许 files/rime 内、不带 `..` / 绝对路径的路径；外部目录走用户用
 * SAF 选过、并已 takePersistableUriPermission 的 tree URI（host.rime.folder.*）。
 */
class RimeHostApiImpl(
    private val app: Application,
) : RimeHostApi {

    private companion object {
        const val MAX_TEXT_BYTES = 4 * 1024 * 1024
        val SCHEMA_ID = Regex("^[A-Za-z0-9_.-]{1,128}$")
        val CAPITAL_MODES = setOf("off", "candidate", "always")

        /** 插件触发的重新部署在单独线程跑，不占 Lua 调用线程；同一时间只跑一轮，期间的新请求合并成再来一轮。 */
        val deployLock = Any()
        var deployScheduled = false
        var deployAgain = false
        val deployExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cyime-rime-plugin-deploy").apply { isDaemon = true }
        }

        fun requestDeploy(app: Application) {
            synchronized(deployLock) {
                if (deployScheduled) {
                    deployAgain = true
                    return
                }
                deployScheduled = true
            }
            deployExecutor.execute {
                while (true) {
                    synchronized(deployLock) { deployAgain = false }
                    val ok = runCatching {
                        runBlocking { RimeConfigHelper.redeploy(app) }
                    }.getOrDefault(false)
                    if (!ok) Log.w("RimeHostApi", "plugin requested redeploy failed")
                    val again = synchronized(deployLock) {
                        if (deployAgain) true else { deployScheduled = false; false }
                    }
                    if (!again) break
                }
            }
        }
    }

    private val rimeDir: File get() = RimePaths.edit(app.filesDir)

    override fun list(path: String): List<RimeFileEntry>? {
        val dir = resolve(path, allowRoot = true) ?: return null
        if (!dir.isDirectory) return null
        val files = dir.listFiles() ?: return null
        return files.map { file ->
            RimeFileEntry(
                name = file.name,
                path = if (path.isEmpty()) file.name else "$path/${file.name}",
                isDirectory = file.isDirectory,
                size = if (file.isFile) file.length() else 0L,
                mtime = file.lastModified(),
            )
        }.sortedBy { it.name }
    }

    override fun read(path: String): String? {
        val file = resolve(path) ?: return null
        if (!file.isFile) return null
        return try {
            file.inputStream().use { input ->
                val bytes = readLimited(input, MAX_TEXT_BYTES)
                if (bytes == null) null else String(bytes, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun write(path: String, text: String): Boolean {
        val file = resolve(path) ?: return false
        if (file.isDirectory) return false
        return runCatching {
            file.parentFile?.mkdirs()
            // 先写同目录临时文件再原子替换，避免 Rime 部署正在读文件时看到半截内容。
            val temp = File(file.parentFile, ".${file.name}.tmp")
            temp.writeText(text, Charsets.UTF_8)
            val moved = runCatching {
                java.nio.file.Files.move(
                    temp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.getOrDefault(false)
            if (!moved) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            true
        }.getOrDefault(false)
    }

    override fun delete(path: String): Boolean {
        val file = resolve(path) ?: return false
        if (file.canonicalFile == rimeDir.canonicalFile) return false
        return runCatching {
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        }.getOrDefault(false)
    }

    override fun exists(path: String): Boolean = resolve(path, allowRoot = true)?.exists() == true

    override fun mkdir(path: String): Boolean {
        val dir = resolve(path) ?: return false
        if (dir.exists()) return dir.isDirectory
        return runCatching { dir.mkdirs() }.getOrDefault(false)
    }

    override fun schemas(): List<RimeSchemaInfo> {
        val enabled = runCatching { SchemaManager.getEnabledSchemas(app).toSet() }.getOrDefault(emptySet())
        val metas = runCatching { SchemaManager.discoverSchemas(app) }.getOrDefault(emptyList())
        return metas.map { meta ->
            RimeSchemaInfo(
                id = meta.schemaId,
                name = meta.name,
                language = meta.language.id,
                enabled = meta.schemaId in enabled,
                scheme = meta.scheme.id,
            )
        }
    }

    /**
     * 排队做一次完整重新部署（初始化引擎 + 编译）。插件线程不等待，避免大词库部署超过 Lua
     * 调用超时；部署成功后 RimeConfigHelper 自己会递增 DEPLOYMENT_REVISION 让正在运行的
     * 输入法服务重新加载当前方案。
     */
    override fun deploy(): Boolean {
        synchronized(deployLock) {
            if (deployScheduled) {
                deployAgain = true
                return true
            }
        }
        return try {
            requestDeploy(app)
            true
        } catch (e: Exception) {
            synchronized(deployLock) { deployScheduled = false }
            false
        }
    }

    override fun setCapitalsMode(schemaId: String, mode: String): Boolean {
        if (!SCHEMA_ID.matches(schemaId) || mode !in CAPITAL_MODES) return false
        return runCatching {
            SettingsPreferences.setPluginRimeCapitalsMode(app, schemaId, mode)
            true
        }.getOrDefault(false)
    }

    override fun setCommitChars(schemaId: String, chars: String): Boolean {
        if (!SCHEMA_ID.matches(schemaId)) return false
        if (chars.length > 64 || chars.any { it.code < 0x21 || it.code > 0x7E }) return false
        return runCatching {
            SettingsPreferences.setPluginRimeCommitChars(app, schemaId, chars)
            true
        }.getOrDefault(false)
    }

    override fun setPreeditCursor(schemaId: String, enabled: Boolean): Boolean {
        if (!SCHEMA_ID.matches(schemaId)) return false
        return runCatching {
            SettingsPreferences.setPluginRimePreeditCursor(app, schemaId, enabled)
            true
        }.getOrDefault(false)
    }

    override fun folderList(uri: String): List<RimeFolderEntry>? {
        val tree = parseTree(uri) ?: return null
        val children = runCatching { rootChildren(tree) }.getOrNull() ?: return null
        return children.map {
            RimeFolderEntry(
                name = it.name,
                isDirectory = it.mime == DocumentsContract.Document.MIME_TYPE_DIR,
                size = it.size,
            )
        }.sortedBy { it.name }
    }

    override fun folderRead(uri: String, name: String): String? {
        val tree = parseTree(uri) ?: return null
        if (!isPlainName(name)) return null
        return try {
            val child = rootChildren(tree).firstOrNull { it.name == name && it.mime != DocumentsContract.Document.MIME_TYPE_DIR }
            if (child == null) return null
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, child.id)
            app.contentResolver.openInputStream(doc)?.use { input ->
                val bytes = readLimited(input, MAX_TEXT_BYTES)
                if (bytes == null) null else String(bytes, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun folderWrite(uri: String, name: String, text: String): Boolean {
        val tree = parseTree(uri) ?: return false
        if (!isPlainName(name) || text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) return false
        return runCatching {
            val children = rootChildren(tree)
            val existing = children.firstOrNull { it.name == name }
            if (existing != null && existing.mime == DocumentsContract.Document.MIME_TYPE_DIR) return@runCatching false
            val doc = if (existing != null) {
                DocumentsContract.buildDocumentUriUsingTree(tree, existing.id)
            } else {
                val rootId = DocumentsContract.getTreeDocumentId(tree)
                val rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
                DocumentsContract.createDocument(app.contentResolver, rootDoc, "text/plain", name)
            } ?: return@runCatching false
            app.contentResolver.openOutputStream(doc, "wt")?.use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
            } ?: return@runCatching false
            true
        }.getOrDefault(false)
    }

    private fun parseTree(uriText: String): Uri? {
        if (uriText.isBlank()) return null
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return null
        if (uri.scheme != "content") return null
        return runCatching {
            if (DocumentsContract.getTreeDocumentId(uri).isBlank()) null else uri
        }.getOrNull()
    }

    private fun rootChildren(tree: Uri): List<DocChild> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val result = ArrayList<DocChild>()
        app.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2).orEmpty()
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                result.add(DocChild(id, name, mime, size))
            }
        }
        return result
    }

    private fun isPlainName(name: String): Boolean =
        name.isNotBlank() && '/' !in name && '\\' !in name && name != "." && name != ".." &&
            !name.contains("../")

    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun resolve(path: String, allowRoot: Boolean = false): File? {
        if (path.isBlank()) return if (allowRoot) rimeDir else null
        if (!InstallerManager.isValidResourcePath(path)) return null
        val base = runCatching { rimeDir.canonicalFile }.getOrNull() ?: return null
        val file = File(rimeDir, path)
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (canonical != base && !canonical.startsWith(base)) return null
        return file
    }

    private data class DocChild(
        val id: String,
        val name: String,
        val mime: String,
        val size: Long,
    )
}
