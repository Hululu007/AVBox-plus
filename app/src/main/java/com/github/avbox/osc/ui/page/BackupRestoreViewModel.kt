package com.github.avbox.osc.ui.page

import android.content.Context
import android.net.Uri

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import com.github.avbox.osc.data.BackupManager
import com.github.avbox.osc.data.WebDavConfig
import com.github.avbox.osc.data.WebDavStore
import com.github.avbox.osc.net.WebDavClient
import com.github.avbox.osc.net.WebDavEntry
import com.github.avbox.osc.net.WebDavException
import com.github.avbox.osc.util.AppContextHolder
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** 正在执行的任务，界面据此决定进度文案。 */
enum class BackupTaskKind {
    LOCAL_BACKUP,
    LOCAL_RESTORE,
    WEBDAV_TEST,
    WEBDAV_LIST,
    WEBDAV_UPLOAD,
    WEBDAV_DOWNLOAD,
}

/** 失败原因，界面层映射成本地化文案。 */
enum class BackupError {
    NONE,
    NOT_CONFIGURED,
    BAD_ADDRESS,
    NETWORK,
    AUTH,
    NOT_FOUND,
    PERMISSION,
    REMOTE,
    LOCAL_BACKUP,
    INVALID_BACKUP,
}

/** 备份内容分类，界面据此勾选，与 [com.github.avbox.osc.data.BackupManager.Section] 一一对应。 */
enum class BackupContent {
    SETTINGS,
    RECORDS,
    LOCAL_FILES;

    companion object {
        val ALL: Set<BackupContent> = values().toSet()
    }
}

/** 恢复前预览：备份包已落到 [file]，确认后直接用它恢复，不再重复下载或复制。 */
data class RestorePreviewUi(
    val file: File,
    val versionName: String,
    val createdAt: Long,
    val settingsCount: Int,
    val recordsBytes: Long,
    val localFileCount: Int,
    val sections: Set<BackupContent>,
)

/** 远端备份条目，只保留界面要显示的字段。 */
data class RemoteBackupUi(
    val name: String,
    val displayName: String,
    val sizeText: String,
    val timeText: String,
)

/** 远端列表拉取结果。 */
data class RemoteFetch(
    val error: BackupError,
    val files: List<RemoteBackupUi> = emptyList(),
)

data class BackupRestoreState(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val remoteDir: String = KVKeys.WEBDAV_DIR_DEFAULT,
    val autoClean: Boolean = KVKeys.WEBDAV_AUTO_CLEAN_DEFAULT,
    val configured: Boolean = false,
    val contents: Set<BackupContent> = BackupContent.ALL,
    val localCount: Int = 0,
    val localSizeText: String = "",
    val task: BackupTaskKind? = null,
    val progress: Int = -1,
)

class BackupRestoreViewModel : ViewModel() {

    private var config: WebDavConfig = WebDavConfig()

    private val _state = mutableStateOf(BackupRestoreState())

    val state: State<BackupRestoreState> = _state

    private val restoring = AtomicBoolean(false)

    init {
        reload()
        _state.value = _state.value.copy(contents = loadContents())
    }

    fun reload() {
        config = WebDavStore.load()
        _state.value = _state.value.copy(
            url = config.url,
            username = config.username,
            password = config.password,
            remoteDir = WebDavStore.normalizeDir(config.remoteDir),
            autoClean = config.autoClean,
            configured = config.isConfigured && config.username.isNotBlank(),
        )
    }

    fun saveConfig(url: String, username: String, password: String, remoteDir: String, autoClean: Boolean) {
        val next = WebDavConfig(
            url = url.trim(),
            username = username.trim(),
            password = password,
            remoteDir = WebDavStore.normalizeDir(remoteDir),
            autoClean = autoClean,
        )
        config = next
        _state.value = _state.value.copy(
            url = next.url,
            username = next.username,
            password = next.password,
            remoteDir = next.remoteDir,
            autoClean = next.autoClean,
            configured = next.url.isNotBlank() && next.username.isNotBlank(),
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { WebDavStore.save(next) }
        }
    }

    fun setAutoClean(enabled: Boolean) {
        config = config.copy(autoClean = enabled)
        _state.value = _state.value.copy(autoClean = enabled)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { WebDavStore.setAutoClean(enabled) }
        }
    }

    /** 保存选择性备份的勾选结果；至少保留一项，避免产出空包。 */
    fun setContents(next: Set<BackupContent>) {
        val normalized = next.ifEmpty { BackupContent.ALL }
        _state.value = _state.value.copy(contents = normalized)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                KV.put(KVKeys.BACKUP_SECTIONS, normalized.joinToString(",") { it.name })
            }
        }
    }

    /** 校验服务器连通性。只使用传入参数，不写入配置，避免打断正在编辑的弹层。 */
    fun testConnection(
        url: String,
        username: String,
        password: String,
        remoteDir: String,
        onResult: (BackupError) -> Unit,
    ) {
        val target = WebDavConfig(
            url = url.trim(),
            username = username.trim(),
            password = password,
            remoteDir = WebDavStore.normalizeDir(remoteDir),
        )
        if (target.url.isBlank() || target.username.isBlank()) {
            onResult(BackupError.NOT_CONFIGURED)
            return
        }
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    clientOf(target).test()
                    BackupError.NONE
                } catch (e: Throwable) {
                    mapError(e)
                }
            }
            onResult(error)
        }
    }

    /** 系统选择器拿到的包先落盘再预览，确认前不覆盖任何数据。 */
    fun prepareFromUri(context: Context, uri: Uri, onResult: (RestorePreviewUi?, BackupError) -> Unit) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val preview = withContext(Dispatchers.IO) {
                val staged = File(appContext.cacheDir, STAGED_PREVIEW)
                try {
                    val copied = try {
                        appContext.contentResolver.openInputStream(uri)?.use { input ->
                            staged.outputStream().use { output -> input.copyTo(output) }
                            true
                        } ?: false
                    } catch (e: Throwable) {
                        false
                    }
                    val result = if (copied) previewOf(staged) else null
                    if (result == null) staged.delete()
                    result
                } catch (e: Throwable) {
                    staged.delete()
                    null
                }
            }
            onResult(preview, if (preview == null) BackupError.INVALID_BACKUP else BackupError.NONE)
        }
    }

    fun backupToRemote(context: Context, onResult: (BackupError) -> Unit) {
        if (!ensureConfigured(onResult)) return
        val appContext = context.applicationContext
        val snapshotConfig = config
        val sections = sectionsOf(_state.value.contents)
        launchTask(BackupTaskKind.WEBDAV_UPLOAD, {
            val local = File(appContext.cacheDir, STAGED_UPLOAD)
            try {
                if (!BackupManager.backupTo(appContext, local, sections)) return@launchTask BackupError.LOCAL_BACKUP
                val client = clientOf(snapshotConfig)
                val name = backupFileName()
                client.upload(local, name) { percent -> postProgress(percent) }
                if (snapshotConfig.autoClean) cleanOld(client)
                BackupError.NONE
            } catch (e: Throwable) {
                mapError(e)
            } finally {
                local.delete()
            }
        }, onResult)
    }

    /** 供远端列表弹层按需拉取，不写入页面状态。 */
    suspend fun fetchRemote(): RemoteFetch = withContext(Dispatchers.IO) {
        if (config.url.isBlank() || config.username.isBlank()) {
            return@withContext RemoteFetch(BackupError.NOT_CONFIGURED)
        }
        try {
            val files = clientOf(config).list()
                .filter { !it.isDir && it.name.endsWith(".zip", ignoreCase = true) }
                .map { toUi(it) }
            RemoteFetch(BackupError.NONE, files)
        } catch (e: Throwable) {
            RemoteFetch(mapError(e))
        }
    }

    suspend fun deleteRemoteFile(name: String): BackupError = withContext(Dispatchers.IO) {
        if (config.url.isBlank() || config.username.isBlank()) {
            BackupError.NOT_CONFIGURED
        } else {
            try {
                clientOf(config).delete(name)
                BackupError.NONE
            } catch (e: Throwable) {
                mapError(e)
            }
        }
    }

    /** 远程包先下载到缓存并预览，确认后直接用这份文件恢复，不重复下载。 */
    fun prepareRemote(context: Context, name: String, onResult: (RestorePreviewUi?, BackupError) -> Unit) {
        if (config.url.isBlank() || config.username.isBlank()) {
            onResult(null, BackupError.NOT_CONFIGURED)
            return
        }
        if (_state.value.task != null) return
        val appContext = context.applicationContext
        val snapshotConfig = config
        _state.value = _state.value.copy(task = BackupTaskKind.WEBDAV_DOWNLOAD, progress = -1)
        viewModelScope.launch {
            var error = BackupError.NONE
            val preview = withContext(Dispatchers.IO) {
                val local = File(appContext.cacheDir, STAGED_PREVIEW)
                try {
                    clientOf(snapshotConfig).download(name, local) { percent -> postProgress(percent) }
                    val result = previewOf(local)
                    if (result == null) {
                        local.delete()
                        error = BackupError.INVALID_BACKUP
                    }
                    result
                } catch (e: Throwable) {
                    local.delete()
                    error = mapError(e)
                    null
                }
            }
            _state.value = _state.value.copy(task = null, progress = -1)
            onResult(preview, error)
        }
    }

    /** 一键备份到固定目录，省掉每次手动选保存位置。 */
    fun backupToLocalNow(context: Context, onResult: (BackupError) -> Unit) {
        val appContext = context.applicationContext
        val sections = sectionsOf(_state.value.contents)
        launchTask(BackupTaskKind.LOCAL_BACKUP, {
            val dir = localBackupDir(appContext)
            if (!dir.isDirectory && !dir.mkdirs()) return@launchTask BackupError.LOCAL_BACKUP
            val target = File(dir, backupFileName())
            val ok = try {
                BackupManager.backupTo(appContext, target, sections)
            } catch (e: Throwable) {
                AppLog.e("backup_local_failed", e)
                false
            }
            if (!ok) target.delete()
            if (ok) refreshLocalSummary(appContext)
            if (ok) BackupError.NONE else BackupError.LOCAL_BACKUP
        }, onResult)
    }

    /** 供本地列表弹层按需拉取，不写入页面状态。 */
    suspend fun listLocal(): List<RemoteBackupUi> = withContext(Dispatchers.IO) {
        val context = AppContextHolder.context() ?: return@withContext emptyList()
        localFiles(context).map { toUi(it) }
    }

    suspend fun deleteLocalFile(name: String): BackupError = withContext(Dispatchers.IO) {
        val context = AppContextHolder.context() ?: return@withContext BackupError.PERMISSION
        val file = File(localBackupDir(context), name)
        if (file.exists() && !file.delete()) {
            BackupError.PERMISSION
        } else {
            refreshLocalSummary(context)
            BackupError.NONE
        }
    }

    /** 只读取本地包头部做预览，不复制文件。 */
    fun prepareLocal(context: Context, name: String, onResult: (RestorePreviewUi?, BackupError) -> Unit) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val (preview, error) = withContext(Dispatchers.IO) {
                val file = File(localBackupDir(appContext), name)
                if (!file.isFile) {
                    null to BackupError.NOT_FOUND
                } else {
                    val result = previewOf(file)
                    result to if (result == null) BackupError.INVALID_BACKUP else BackupError.NONE
                }
            }
            onResult(preview, error)
        }
    }

    /** 用预览阶段准备好的包执行恢复；缓存里的临时包用完即删。 */
    fun restorePrepared(context: Context, preview: RestorePreviewUi, onResult: (BackupError) -> Unit) {
        val appContext = context.applicationContext
        launchTask(BackupTaskKind.LOCAL_RESTORE, {
            try {
                restoreStaged(appContext, preview.file)
            } finally {
                if (preview.file.parentFile?.canonicalPath == appContext.cacheDir.canonicalPath) {
                    preview.file.delete()
                }
            }
        }, onResult)
    }

    fun localFile(context: Context, name: String): File? {
        val file = File(localBackupDir(context.applicationContext), name)
        return if (file.isFile) file else null
    }

    fun refreshLocalSummary(context: Context) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            val files = withContext(Dispatchers.IO) { localFiles(appContext) }
            val size = files.sumOf { it.length() }
            _state.value = _state.value.copy(
                localCount = files.size,
                localSizeText = formatSize(size),
            )
        }
    }

    private fun localFiles(context: Context): List<File> =
        localBackupDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(BACKUP_SUFFIX, ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    private fun previewOf(file: File): RestorePreviewUi? {
        val preview = BackupManager.preview(file) ?: return null
        return RestorePreviewUi(
            file = file,
            versionName = preview.versionName,
            createdAt = preview.createdAt,
            settingsCount = preview.kvCount,
            recordsBytes = preview.dbBytes,
            localFileCount = preview.configCount,
            sections = preview.sections.mapNotNull(::toContent).toSet(),
        )
    }

    private fun toContent(section: BackupManager.Section): BackupContent? = when (section) {
        BackupManager.Section.KV -> BackupContent.SETTINGS
        BackupManager.Section.DB -> BackupContent.RECORDS
        BackupManager.Section.CONFIG -> BackupContent.LOCAL_FILES
    }

    private fun sectionsOf(contents: Set<BackupContent>): Set<BackupManager.Section> {
        val result = HashSet<BackupManager.Section>()
        if (BackupContent.SETTINGS in contents) result.add(BackupManager.Section.KV)
        if (BackupContent.RECORDS in contents) result.add(BackupManager.Section.DB)
        if (BackupContent.LOCAL_FILES in contents) result.add(BackupManager.Section.CONFIG)
        return result
    }

    private fun loadContents(): Set<BackupContent> {
        // 显式给出 String 默认值，解码器才能按 String 解析（该键是后加的，注册表里兜底）
        val raw = try {
            KV.get<String>(KVKeys.BACKUP_SECTIONS, "")
        } catch (e: Throwable) {
            ""
        }
        if (raw.isBlank()) return BackupContent.ALL
        val ids = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val chosen = BackupContent.values().filter { it.name in ids }.toSet()
        return chosen.ifEmpty { BackupContent.ALL }
    }

    /**
     * 覆盖当前数据前先留一份本地快照，恢复失败时用快照回滚，避免数据半损。
     */
    private fun restoreStaged(context: Context, staged: File): BackupError {
        if (!restoring.compareAndSet(false, true)) return BackupError.INVALID_BACKUP
        try {
            if (!BackupManager.hasBackupMark(staged)) return BackupError.INVALID_BACKUP
            val safety = File(context.cacheDir, STAGED_SAFETY)
            val hasSafety = BackupManager.backupTo(context, safety)
            val ok = BackupManager.restoreFrom(context, staged)
            if (ok) {
                safety.delete()
                return BackupError.NONE
            }
            if (hasSafety) BackupManager.restoreFrom(context, safety)
            safety.delete()
            return BackupError.INVALID_BACKUP
        } finally {
            restoring.set(false)
        }
    }

    private fun cleanOld(client: WebDavClient) {
        try {
            val files = client.list()
                .filter { !it.isDir && it.name.endsWith(".zip", ignoreCase = true) }
                .sortedByDescending { it.modified }
            files.drop(KEEP_COUNT).forEach { client.delete(it.name) }
        } catch (e: Throwable) {
            // 清理失败不影响备份结果
        }
    }

    private fun ensureConfigured(onResult: (BackupError) -> Unit): Boolean {
        if (config.url.isNotBlank() && config.username.isNotBlank()) return true
        onResult(BackupError.NOT_CONFIGURED)
        return false
    }

    private fun clientOf(target: WebDavConfig): WebDavClient = WebDavClient(
        baseUrl = target.url,
        username = target.username,
        password = target.password,
        remoteDir = WebDavStore.normalizeDir(target.remoteDir),
    )

    private fun launchTask(
        kind: BackupTaskKind,
        block: suspend () -> BackupError,
        onResult: (BackupError) -> Unit,
    ) {
        if (_state.value.task != null) return
        _state.value = _state.value.copy(task = kind, progress = -1)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { block() }
            _state.value = _state.value.copy(task = null, progress = -1)
            onResult(result)
        }
    }

    private fun postProgress(percent: Int) {
        postState { it.copy(progress = percent) }
    }

    private fun postState(update: (BackupRestoreState) -> BackupRestoreState) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            _state.value = update(_state.value)
        }
    }

    private fun toUi(entry: WebDavEntry): RemoteBackupUi = RemoteBackupUi(
        name = entry.name,
        displayName = displayNameOf(entry.name),
        sizeText = formatSize(entry.size),
        timeText = formatTime(entry.modified),
    )

    private fun toUi(file: File): RemoteBackupUi = RemoteBackupUi(
        name = file.name,
        displayName = displayNameOf(file.name),
        sizeText = formatSize(file.length()),
        timeText = formatTime(file.lastModified()),
    )

    /** 列表里省掉统一的前后缀，只留时间戳，避免长文件名被截断后彼此难分。 */
    private fun displayNameOf(name: String): String {
        var display = name
        if (display.startsWith(BACKUP_PREFIX, ignoreCase = true)) {
            display = display.substring(BACKUP_PREFIX.length)
        }
        if (display.endsWith(BACKUP_SUFFIX, ignoreCase = true)) {
            display = display.substring(0, display.length - BACKUP_SUFFIX.length)
        }
        return display
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb)
        else String.format(Locale.US, "%.0f KB", kb)
    }

    private fun formatTime(millis: Long): String {
        if (millis <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
    }

    private fun backupFileName(): String =
        BACKUP_PREFIX + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + BACKUP_SUFFIX

    private fun mapError(e: Throwable): BackupError {
        val exception = e as? WebDavException ?: return BackupError.NETWORK
        return when (exception.kind) {
            WebDavException.Kind.CONFIG -> BackupError.BAD_ADDRESS
            WebDavException.Kind.NETWORK -> BackupError.NETWORK
            WebDavException.Kind.AUTH -> BackupError.AUTH
            WebDavException.Kind.NOT_FOUND -> BackupError.NOT_FOUND
            WebDavException.Kind.PERMISSION -> BackupError.PERMISSION
            WebDavException.Kind.REMOTE -> BackupError.REMOTE
        }
    }

    companion object {
        const val KEEP_COUNT = KVKeys.WEBDAV_KEEP_COUNT

        private const val BACKUP_PREFIX = "avbox-backup-"
        private const val BACKUP_SUFFIX = ".zip"
        private const val LOCAL_DIR = "backups"

        /** 外部私有目录，免权限且文件管理器可见；不可用时退回内部私有目录。 */
        fun localBackupDir(context: Context): File =
            context.getExternalFilesDir(LOCAL_DIR) ?: File(context.filesDir, LOCAL_DIR)

        private const val STAGED_UPLOAD = "avbox-webdav-upload.zip"
        private const val STAGED_PREVIEW = "avbox-preview.zip"
        private const val STAGED_SAFETY = "avbox-pre-restore.zip"
    }
}
