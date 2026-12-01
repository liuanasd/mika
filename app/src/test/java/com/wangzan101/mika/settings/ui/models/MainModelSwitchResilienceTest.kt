package com.wangzan101.mika.settings.ui.models

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.i18n.ChineseTexts
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.ModelBatchProber
import com.wangzan101.mika.settings.ProbeResult
import com.wangzan101.mika.settings.ProviderConfig
import com.wangzan101.mika.settings.ProviderPresets
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.configFor
import com.wangzan101.mika.settings.connect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class MainModelSwitchResilienceTest {
    @get:Rule val texts = ChineseTexts()
    @get:Rule val tmp = TemporaryFolder()

    private val plainCipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(cipher: ByteArray) = cipher
    }

    private fun storeWithFactory(answer: suspend (ProviderConfig) -> ModelReply): ProviderStore =
        ProviderStore(
            tmp.newFolder(),
            plainCipher,
            modelFactory = { cfg, _, _, _ ->
                object : ChatModel {
                    override val capabilities: Capabilities = cfg.capabilities
                    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                        answer(cfg)
                }
            },
        )

    @Test fun forcePickMainSwitchesEvenWhenProbeFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var calls = 0
        val store = storeWithFactory { calls++; throw ModelError.Server(502, "bad gateway") }
        val p = store.connect(
            "Relay",
            ProviderConfig.Kind.OpenAiCompat,
            "https://relay.example/v1",
            "sk-test",
            listOf(ListedModel("model-a"), ListedModel("model-b")),
        )
        assertTrue(store.use(ModelRole.Main, p.id, "model-a", ProviderPresets.custom.capabilities))
        val vm = ModelSetupViewModel(store, backgroundScope, io = dispatcher)

        vm.pick(ModelRole.Main, p.id, "model-b")
        runCurrent()
        assertTrue(vm.state.value.manualPick[p.id] is ListState.Failed)
        assertEquals("model-b", vm.state.value.manualPickModel[p.id])
        assertEquals("model-a", store.configFor(ModelRole.Main)?.model)

        var pickedCalled = false
        vm.forcePickMain(p.id, "model-b") { pickedCalled = true }
        runCurrent()
        assertTrue(pickedCalled)
        assertEquals("model-b", store.configFor(ModelRole.Main)?.model)
        assertNull(vm.state.value.manualPick[p.id])
    }

    @Test fun cancelPickNeverSticksInRunningStateAndAllowsImmediateSwitch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateA = CompletableDeferred<ModelReply>()
        val store = storeWithFactory { cfg ->
            if (cfg.model == "model-slow") gateA.await()
            else ModelReply(listOf(Part.ToolCall("c1", "get_time", "{}")), StopReason.ToolUse, null)
        }
        val p = store.connect(
            "Relay",
            ProviderConfig.Kind.OpenAiCompat,
            "https://relay.example/v1",
            "sk-test",
            listOf(ListedModel("model-old"), ListedModel("model-slow"), ListedModel("model-fast")),
        )
        assertTrue(store.use(ModelRole.Main, p.id, "model-old", ProviderPresets.custom.capabilities))
        val vm = ModelSetupViewModel(store, backgroundScope, io = dispatcher)

        // Start a slow probe, cancel it, and verify Running is cleared immediately so another model can be picked
        vm.pick(ModelRole.Main, p.id, "model-slow")
        runCurrent()
        assertEquals(ListState.Running, vm.state.value.manualPick[p.id])
        assertEquals("model-slow", vm.state.value.manualPickModel[p.id])

        vm.cancelPick(p.id)
        runCurrent()
        assertNull(vm.state.value.manualPick[p.id])
        assertNull(vm.state.value.manualPickModel[p.id])

        vm.pick(ModelRole.Main, p.id, "model-fast")
        runCurrent()
        assertEquals("model-fast", store.configFor(ModelRole.Main)?.model)
        assertNull(vm.state.value.manualPick[p.id])
    }

    @Test fun batchProberRetriesOnlyTransientNetworkAndGatewayErrors() {
        assertTrue(ModelBatchProber.shouldRetryTransient(null))
        assertTrue(ModelBatchProber.shouldRetryTransient(ProbeResult.Failed(ModelError.Network(java.io.IOException("timeout")))))
        assertTrue(ModelBatchProber.shouldRetryTransient(ProbeResult.Failed(ModelError.Server(502, "bad gateway"))))
        assertTrue(ModelBatchProber.shouldRetryTransient(ProbeResult.Failed(ModelError.Server(504, "gateway timeout"))))
        assertFalse(ModelBatchProber.shouldRetryTransient(ProbeResult.Failed(ModelError.Auth())))
        assertFalse(ModelBatchProber.shouldRetryTransient(ProbeResult.Failed(ModelError.ModelNotFound("nope"))))
        assertFalse(ModelBatchProber.shouldRetryTransient(ProbeResult.ToolCalled))
        assertFalse(ModelBatchProber.shouldRetryTransient(ProbeResult.NoToolCall))
    }
}
