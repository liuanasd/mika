package com.wangzan101.mika.ui

import com.wangzan101.mika.cap.phone.a11y.LaunchVerification
import com.wangzan101.mika.cap.phone.a11y.OverlayExclusion
import com.wangzan101.mika.cap.phone.a11y.RectBounds
import com.wangzan101.mika.capsule.GlobalOverlayLayoutMath
import com.wangzan101.mika.chat.ui.AttachmentMessage
import com.wangzan101.mika.chat.ui.SlashMode
import com.wangzan101.mika.chat.ui.ToolPillFormat
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.i18n.ResFileTexts
import com.wangzan101.mika.i18n.UiText
import com.wangzan101.mika.ui.components.FramePacing
import com.wangzan101.mika.ui.components.IslandEffectMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiAndOverlayEnhancementsTest {
    @Test
    fun previouslyUnlabeledToolsAllHaveLocalizedLabelResources() {
        val newlyMapped = listOf(
            "phone_describe",
            "phone_find_visually",
            "web_describe",
            "web_find_visually",
            "do_each",
            "do_steps",
            "phone_open_link",
            "web_interact",
            "web_script",
            "profile_edit",
            "schedule_task",
            "spawn_agent",
            "task_memory_search",
            "task_memory_timeline",
            "task_memory_step",
            "view_past_screens",
            "conversation_search",
            "conversation_read",
            "notices_read",
            "list_device_directory_hints",
            "update_device_directory_description",
        )
        val tools = knownTools()
        val labels = ToolLabels(tools)
        val oldSource = UiText.source
        try {
            UiText.source = ResFileTexts.english
            newlyMapped.forEach { tool ->
                val rawOrDeclared = tools[tool]?.label ?: tool
                assertTrue("Missing TOOL_LABELS key for $tool ($rawOrDeclared)", rawOrDeclared in ToolLabels.TOOL_LABELS)
                val localized = labels.label(tool)
                assertTrue("Blank label for $tool", localized.isNotBlank())
                assertNotEquals("Fallback raw name returned for $tool", tool, localized)
            }
        } finally {
            UiText.source = oldSource
        }
    }

    @Test
    fun attachmentMessageSortsVideoExtensionsIntoVideosAndPreservesCompatibility() {
        assertTrue(AttachmentMessage.isVideo("demo.mp4"))
        assertTrue(AttachmentMessage.isVideo("clip.WEBM"))
        assertTrue(AttachmentMessage.isVideo("movie.mov"))
        assertFalse(AttachmentMessage.isVideo("report.pdf"))

        val body = buildString {
            appendLine("看看这个视频")
            appendLine("附件:/workspace/inbox/demo.mp4(1.2 MB)")
            appendLine("附件:/workspace/inbox/clip.WEBM(2.4 MB)")
            appendLine("附件:/workspace/inbox/movie.mov(4.0 MB)")
            append("附件:/workspace/inbox/report.pdf(512 KB)")
        }
        val parsed = AttachmentMessage.parse(body)
        assertEquals(3, parsed.videos.size)
        assertEquals(1, parsed.nonVideoFiles.size)
        assertEquals(4, parsed.files.size)
    }

    @Test
    fun toolPillFormatFoldsBeyondFourAndPrioritizesActiveTool() {
        val acts = (1..6).map { i ->
            RunEvent.Activity(i * 100L, i, "act", "tool_$i", effect = "ok", durationMs = 200L)
        }
        val folded = ToolPillFormat.visiblePills(acts, liveTool = null, expanded = false)
        assertEquals(3, folded.activities.size)
        assertEquals(3, folded.collapsedCount)
        assertFalse(folded.showRunning)
        assertEquals(listOf("tool_4", "tool_5", "tool_6"), folded.activities.map { it.label })

        val withLive = ToolPillFormat.visiblePills(acts, liveTool = "phone_tap", expanded = false)
        assertEquals(2, withLive.activities.size)
        assertEquals(4, withLive.collapsedCount)
        assertTrue(withLive.showRunning)

        val expanded = ToolPillFormat.visiblePills(acts, liveTool = "phone_tap", expanded = true)
        assertEquals(6, expanded.activities.size)
        assertEquals(0, expanded.collapsedCount)
        assertTrue(expanded.showRunning)
    }

    @Test
    fun globalOverlayLayoutClampsMaxWidthTo72PercentAndDragBounds() {
        val maxDp = GlobalOverlayLayoutMath.maxIslandWidthDp(400f)
        assertTrue(maxDp <= 400f * 0.72f + 0.01f)
        val clampedRight = GlobalOverlayLayoutMath.clampHorizontalOffset(
            xPx = 999,
            screenWidthPx = 1080,
            viewWidthPx = 600,
            marginPx = 16,
        )
        assertEquals(224, clampedRight)
    }

    @Test
    fun launchVerificationRecognizesVivoOriginOsAndRejectsLauncherBounce() {
        assertTrue(LaunchVerification.isVivoFamily("vivo", "iQOO"))
        assertTrue(LaunchVerification.vivoBackgroundPopupHint("vivo", "iQOO").contains("允许后台弹出界面"))
        assertFalse(LaunchVerification.verifyForeground("com.demo", "com.demo", "com.bbk.launcher2", "com.wangzan101.mika"))
        assertFalse(LaunchVerification.verifyForeground("com.demo", "com.demo", "com.wangzan101.mika", "com.wangzan101.mika"))
        assertTrue(LaunchVerification.verifyForeground("com.demo", "com.demo", "com.android.permissioncontroller", "com.wangzan101.mika"))
    }

    @Test
    fun overlayExclusionSanitizesStatusBarNavBarAndBannerBounds() {
        val banner = RectBounds(300, 100, 780, 210)
        val inStatus = OverlayExclusion.sanitizeTapPoint(540, 20, 1080, 2400, statusBarTopPx = 110, navBarBottomPx = 96, bannerRect = banner)
        assertTrue(inStatus.second > 210)
        val inNav = OverlayExclusion.sanitizeTapPoint(540, 2380, 1080, 2400, statusBarTopPx = 110, navBarBottomPx = 96, bannerRect = banner)
        assertEquals(2400 - 1 - 96, inNav.second)
        val besideBanner = OverlayExclusion.sanitizeTapPoint(120, 150, 1080, 2400, statusBarTopPx = 110, navBarBottomPx = 96, bannerRect = banner)
        assertEquals(120 to 150, besideBanner)

        // 竖屏可见状态栏时保持夹紧保护
        val (pTop, pBot) = OverlayExclusion.effectiveSystemBarExclusion(
            rawStatusTopPx = 108,
            rawNavBottomPx = 96,
            statusBarVisible = true,
            navBarVisible = true,
            screenWidth = 1440,
            screenHeight = 3200,
        )
        assertEquals(108 to 96, pTop to pBot)

        // 竖屏状态栏隐藏（如全屏视频/阅读器）时释放顶部禁区
        assertEquals(0 to 0, OverlayExclusion.effectiveSystemBarExclusion(108, 96, statusBarVisible = false, navBarVisible = false, 1440, 3200))

        // 横屏全屏游戏（3200x1440）：即便 ROM 仍上报状态栏尺寸，禁区也为 0..0，右上角 y=17..44 邮箱图标绝不被向下夹偏
        val (lTop, lBot) = OverlayExclusion.effectiveSystemBarExclusion(108, 96, statusBarVisible = true, navBarVisible = true, 3200, 1440)
        assertEquals(0 to 0, lTop to lBot)
        val centeredBanner = RectBounds(1120, 0, 2080, 110)
        for (normY in listOf(17, 29, 33, 44)) {
            val pxX = (851 / 999.0 * 3200).toInt()
            val pxY = (normY / 999.0 * 1440).toInt()
            assertEquals(pxX to pxY, OverlayExclusion.sanitizeTapPoint(pxX, pxY, 3200, 1440, lTop, lBot, centeredBanner))
        }
        // 顶部居中灵动岛胶囊自身区域依然受保护
        val insideIsland = OverlayExclusion.sanitizeTapPoint(1600, 40, 3200, 1440, lTop, lBot, centeredBanner)
        assertTrue(insideIsland.second > 110)
    }

    @Test
    fun framePacingThrottlesToAtMost30Fps() {
        assertTrue(FramePacing.shouldStepFrame(1_000_000_000L, 0L))
        assertFalse(FramePacing.shouldStepFrame(1_016_000_000L, 1_000_000_000L))
        assertTrue(FramePacing.shouldStepFrame(1_034_000_000L, 1_000_000_000L))
    }

    @Test
    fun slashModeNormalizesFullWidthChineseSlashForMenuAndParsing() {
        assertTrue(SlashMode.shouldShowMenu("/"))
        assertTrue(SlashMode.shouldShowMenu("／"))
        assertTrue(SlashMode.shouldShowMenu("／主屏"))
        assertEquals(ExecutionMode.MainScreen, SlashMode.availableItems(false, "／主").first().mode)
        assertEquals(ExecutionMode.MainScreen, SlashMode.parseLeadingCommand("／主屏 打开王者", false)?.mode)
        assertEquals(ExecutionMode.VirtualDisplay, SlashMode.parseLeadingCommand("／副屏", false)?.mode)
    }

    @Test
    fun dynamicIslandParticlesAndBreathingBorderStayInBoundsAndAnimate() {
        val p0 = IslandEffectMath.particlesAt(0.0f, count = 14)
        val p1 = IslandEffectMath.particlesAt(0.5f, count = 14)
        assertEquals(14, p0.size)
        assertTrue(p0.all { it.xFraction in 0f..1f && it.yFraction in 0.12f..0.88f && it.alpha in 0.15f..0.78f })
        assertTrue(p0[0].xFraction != p1[0].xFraction)

        val (lowOuter, lowInner) = IslandEffectMath.breathingBorderAlphas(0f)
        val (highOuter, highInner) = IslandEffectMath.breathingBorderAlphas(1f)
        assertTrue(lowOuter in 0.17f..0.20f && highOuter in 0.47f..0.49f)
        assertTrue(lowInner in 0.54f..0.56f && highInner in 0.94f..0.96f)
        assertTrue(highOuter > lowOuter && highInner > lowInner)
    }
}
