package com.github.avbox.osc.data

import android.content.Context

import com.github.avbox.osc.io.FileUtils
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
 *   meta.json   备份元信息
 *   kv.json     键 -> 已编码字符串
 *   db/tvbox.db 数据库文件（可能缺失）
 *   config/...  本地源文件（可能缺失）
 */
object BackupManager {

    private const val APP_MARK = "AVBox"
    private const val SCHEMA_VERSION = 1

    private const val ENTRY_META = "meta.json"
    private const val ENTRY_KV = "kv.json"
    private const val ENTRY_DB = "db/tvbox.db"
    private const val ENTRY_CONFIG_PREFIX = "config"

    private const val STAGING_NAME = "avbox-restore"

    private val gson = GsonBuilder().setPrettyPrinting().create()

    data class Meta(
        val app: String? = null,
        val schema: Int = 0,
        val versionName: String? = null,
        val createdAt: Long = 0L,
    )

    /** 把当前数据写入 [output]，成功返回 true。 */
    @JvmStatic
    fun backup(context: Context, output: OutputStream): Boolean {
        return try {
            KV.sync()
            ZipOutputStream(output).use { zip ->
                writeMeta(context, zip)
                writeKv(zip)
                writeDatabase(context, zip)
                writeConfigDir(zip)
            }
            true
        } catch (e: Throwable) {
            false
        }
    }

    /** 把当前数据写入 [file]，成功返回 true。 */
    @JvmStatic
    fun backupTo(context: Context, file: File): Boolean {
        return try {
            file.parentFile?.mkdirs()
            file.outputStream().use { backup(context, it) }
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

            val kvValues = readKv(staging) ?: return false

            val dbFile = File(staging, ENTRY_DB)
            val hasDb = dbFile.isFile

            val configStaging = File(staging, ENTRY_CONFIG_PREFIX)
            val hasConfig = configStaging.isDirectory

            // 校验全部通过后再落盘，避免中途失败留下半个状态
            KV.importAll(kvValues, KVKeys.WEBDAV_PREFIX)
            if (hasDb) AppDataManager.restore(dbFile)
            if (hasConfig) replaceConfigDir(configStaging)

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

    /** 只读 meta.json 判断 [file] 是否本应用产出的备份，用于恢复前的快速校验。 */
    @JvmStatic
    fun hasBackupMark(file: File): Boolean {
        return try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry(ENTRY_META) ?: return false
                val text = zip.getInputStream(entry).use { input ->
                    String(input.readBytes(), Charsets.UTF_8)
                }
                val meta = gson.fromJson(text, Meta::class.java)
                meta != null && meta.app == APP_MARK && meta.schema <= SCHEMA_VERSION
            }
        } catch (e: Throwable) {
            false
        }
    }

    private fun writeMeta(context: Context, zip: ZipOutputStream) {
        val meta = Meta(
            app = APP_MARK,
            schema = SCHEMA_VERSION,
            versionName = DefaultConfig.appVersionName(context) ?: "",
            createdAt = System.currentTimeMillis(),
        )
        zip.putNextEntry(ZipEntry(ENTRY_META))
        zip.write(gson.toJson(meta).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeKv(zip: ZipOutputStream) {
        // WebDAV 凭据绑定本机 Keystore，既不该跨设备迁移，也不该在恢复时覆盖当前配置
        val values = KV.exportAll().filterKeys { !it.startsWith(KVKeys.WEBDAV_PREFIX) }
        zip.putNextEntry(ZipEntry(ENTRY_KV))
        zip.write(gson.toJson(values).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeDatabase(context: Context, zip: ZipOutputStream) {
        val tmp = File(context.cacheDir, "avbox-backup.db")
        try {
            if (AppDataManager.backup(tmp) && tmp.isFile) {
                zip.putNextEntry(ZipEntry(ENTRY_DB))
                tmp.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        } finally {
            tmp.delete()
        }
    }

    private fun writeConfigDir(zip: ZipOutputStream) {
        val root = configDir()
        if (!root.isDirectory) return
        root.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val relative = file.relativeTo(root).invariantSeparatorsPath
            if (relative.isEmpty()) return@forEach
            zip.putNextEntry(ZipEntry("$ENTRY_CONFIG_PREFIX/$relative"))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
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
