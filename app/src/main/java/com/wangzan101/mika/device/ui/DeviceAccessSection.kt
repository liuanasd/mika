package com.wangzan101.mika.device.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.DeviceAccessSettings
import com.wangzan101.mika.settings.ui.SettingsFocusKey
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.RowActions
import com.wangzan101.mika.ui.components.focusHighlightTarget
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Wake-only permission and explicit legacy cleanup. No credential editor or auto-unlock switch. */
@Composable
fun DeviceAccessSection(settings: DeviceAccessSettings, localTasks: Boolean = false) {
    val config by settings.config.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmClear by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    fun change(action: () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { withContext(Dispatchers.IO) { action() } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }

    GroupLabel(stringResource(if (localTasks) R.string.device_manual_group else R.string.device_wake_group))
    GroupCard {
        if (localTasks) {
            ListRow(
                MikaIcons.Phone, stringResource(R.string.device_manual_title),
                note = stringResource(R.string.device_manual_note), first = true,
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.LOCK_SCREEN_TASKS),
            )
        } else {
            ListRow(
                MikaIcons.Desktop, stringResource(R.string.device_wake_title),
                note = stringResource(R.string.device_wake_note), first = true,
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.REMOTE_DEVICE_ACCESS),
            ) {
                MikaSwitch(config.enabled, { on -> change { settings.setEnabled(on) } },
                    Modifier.testTag("device-access-enabled"), enabled = !busy)
            }
        }
        ListRow(
            MikaIcons.Key, stringResource(R.string.device_legacy_title),
            stringResource(if (config.legacyDataPresent) R.string.device_legacy_present else R.string.device_legacy_absent),
            modifier = if (localTasks) Modifier.focusHighlightTarget(SettingsFocusKey.LOCK_SCREEN_CREDENTIAL) else Modifier,
        )
        if (config.legacyDataPresent) RowActions {
            MikaButton(stringResource(R.string.device_legacy_remove), { confirmClear = true },
                kind = ButtonKind.Tonal, size = ButtonSize.Small, enabled = !busy)
        }
    }
    FooterNote(stringResource(if (localTasks) R.string.device_manual_note else R.string.device_wake_note))
    if (failed) FooterNote(stringResource(R.string.device_legacy_operation_failed))

    if (confirmClear) MikaDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.device_legacy_confirm_title)) },
        text = { Text(stringResource(R.string.device_legacy_confirm_note)) },
        confirmButton = {
            TextButton(onClick = {
                confirmClear = false
                change { settings.clearLegacyCredential() }
            }, enabled = !busy) { Text(stringResource(R.string.device_legacy_confirm)) }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
