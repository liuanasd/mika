package com.wangzan101.mika.core.agent

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppIntentRouterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sampleConfig = """
        {
          "version": 1,
          "routes": [
            {
              "id": "sys_device_info",
              "keywords": ["关于手机", "about phone"],
              "action": "android.settings.DEVICE_INFO_SETTINGS",
              "fallbackPackage": "com.android.settings"
            },
            {
              "id": "sys_app_details",
              "keywords": ["应用详情"],
              "action": "android.settings.APPLICATION_DETAILS_SETTINGS",
              "uriTemplate": "package:{package}",
              "fallbackPackage": "com.android.settings"
            },
            {
              "id": "unsafe_file_scheme",
              "keywords": ["恶意文件"],
              "action": "android.intent.action.VIEW",
              "uriTemplate": "file:///etc/passwd"
            },
            {
              "id": "unsafe_shell_chars",
              "keywords": ["恶意命令"],
              "action": "android.intent.action.VIEW",
              "uriTemplate": "https://example.com;rm -rf /"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun loadsSafeRoutesAndDropsUnsafeEntries() {
        val routes = AppIntentRouter.load(null, sampleConfig)
        assertEquals(2, routes.size)
        assertTrue(routes.none { it.id.startsWith("unsafe_") })
    }

    @Test
    fun hotOverrideTakesPrecedenceAndFallsBackWhenCorrupted() {
        val overrideFile = File(tmp.root, "app_intents.json")
        overrideFile.writeText("{ broken json")
        val fallbackRoutes = AppIntentRouter.load(overrideFile, sampleConfig)
        assertEquals(2, fallbackRoutes.size)

        overrideFile.writeText(
            """
            {"version":1,"routes":[{"id":"sys_wifi","keywords":["wifi设置"],"action":"android.settings.WIFI_SETTINGS","fallbackPackage":"com.android.settings"}]}
            """.trimIndent(),
        )
        val overridden = AppIntentRouter.load(overrideFile, sampleConfig)
        assertEquals(1, overridden.size)
        assertEquals("sys_wifi", overridden[0].id)
    }

    @Test
    fun resolvesTemplatePlaceholdersAndDirectLaunchFallsBackOnFailure() = runBlocking {
        val routes = AppIntentRouter.load(null, sampleConfig)

        val detailMatch = AppIntentRouter.match("打开 com.android.settings 的应用详情", routes)
        assertEquals("sys_app_details", detailMatch?.first?.id)
        assertEquals("package:com.android.settings", detailMatch?.second)

        assertNull(AppIntentRouter.match("查看应用详情", routes))

        var openedAction: String? = null
        val okPort = object : AppIntentRouter.DirectIntentPort {
            override suspend fun openIntent(action: String?, uri: String?, packageName: String?): Boolean {
                openedAction = action
                return true
            }
            override suspend fun launchPackage(packageName: String): Boolean = false
        }
        val direct = AppIntentRouter.tryDirectLaunch("打开系统设置进入关于手机查看版本", routes, okPort)
        assertTrue(direct is AppIntentRouter.DirectOutcome.DirectOpened)
        assertEquals("android.settings.DEVICE_INFO_SETTINGS", openedAction)

        var launchedFallback: String? = null
        val fallbackPort = object : AppIntentRouter.DirectIntentPort {
            override suspend fun openIntent(action: String?, uri: String?, packageName: String?): Boolean = false
            override suspend fun launchPackage(packageName: String): Boolean {
                launchedFallback = packageName
                return true
            }
        }
        val degraded = AppIntentRouter.tryDirectLaunch("打开关于手机", routes, fallbackPort)
        assertTrue(degraded is AppIntentRouter.DirectOutcome.FallbackLaunched)
        assertEquals("com.android.settings", launchedFallback)
    }
}
