@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.github.avbox.osc.ui.page

import android.net.Uri
import android.widget.Toast

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

import com.github.avbox.osc.R
import com.github.avbox.osc.ui.components.AVBoxAlertDialog
import com.github.avbox.osc.ui.components.AVBoxBottomSheet
import com.github.avbox.osc.ui.components.AppTopBarScaffold
import com.github.avbox.osc.ui.components.SettingsCard
import com.github.avbox.osc.ui.components.SettingsCardPosition
import com.github.avbox.osc.ui.components.SettingsGroup
import com.github.avbox.osc.ui.components.SettingsRow
import com.github.avbox.osc.ui.components.SettingsSwitchRow
import com.github.avbox.osc.ui.components.TopBarActionBox
import com.github.avbox.osc.util.restartAppWithDelay

import kotlinx.coroutines.launch

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupRestoreScreen(
    onNavigateBack: () -> Unit,
    vm: BackupRestoreViewModel = viewModel(),
) {
    val state by vm.state
    val context = LocalContext.current
    val listState = rememberScrollState()

    var configSheet by remember { mutableStateOf(false) }
    var remoteSheet by remember { mutableStateOf(false) }
    var pendingLocalRestore by remember { mutableStateOf<Uri?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.backupToLocal(context, uri) { error ->
            toast(context, if (error == BackupError.NONE) R.string.toast_backup_success else R.string.toast_backup_failed)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) pendingLocalRestore = uri
    }

    AppTopBarScaffold(
        titleContent = {
            Text(
                text = stringResource(R.string.backup_restore_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        navigationIcon = {
            TopBarActionBox(
                R.drawable.ic_arrow_left,
                stringResource(R.string.common_back),
                onClick = onNavigateBack,
            )
        },
    ) { topPad, _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(listState)
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            Spacer(Modifier.height(topPad + 8.dp))

            SettingsGroup(title = stringResource(R.string.backup_group_local)) {
                SettingsCard(SettingsCardPosition.FIRST) {
                    SettingsRow(
                        title = stringResource(R.string.backup_local_export),
                        subtitle = stringResource(R.string.backup_local_export_subtitle),
                        iconRes = R.drawable.ic_settings_backup,
                        onClick = { exportLauncher.launch(localBackupName()) },
                    )
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    SettingsRow(
                        title = stringResource(R.string.backup_local_import),
                        subtitle = stringResource(R.string.backup_local_import_subtitle),
                        iconRes = R.drawable.ic_settings_restore,
                        onClick = { importLauncher.launch(BackupMimeTypes) },
                    )
                }
            }

            SettingsGroup(title = stringResource(R.string.backup_group_webdav)) {
                SettingsCard(SettingsCardPosition.FIRST) {
                    SettingsRow(
                        title = stringResource(R.string.backup_webdav_config),
                        subtitle = if (state.configured) state.url
                        else stringResource(R.string.backup_webdav_config_subtitle),
                        valueText = stringResource(
                            if (state.configured) R.string.backup_webdav_configured
                            else R.string.backup_webdav_unconfigured
                        ),
                        iconRes = R.drawable.ic_settings_doh,
                        onClick = { configSheet = true },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = stringResource(R.string.backup_webdav_upload),
                        subtitle = stringResource(R.string.backup_webdav_upload_subtitle),
                        iconRes = R.drawable.ic_settings_backup,
                        enabled = state.configured,
                        onClick = {
                            vm.backupToRemote(context) { error -> toastError(context, error, R.string.toast_backup_success) }
                        },
                    )
                }
                SettingsCard(SettingsCardPosition.MIDDLE) {
                    SettingsRow(
                        title = stringResource(R.string.backup_webdav_download),
                        subtitle = stringResource(R.string.backup_webdav_download_subtitle),
                        iconRes = R.drawable.ic_settings_restore,
                        enabled = state.configured,
                        onClick = { remoteSheet = true },
                    )
                }
                SettingsCard(SettingsCardPosition.LAST) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.backup_webdav_clean),
                        subtitle = stringResource(R.string.backup_webdav_clean_subtitle, BackupRestoreViewModel.KEEP_COUNT),
                        checked = state.autoClean,
                        onCheckedChange = { vm.setAutoClean(it) },
                    )
                }
            }

            SettingsGroup(title = null) {
                SettingsCard(SettingsCardPosition.SINGLE) {
                    Text(
                        text = stringResource(R.string.backup_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                    )
                }
            }
        }
    }

    if (configSheet) {
        WebDavConfigSheet(
            initialUrl = state.url,
            initialUser = state.username,
            initialPassword = state.password,
            initialDir = state.remoteDir,
            onDismiss = { configSheet = false },
            onTest = { url, user, password, dir, onResult ->
                vm.testConnection(url, user, password, dir) { error -> onResult(error) }
            },
            onSave = { url, user, password, dir ->
                configSheet = false
                vm.saveConfig(url, user, password, dir, state.autoClean)
            },
        )
    }

    if (remoteSheet) {
        RemoteBackupSheet(
            load = { vm.fetchRemote() },
            deleteFile = { name -> vm.deleteRemoteFile(name) },
            onRestore = { name ->
                remoteSheet = false
                vm.restoreFromRemote(context, name) { error -> afterRestore(context, error) }
            },
            onDismiss = { remoteSheet = false },
        )
    }

    val localUri = pendingLocalRestore
    if (localUri != null) {
        ConfirmRestoreDialog(
            onDismiss = { pendingLocalRestore = null },
            onConfirm = {
                pendingLocalRestore = null
                vm.restoreFromLocal(context, localUri) { error -> afterRestore(context, error) }
            },
        )
    }

    val task = state.task
    if (task != null) {
        TaskDialog(kind = task, progress = state.progress)
    }
}

@Composable
private fun TaskDialog(kind: BackupTaskKind, progress: Int) {
    AVBoxAlertDialog(
        onDismissRequest = {},
        dismissible = false,
        title = { Text(stringResource(taskTitleRes(kind))) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (progress in 0..99) {
                    Text(
                        text = stringResource(R.string.backup_progress_percent, progress),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
        },
        confirmButton = {},
    )
}

@Composable
private fun ConfirmRestoreDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AVBoxAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_restore_confirm)) },
        text = { Text(stringResource(R.string.backup_restore_confirm_text)) },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.common_confirm))
            }
        },
    )
}

@Composable
private fun WebDavConfigSheet(
    initialUrl: String,
    initialUser: String,
    initialPassword: String,
    initialDir: String,
    onDismiss: () -> Unit,
    onTest: (String, String, String, String, (BackupError) -> Unit) -> Unit,
    onSave: (String, String, String, String) -> Unit,
) {
    var url by remember { mutableStateOf(initialUrl) }
    var user by remember { mutableStateOf(initialUser) }
    var password by remember { mutableStateOf(initialPassword) }
    var dir by remember { mutableStateOf(initialDir) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<BackupError?>(null) }

    AVBoxBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.backup_webdav_sheet_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.backup_webdav_url)) },
                placeholder = { Text(stringResource(R.string.backup_webdav_url_hint)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = user,
                onValueChange = { user = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.backup_webdav_user)) },
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.backup_webdav_password)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            OutlinedTextField(
                value = dir,
                onValueChange = { dir = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.backup_webdav_dir)) },
                placeholder = { Text(stringResource(R.string.backup_webdav_dir_hint)) },
            )
            if (testResult != null) {
                Text(
                    text = stringResource(
                        if (testResult == BackupError.NONE) R.string.backup_test_ok
                        else R.string.backup_test_failed
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (testResult == BackupError.NONE) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        testing = true
                        testResult = null
                        onTest(url, user, password, dir) { error ->
                            testing = false
                            testResult = error
                        }
                    },
                    enabled = !testing,
                ) {
                    if (testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.backup_webdav_test))
                }
                TextButton(onClick = { onSave(url, user, password, dir) }) {
                    Text(stringResource(R.string.backup_webdav_save))
                }
            }
        }
    }
}

@Composable
private fun RemoteBackupSheet(
    load: suspend () -> RemoteFetch,
    deleteFile: suspend (String) -> BackupError,
    onRestore: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var files by remember { mutableStateOf<List<RemoteBackupUi>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<BackupError?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(generation) {
        loading = true
        error = null
        val result = load()
        files = result.files
        error = if (result.error == BackupError.NONE) null else result.error
        loading = false
    }

    AVBoxBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.backup_webdav_list_title),
        isScrollable = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
        ) {
            when {
                loading -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.backup_webdav_list_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                error != null -> Text(
                    text = stringResource(errorRes(error!!)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 24.dp),
                )

                files.isEmpty() -> Text(
                    text = stringResource(R.string.backup_webdav_list_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )

                else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    files.forEach { file ->
                        val confirmingDelete = pendingDelete == file.name
                        val confirmingRestore = pendingRestore == file.name
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val detail = listOf(file.timeText, file.sizeText)
                                    .filter { it.isNotEmpty() }
                                    .joinToString(" · ")
                                if (detail.isNotEmpty()) {
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            when {
                                confirmingDelete -> {
                                    TextButton(onClick = { pendingDelete = null }) {
                                        Text(stringResource(R.string.common_cancel))
                                    }
                                    TextButton(onClick = {
                                        pendingDelete = null
                                        scope.launch {
                                            val result = deleteFile(file.name)
                                            if (result == BackupError.NONE) {
                                                files = files.filterNot { it.name == file.name }
                                            } else {
                                                error = result
                                            }
                                        }
                                    }) {
                                        Text(
                                            text = stringResource(R.string.backup_delete),
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }

                                confirmingRestore -> {
                                    TextButton(onClick = { pendingRestore = null }) {
                                        Text(stringResource(R.string.common_cancel))
                                    }
                                    TextButton(onClick = {
                                        pendingRestore = null
                                        onRestore(file.name)
                                    }) {
                                        Text(
                                            text = stringResource(R.string.backup_webdav_restore_action),
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }

                                else -> {
                                    TextButton(onClick = {
                                        pendingRestore = null
                                        pendingDelete = file.name
                                    }) {
                                        Text(stringResource(R.string.backup_delete))
                                    }
                                    TextButton(onClick = {
                                        pendingDelete = null
                                        pendingRestore = file.name
                                    }) {
                                        Text(stringResource(R.string.backup_webdav_restore_action))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = { generation++ }, enabled = !loading) {
                    Text(stringResource(R.string.backup_webdav_refresh))
                }
            }
        }
    }
}

private fun taskTitleRes(kind: BackupTaskKind): Int = when (kind) {
    BackupTaskKind.LOCAL_BACKUP -> R.string.backup_progress_backup
    BackupTaskKind.LOCAL_RESTORE -> R.string.backup_progress_restore
    BackupTaskKind.WEBDAV_TEST -> R.string.backup_progress_test
    BackupTaskKind.WEBDAV_LIST -> R.string.backup_progress_list
    BackupTaskKind.WEBDAV_UPLOAD -> R.string.backup_progress_upload
    BackupTaskKind.WEBDAV_DOWNLOAD -> R.string.backup_progress_download
}

private fun errorRes(error: BackupError): Int = when (error) {
    BackupError.NONE -> 0
    BackupError.NOT_CONFIGURED -> R.string.backup_error_not_configured
    BackupError.BAD_ADDRESS -> R.string.backup_error_bad_address
    BackupError.NETWORK -> R.string.backup_error_network
    BackupError.AUTH -> R.string.backup_error_auth
    BackupError.NOT_FOUND -> R.string.backup_error_not_found
    BackupError.PERMISSION -> R.string.backup_error_permission
    BackupError.REMOTE -> R.string.backup_error_remote
    BackupError.LOCAL_BACKUP -> R.string.toast_backup_failed
    BackupError.INVALID_BACKUP -> R.string.toast_restore_failed
}

private fun toast(context: android.content.Context, res: Int) {
    Toast.makeText(context, context.getString(res), Toast.LENGTH_SHORT).show()
}

private fun toastError(context: android.content.Context, error: BackupError, successRes: Int = 0) {
    val res = if (error == BackupError.NONE) successRes else errorRes(error)
    if (res == 0) return
    Toast.makeText(context, context.getString(res), Toast.LENGTH_LONG).show()
}

private fun afterRestore(context: android.content.Context, error: BackupError) {
    if (error == BackupError.NONE) {
        Toast.makeText(context, context.getString(R.string.toast_restore_success), Toast.LENGTH_LONG).show()
        restartAppWithDelay(context)
    } else {
        Toast.makeText(context, context.getString(errorRes(error)), Toast.LENGTH_LONG).show()
    }
}

private fun localBackupName(): String =
    "avbox-backup-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".zip"

private val BackupMimeTypes = arrayOf("application/zip", "application/octet-stream", "*/*")
