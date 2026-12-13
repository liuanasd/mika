package com.wangzan101.mika.capsule.ui

import androidx.compose.runtime.Composable
import com.wangzan101.mika.R
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RadioRow

object CapsuleSettingsCopy {
    val TITLE: String get() = tr(R.string.capsule_settings_title)
    fun label(mode: CapsuleMode) = tr(
        if (mode == CapsuleMode.Off) R.string.capsule_mode_off else R.string.capsule_mode_tasks
    )
}

@Composable
fun CapsuleScreen(mode: CapsuleMode, onMode: (CapsuleMode) -> Unit, onBack: () -> Unit) {
    PageScaffold(CapsuleSettingsCopy.TITLE, onBack) {
        GroupCard {
            RadioRow(CapsuleSettingsCopy.label(CapsuleMode.DuringTasks),
                selected = mode != CapsuleMode.Off, onClick = { onMode(CapsuleMode.DuringTasks) }, first = true)
            RadioRow(CapsuleSettingsCopy.label(CapsuleMode.Off),
                selected = mode == CapsuleMode.Off, onClick = { onMode(CapsuleMode.Off) }, first = false)
        }
    }
}
