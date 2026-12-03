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

    fun backupToLocal(context: Context, uri: Uri, onResult: (BackupError) -> Unit) {
        val appContext = context.applicationContext
        launchTask(BackupTaskKind.LOCAL_BACKUP, {
            try {
                val ok = appContext.contentResolver.openOutputStream(uri)?.use { output ->
                    BackupManager.backup(appContext, output)
                } ?: false
                if (ok) BackupError.NONE else BackupError.LOCAL_BACKUP
            } catch (e: Throwable) {
                BackupError.LOCAL_BACKUP
            }
        }, onResult)
    }

    fun restoreFromLocal(context: Context, uri: Uri, onResult: (BackupError) -> Unit) {
        val appContext = context.applicationContext
        launchTask(BackupTaskKind.LOCAL_RESTORE, {
            val staged = File(appContext.cacheDir, STAGED_RESTORE)
            try {
                val copied = try {
                    appContext.contentResolver.openInputStream(uri)?.use { input ->
                        staged.outputStream().use { output -> input.copyTo(output) }
                        true
                    } ?: false
                } catch (e: Throwable) {
                    false
                }
                if (!copied) return@launchTask BackupError.INVALID_BACKUP
                restoreStaged(appContext, staged)
            } finally {
                staged.delete()
            }
        }, onResult)
    }

    fun backupToRemote(context: Context, onResult: (BackupError) -> Unit) {
        if (!ensureConfigured(onResult)) return
        val appContext = context.applicationContext
        val snapshotConfig = config
        launchTask(BackupTaskKind.WEBDAV_UPLOAD, {
            val local = File(appContext.cacheDir, STAGED_UPLOAD)
            try {
                if (!BackupManager.backupTo(appContext, local)) return@launchTask BackupError.LOCAL_BACKUP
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

    fun restoreFromRemote(context: Context, name: String, onResult: (BackupError) -> Unit) {
        if (!ensureConfigured(onResult)) return
        val appContext = context.applicationContext
        val snapshotConfig = config
        launchTask(BackupTaskKind.WEBDAV_DOWNLOAD, {
            val local = File(appContext.cacheDir, STAGED_RESTORE)
            try {
                clientOf(snapshotConfig).download(name, local) { percent -> postProgress(percent) }
                restoreStaged(appContext, local)
            } catch (e: Throwable) {
                mapError(e)
            } finally {
                local.delete()
            }
        }, onResult)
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

        private const val STAGED_UPLOAD = "avbox-webdav-upload.zip"
        private const val STAGED_RESTORE = "avbox-webdav-restore.zip"
        private const val STAGED_SAFETY = "avbox-pre-restore.zip"
    }
}
