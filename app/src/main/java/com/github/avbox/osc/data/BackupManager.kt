package com.github.avbox.osc.data

import android.content.Context

import com.github.avbox.osc.io.FileUtils
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.DefaultConfig
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 整包备份与恢复。
 *
 * 备份内容：KV 键值（源配置、设置项、订阅列表等，WebDAV 凭据除外） + Room 数据库（收藏、历史、追剧） + 本地源目录。
 * 产物是单个 zip，内部结构：
 *   meta.json   备份元信息（含 sections，声明本次打包了哪几类数据）
 *   kv.json     键 -> 已编码字符串（选择性备份时可能缺失）
 *   db/tvbox.db 数据库文件（可能缺失）
 *   config/...  本地源文件（可能缺失）
 *
 * 恢复只覆盖 meta.sections 声明的部分；schema 为 1 的旧包没有 sections，按全量处理。
 */
object BackupManager {

    private const val APP_MARK = "AVBox"

    /** 2：meta 增加 sections，支持选择性备份。1 的旧包视为全量。 */
    private const val SCHEMA_VERSION = 2

    private const val ENTRY_META = "meta.json"
    private const val ENTRY_KV = "kv.json"
    private const val ENTRY_DB = "db/tvbox.db"
    private const val ENTRY_CONFIG_PREFIX = "config"

    private const val STAGING_NAME = "avbox-restore"

    private val gson = GsonBuilder().setPrettyPrinting().create()

    /** 备份内容分类，恢复时据此决定覆盖范围。 */
    enum class Section(val id: String) {
        KV("kv"),
        DB("db"),
        CONFIG("config"),
    }

    data class Meta(
        val app: String? = null,
        val schema: Int = 0,
        val versionName: String? = null,
        val createdAt: Long = 0L,
        val sections: List<String>? = null,
    )

    /** 只读扫描备份包得到的摘要，用于恢复前预览。 */
    data class Preview(
        val versionName: String = "",
        val createdAt: Long = 0L,
        val sections: Set<Section> = allSections(),
        val kvCount: Int = 0,
        val dbBytes: Long = 0L,
        val configCount: Int = 0,
    )

    @JvmStatic
    fun allSections(): Set<Section> = Section.values().toSet()

    /** 把当前数据写入 [output]，成功返回 true。 */
    @JvmStatic
    fun backup(context: Context, output: OutputStream): Boolean =
        backup(context, output, allSections())

    /**
     * 只打包 [sections] 声明的数据，成功返回 true。
     * meta.sections 记录的是真正写入了内容的类别：勾选但本机为空的部分不会声明，
     * 避免恢复时以「空包」覆盖目标数据。
     */
    @JvmStatic
    fun backup(context: Context, output: OutputStream, sections: Set<Section>): Boolean {
        if (sections.isEmpty()) return false
        return try {
            KV.sync()
            val written = LinkedHashSet<Section>()
            ZipOutputStream(output).use { zip ->
                if (Section.KV in sections && writeKv(zip) > 0) written.add(Section.KV)
                if (Section.DB in sections && writeDatabase(context, zip)) written.add(Section.DB)
                if (Section.CONFIG in sections && writeConfigDir(zip) > 0) written.add(Section.CONFIG)
                if (written.isNotEmpty()) writeMeta(context, zip, written)
            }
            if (written.isEmpty()) AppLog.e("backup_empty")
            written.isNotEmpty()
        } catch (e: Throwable) {
            AppLog.e("backup_failed: " + e.message)
            false
        }
    }

    /** 把当前数据写入 [file]，成功返回 true。 */
    @JvmStatic
    fun backupTo(context: Context, file: File): Boolean = backupTo(context, file, allSections())

    /** 只打包 [sections] 声明的数据到 [file]，成功返回 true。 */
    @JvmStatic
    fun backupTo(context: Context, file: File, sections: Set<Section>): Boolean {
        return try {
            file.parentFile?.mkdirs()
            file.outputStream().use { backup(context, it, sections) }
        } catch (e: Throwable) {
            false
        }
    }

    /** 从 [input] 读取备份并覆盖当前数据，成功返回 true。调用方需在成功后重启进程。 */
    @JvmStatic
    fun restore(context: Context, input: InputStream): Boolean {
        val staging = File(context.cacheDir, STAGING_NAME)
        return try {
            FileUtils.recursiveDelete(staging)
            staging.mkdirs()
            unzip(input, staging)

            val meta = readMeta(staging) ?: return false
            if (meta.app != APP_MARK || meta.schema > SCHEMA_VERSION) return false

            val sections = presentSections(
                staging,
                sectionsOf(meta) ?: return false,
            ).ifEmpty { return false }
            val dbFile = File(staging, ENTRY_DB)
            val configStaging = File(staging, ENTRY_CONFIG_PREFIX)

            // 包声明包含 KV 时 kv.json 必须存在，否则视为包损坏
            val kvValues = if (Section.KV in sections) readKv(staging) ?: return false else null

            // 校验全部通过后再落盘，避免中途失败留下半个状态
            if (kvValues != null) KV.importAll(kvValues, KVKeys.WEBDAV_PREFIX)
            if (Section.DB in sections) AppDataManager.restore(dbFile)
            if (Section.CONFIG in sections) replaceConfigDir(configStaging)

            FileUtils.recursiveDelete(staging)
            true
        } catch (e: Throwable) {
            FileUtils.recursiveDelete(staging)
            false
        }
    }

    /** 从 [file] 读取备份并覆盖当前数据，成功返回 true。 */
    @JvmStatic
    fun restoreFrom(context: Context, file: File): Boolean {
        return try {
            file.inputStream().use { restore(context, it) }
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * 只读扫描 [file]：校验是否是本应用的备份，并统计包内包含哪些数据。
     * 不落盘、不修改任何状态，用于恢复前预览。
     */
    @JvmStatic
    fun preview(file: File): Preview? {
        return try {
            ZipFile(file).use { zip ->
                val meta = readMeta(zip) ?: return null
                if (meta.app != APP_MARK || meta.schema > SCHEMA_VERSION) return null

                val kvEntry = zip.getEntry(ENTRY_KV)
                val dbEntry = zip.getEntry(ENTRY_DB)
                var configCount = 0
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("$ENTRY_CONFIG_PREFIX/")) {
                        configCount++
                    }
                }

                // 声明与实际内容取交集：勾选但包里没有内容的类别不算在内
                val declared = sectionsOf(meta) ?: return null
                val present = HashSet<Section>()
                if (kvEntry != null) present.add(Section.KV)
                if (dbEntry != null) present.add(Section.DB)
                if (configCount > 0) present.add(Section.CONFIG)
                val sections = declared.filterTo(HashSet()) { it in present }
                if (sections.isEmpty()) return null

                Preview(
                    versionName = meta.versionName ?: "",
                    createdAt = meta.createdAt,
                    sections = sections,
                    kvCount = if (kvEntry != null) countKv(zip, kvEntry) else 0,
                    dbBytes = dbEntry?.size ?: 0L,
                    configCount = configCount,
                )
            }
        } catch (e: Throwable) {
            null
        }
    }

    /** 只读 meta.json 判断 [file] 是否本应用产出的备份，用于恢复前的快速校验。 */
    @JvmStatic
    fun hasBackupMark(file: File): Boolean = preview(file) != null

    private fun presentSections(staging: File, declared: Set<Section>): Set<Section> {
        return declared.filterTo(HashSet()) { section ->
            when (section) {
                Section.KV -> File(staging, ENTRY_KV).isFile
                Section.DB -> File(staging, ENTRY_DB).isFile
                Section.CONFIG -> File(staging, ENTRY_CONFIG_PREFIX).isDirectory
            }
        }
    }

    private fun sectionsOf(meta: Meta): Set<Section>? {
        val declared = meta.sections ?: return allSections()
        if (declared.isEmpty()) return null
        val known = Section.values().filter { it.id in declared }.toSet()
        return known.ifEmpty { null }
    }

    private fun writeMeta(context: Context, zip: ZipOutputStream, sections: Set<Section>) {
        val meta = Meta(
            app = APP_MARK,
            schema = SCHEMA_VERSION,
            versionName = DefaultConfig.appVersionName(context) ?: "",
            createdAt = System.currentTimeMillis(),
            sections = sections.map { it.id },
        )
        zip.putNextEntry(ZipEntry(ENTRY_META))
        zip.write(gson.toJson(meta).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    /** 写入 kv.json，返回写入的键数量；为空时不写条目。 */
    private fun writeKv(zip: ZipOutputStream): Int {
        // WebDAV 凭据绑定本机 Keystore，既不该跨设备迁移，也不该在恢复时覆盖当前配置
        val values = KV.exportAll().filterKeys { !it.startsWith(KVKeys.WEBDAV_PREFIX) }
        if (values.isEmpty()) return 0
        zip.putNextEntry(ZipEntry(ENTRY_KV))
        zip.write(gson.toJson(values).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        return values.size
    }

    private fun writeDatabase(context: Context, zip: ZipOutputStream): Boolean {
        val tmp = File(context.cacheDir, "avbox-backup.db")
        return try {
            if (AppDataManager.backup(tmp) && tmp.isFile) {
                zip.putNextEntry(ZipEntry(ENTRY_DB))
                tmp.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                true
            } else {
                false
            }
        } finally {
            tmp.delete()
        }
    }

    /** 写入本地源目录，返回写入的文件数量。 */
    private fun writeConfigDir(zip: ZipOutputStream): Int {
        val root = configDir()
        if (!root.isDirectory) return 0
        var count = 0
        root.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val relative = file.relativeTo(root).invariantSeparatorsPath
            if (relative.isEmpty()) return@forEach
            zip.putNextEntry(ZipEntry("$ENTRY_CONFIG_PREFIX/$relative"))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            count++
        }
        return count
    }

    private fun readMeta(staging: File): Meta? {
        val file = File(staging, ENTRY_META)
        if (!file.isFile) return null
        return try {
            gson.fromJson(file.readText(Charsets.UTF_8), Meta::class.java)
        } catch (e: Throwable) {
            null
        }
    }

    private fun readMeta(zip: ZipFile): Meta? {
        val entry = zip.getEntry(ENTRY_META) ?: return null
        return try {
            val text = zip.getInputStream(entry).use { String(it.readBytes(), Charsets.UTF_8) }
            gson.fromJson(text, Meta::class.java)
        } catch (e: Throwable) {
            null
        }
    }

    private fun readKv(staging: File): Map<String, String>? {
        val file = File(staging, ENTRY_KV)
        if (!file.isFile) return null
        return try {
            val type = object : TypeToken<Map<String, String>>() {}.type
            gson.fromJson<Map<String, String>>(file.readText(Charsets.UTF_8), type)
        } catch (e: Throwable) {
            null
        }
    }

    private fun countKv(zip: ZipFile, entry: ZipEntry): Int {
        return try {
            val text = zip.getInputStream(entry).use { String(it.readBytes(), Charsets.UTF_8) }
            val type = object : TypeToken<Map<String, String>>() {}.type
            val values = gson.fromJson<Map<String, String>>(text, type)
            values?.size ?: 0
        } catch (e: Throwable) {
            0
        }
    }

    private fun replaceConfigDir(staging: File) {
        val target = configDir()
        FileUtils.recursiveDelete(target)
        target.mkdirs()
        staging.copyRecursively(target, overwrite = true)
    }

    private fun configDir(): File = File(FileUtils.externalFilesPath(), ENTRY_CONFIG_PREFIX)

    private fun unzip(input: InputStream, target: File) {
        val rootPath = target.canonicalFile.path
        ZipInputStream(input).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                val outFile = File(target, entry.name)
                val outPath = outFile.canonicalFile.path
                if (outPath != rootPath && !outPath.startsWith(rootPath + File.separator)) {
                    throw IllegalStateException("zip entry out of bounds: " + entry.name) // i18n: keep(异常消息)
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }
}
