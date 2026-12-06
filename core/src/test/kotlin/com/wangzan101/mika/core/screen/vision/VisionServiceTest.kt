package com.wangzan101.mika.core.screen.vision

import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class VisionServiceTest {
    @Test fun groundingTrustBelongsToTheModelThatAnswered() = runTest {
        val reply = ModelReply(listOf(Part.Text("answer")), StopReason.EndTurn, null)
        val primary = FakeModel(reply, groundingVerified = false)
        val backup = FakeModel(reply, groundingVerified = true)
        val unused = VisionService(primary, ops, listOf(backup))
        assertFalse(unused.groundingVerified)
        assertFalse(unused.askWithGrounding("s", "question", emptyList()).groundingVerified)
        assertTrue(backup.requests.isEmpty())

        val failedPrimary = FakeModel(ModelError.Auth(), groundingVerified = true)
        val unverifiedBackup = FakeModel(reply, groundingVerified = false)
        assertFalse(VisionService(failedPrimary, ops, listOf(unverifiedBackup))
            .askWithGrounding("s", "question", emptyList()).groundingVerified)

        val unverifiedPrimary = FakeModel(ModelError.Auth(), groundingVerified = false)
        val verifiedBackup = FakeModel(reply, groundingVerified = true)
        assertTrue(VisionService(unverifiedPrimary, ops, listOf(verifiedBackup))
            .askWithGrounding("s", "question", emptyList()).groundingVerified)
    }

    private val ops = JvmTestImageOps
    private val big = ops.encode(2000, 1000) { x, _ -> if (x < 1000) 0 else 200 }
    private val small = ops.encode(10, 10) { _, _ -> 128 }

    @Test fun sendsImagesWithoutTools() = runTest {
        val m = FakeModel(ModelReply(listOf(Part.Text("看到"), Part.Text("按钮")), StopReason.EndTurn, null))
        val answer = VisionService(m, ops).ask("SYS", "这是什么", listOf(big, small))
        assertEquals("看到按钮", answer)
        assertEquals("SYS", m.system)
        assertEquals(listOf(emptyList<String>()), m.offeredTools)
        val msg = m.requests.single().single()
        assertEquals(Role.User, msg.role)
        assertEquals(Part.Text("这是什么"), msg.parts[0])
        val imgs = msg.parts.drop(1).map { it as Part.Image }
        assertEquals(2, imgs.size)
        assertTrue(imgs.all { it.mime == "image/jpeg" })
        // 大图按长边 ModelImage.MAX_SIDE (1024) 缩小后再发
        assertEquals(ModelImage.MAX_SIDE to ModelImage.MAX_SIDE / 2, ops.size(Base64.getDecoder().decode(imgs[0].pngBase64)))
        assertEquals(10 to 10, ops.size(Base64.getDecoder().decode(imgs[1].pngBase64)))
    }

    @Test fun propagatesModelError() = runTest {
        val m = FakeModel(ModelError.RateLimited(null))
        try {
            VisionService(m, ops).ask("SYS", "看", listOf(small))
            fail("expected ModelError")
        } catch (e: ModelError.RateLimited) {
        }
    }

    @Test fun fallsBackToNextVisionModelOnModelError() = runTest {
        val primary = FakeModel(ModelError.RateLimited(null))
        val backup = FakeModel(ModelReply(listOf(Part.Text("备援识别结果")), StopReason.EndTurn, null))
        var switched = false
        val service = VisionService(
            model = primary,
            ops = ops,
            fallbacks = listOf(backup),
            onModelSwitch = { _, _, err ->
                switched = true
                assertTrue(err is ModelError.RateLimited)
            }
        )
        val result = service.ask("SYS", "看", listOf(small))
        assertEquals("备援识别结果", result)
        assertTrue(switched)
    }

    @Test fun blankReplyIsBadResponse() = runTest {
        val m = FakeModel(ModelReply(listOf(Part.Text("  ")), StopReason.EndTurn, null))
        try {
            VisionService(m, ops).ask("SYS", "看", listOf(small))
            fail("expected ModelError")
        } catch (e: ModelError.BadResponse) {
        }
    }

    @Test fun hammingCountsDifferingBits() {
        assertEquals(0, hamming(0x5L, 0x5L))
        assertEquals(2, hamming(0b1010L, 0b0110L))
        assertEquals(64, hamming(0L, -1L))
    }

    @Test fun timesOutHangingVisionModelAndFallsBackToBackup() = runTest {
        val hanging = object : com.wangzan101.mika.core.model.ChatModel {
            override val capabilities = com.wangzan101.mika.core.model.Capabilities(toolCalls = false, vision = true, contextTokens = 32_000, reasoning = false)
            override suspend fun complete(
                system: String,
                messages: List<com.wangzan101.mika.core.model.Message>,
                tools: List<com.wangzan101.mika.core.model.ToolSpec>,
            ): ModelReply {
                kotlinx.coroutines.delay(60_000L)
                return ModelReply(listOf(Part.Text("late")), StopReason.EndTurn, null)
            }
        }
        val backup = FakeModel(ModelReply(listOf(Part.Text("快速兜底视觉结果")), StopReason.EndTurn, null))
        var switchedReason: ModelError? = null
        val service = VisionService(
            model = hanging,
            ops = ops,
            fallbacks = listOf(backup),
            onModelSwitch = { _, _, err -> switchedReason = err },
            callTimeoutMs = 500L,
        )
        val result = service.ask("SYS", "看", listOf(small))
        assertEquals("快速兜底视觉结果", result)
        assertTrue(switchedReason is ModelError.Network)
    }

    @Test fun circuitBreakerOpensAfterTwoConsecutiveFailuresAndSkipsRemoteCalls() = runTest {
        VisionService.resetProcessCircuit()
        try {
            assertEquals(8_000L, VisionService.DEFAULT_CALL_TIMEOUT_MS)
            var nowMs = 1_000_000L
            val alwaysFails = FakeModel(ModelError.Network(), ModelError.Network(), ModelError.Network())
            val service = VisionService(alwaysFails, ops, clock = { nowMs })

            repeat(2) {
                try {
                    service.ask("SYS", "找邮箱", listOf(small))
                    fail("expected ModelError")
                } catch (_: ModelError.Network) {
                }
            }
            assertTrue(service.circuitOpen)
            assertEquals(2, alwaysFails.requests.size)

            try {
                service.ask("SYS", "再次调用应直接熔断", listOf(small))
                fail("expected circuit breaker")
            } catch (e: ModelError.BadResponse) {
                assertTrue(e.message!!.contains("vision_circuit_open"))
            }
            // 熔断后第 3 次调用不能再发网络请求
            assertEquals(2, alwaysFails.requests.size)

            // 3 分钟进程级冷却内，新建的 VisionService 实例依然直接处于熔断状态
            nowMs += 60_000L
            val nextRunModel = FakeModel(ModelError.Network())
            val nextRunService = VisionService(nextRunModel, ops, clock = { nowMs })
            assertTrue(nextRunService.circuitOpen)
            try {
                nextRunService.ask("SYS", "新任务也应直接跳过", listOf(small))
                fail("expected process cooldown")
            } catch (e: ModelError.BadResponse) {
                assertTrue(e.message!!.contains("vision_circuit_open"))
            }
            assertEquals(0, nextRunModel.requests.size)

            // 超过 3 分钟后自动恢复尝试
            nowMs += VisionService.PROCESS_COOLDOWN_MS + 1L
            assertFalse(nextRunService.circuitOpen)
        } finally {
            VisionService.resetProcessCircuit()
        }
    }
}
