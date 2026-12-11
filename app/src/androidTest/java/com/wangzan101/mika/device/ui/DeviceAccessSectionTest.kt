package com.wangzan101.mika.device.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.ChineseUi
import com.wangzan101.mika.settings.DeviceAccessSettings
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.theme.MikaTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class DeviceAccessSectionTest {
    @get:Rule(order = Int.MIN_VALUE) val chinese = ChineseUi()
    @get:Rule val compose = createComposeRule()
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "device-access-ui-test")
    @After fun cleanup() { dir.deleteRecursively() }

    @Test fun noCredentialEditorAndCleanupRequiresExplicitConfirmation() {
        dir.mkdirs()
        val old = File(dir, "device-access.bin").apply { writeText("synthetic") }
        val settings = DeviceAccessSettings(dir, object : KeyCipher {
            override fun encrypt(plain: ByteArray): ByteArray = error("must not encrypt")
            override fun decrypt(data: ByteArray): ByteArray = error("must not decrypt")
        })
        compose.setContent { MikaTheme(dark = false, reduceMotion = true) {
            PageScaffold("电脑连接", {}) { DeviceAccessSection(settings) }
        } }
        compose.onNodeWithText("允许远程亮屏").assertIsDisplayed()
        compose.onNodeWithTag("device-access-credential").assertDoesNotExist()
        compose.onNodeWithText("移除旧锁屏数据").performScrollTo().performClick()
        compose.onNodeWithText("移除旧版锁屏数据？").assertIsDisplayed()
        assertTrue(old.exists())
        compose.onNodeWithText("确认移除").performClick()
        compose.waitUntil(5_000) { !old.exists() && !settings.config.value.legacyDataPresent }
        compose.onNodeWithTag("device-access-credential").assertDoesNotExist()
    }
}
