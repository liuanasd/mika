package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.agent.SystemPrompt
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class UserPortraitStoreTest {
    private class InMemoryPortraitPersistence(
        initial: PortraitState = PortraitState(),
    ) : PortraitPersistence {
        var saved: PortraitState = initial
        var wipedCount: Int = 0

        override fun load(): PortraitState = saved

        override fun save(state: PortraitState) {
            saved = state
        }

        override fun wipe() {
            wipedCount++
            saved = PortraitState()
        }
    }

    private fun newStore(
        nowMs: AtomicLong = AtomicLong(1_000_000L),
        seq: AtomicInteger = AtomicInteger(0),
        maxCoreChars: Int = UserPortraitStore.MAX_CORE_CHARS,
    ): Pair<UserPortraitStore, InMemoryPortraitPersistence> {
        val persistence = InMemoryPortraitPersistence()
        val store = UserPortraitStore(
            persistence = persistence,
            clock = { nowMs.get() },
            ids = { "p${seq.incrementAndGet()}" },
            maxCoreChars = maxCoreChars,
        )
        return store to persistence
    }

    @Test
    fun candidateBufferPromotesOnSecondConfirmationOrExplicitCommand() {
        val (store, _) = newStore()

        val first = store.applyBackgroundOps(
            listOf(PortraitOp.Add(PortraitCategory.AppsAndHabits, "常用美团点外卖", explicit = false)),
        )
        assertEquals(1, first.addedCandidate)
        assertEquals(0, first.addedCore)
        assertEquals(1, store.currentState().candidates.size)
        assertTrue(store.currentState().coreEntries.isEmpty())
        assertEquals("", store.renderCorePortrait())

        val second = store.applyBackgroundOps(
            listOf(PortraitOp.Add(PortraitCategory.AppsAndHabits, "常用美团点外卖", explicit = false)),
        )
        assertEquals(1, second.promoted)
        assertTrue(store.currentState().candidates.isEmpty())
        assertEquals(1, store.currentState().coreEntries.size)
        assertTrue(store.renderCorePortrait().contains("常用美团点外卖"))

        val explicit = store.applyBackgroundOps(
            listOf(PortraitOp.Add(PortraitCategory.OperationTaboos, "未确认前绝不发送转账", explicit = true)),
        )
        assertEquals(1, explicit.addedCore)
        assertTrue(store.renderCorePortrait().contains("未确认前绝不发送转账"))
    }

    @Test
    fun pinnedEntriesAreImmuneToBackgroundUpdateDeleteAndDecayEviction() {
        val nowMs = AtomicLong(1_000_000L)
        val (store, _) = newStore(nowMs = nowMs, maxCoreChars = 140)

        val pinnedRes = store.addManual(PortraitCategory.OperationTaboos, "下单前必须再次口头确认")
        val pinnedEntry = (pinnedRes as PortraitMutationResult.Applied).entry!!
        assertTrue(pinnedEntry.pinned)

        nowMs.set(2_000_000L)
        store.applyBackgroundOps(
            listOf(PortraitOp.Add(PortraitCategory.BasicPreference, "平时看科技新闻偏爱深色极简排版", explicit = true)),
        )

        nowMs.set(10 * 86_400_000L)
        val attackPinned = store.applyBackgroundOps(
            listOf(
                PortraitOp.Update(pinnedEntry.id, PortraitCategory.BasicPreference, "改写置顶文本"),
                PortraitOp.Delete(pinnedEntry.id),
                PortraitOp.Add(PortraitCategory.AppsAndHabits, "常用京东买数码产品并要求优先对比自营价格和配送时效", explicit = true),
                PortraitOp.Add(PortraitCategory.InteractionStyle, "汇报结果时先给一句话结论再用三点列表补充重点细节", explicit = true),
            ),
        )

        assertEquals(2, attackPinned.rejectedPinned)
        val state = store.currentState()
        val keptPinned = state.coreEntries.firstOrNull { it.id == pinnedEntry.id }
        assertNotNull(keptPinned)
        assertEquals("下单前必须再次口头确认", keptPinned?.content)
        assertTrue(store.coreCharCount() <= 140)
    }

    @Test
    fun enforcesStrict500CharCapAndSupportsFiveSnapshotsRollback() {
        val nowMs = AtomicLong(100_000L)
        val (store, persistence) = newStore(nowMs = nowMs)

        repeat(18) { i ->
            nowMs.addAndGet(86_400_000L)
            store.applyBackgroundOps(
                listOf(
                    PortraitOp.Add(
                        category = PortraitCategory.entries[i % PortraitCategory.entries.size],
                        content = "长期习惯第${i}条偏好设置与固定交互风格补充说明文本内容测试",
                        explicit = true,
                    ),
                ),
            )
        }

        val rendered = store.renderCorePortrait()
        assertTrue("Rendered portrait exceeded 500 chars: ${rendered.length}", rendered.length <= UserPortraitStore.MAX_CORE_CHARS)
        assertEquals(UserPortraitStore.MAX_SNAPSHOTS, persistence.saved.snapshots.size)

        val stateBeforeUndo = store.currentState()
        repeat(UserPortraitStore.MAX_SNAPSHOTS) {
            assertTrue(store.rollback() is PortraitMutationResult.Applied)
        }
        assertTrue(store.rollback() is PortraitMutationResult.Rejected)
        assertFalse(store.currentState().entries == stateBeforeUndo.entries)
    }

    @Test
    fun sensitiveFilterBlocksSecretsAndPhoneNumbersForPortraitWhilePreservingLegacyHit() {
        assertNull(SensitiveFilter.hit("我手机号 13800138000"))

        assertEquals("phone_number", SensitiveFilter.hitPortrait("我手机号 13800138000"))
        assertEquals("password", SensitiveFilter.hitPortrait("银行卡密码是 123456"))
        assertEquals("id_number", SensitiveFilter.hitPortrait("身份证号 110101199001011237"))
        assertEquals("card_number", SensitiveFilter.hitPortrait("卡号 6222021234567890123"))
        assertEquals("api_key", SensitiveFilter.hitPortrait("我的 token sk-abcdefghijklmnopqrstuvwxyz123456"))
        assertNotNull(SensitiveFilter.hitPortrait("本次登录验证码为 482910"))

        val (store, _) = newStore()
        val manual = store.addManual(PortraitCategory.BasicPreference, "手机号 13800138000")
        assertTrue(manual is PortraitMutationResult.Rejected)
        assertEquals("sensitive", (manual as PortraitMutationResult.Rejected).code)

        val bg = store.applyBackgroundOps(
            listOf(
                PortraitOp.Add(PortraitCategory.OperationTaboos, "记住我的密码 Abc12345", explicit = true),
                PortraitOp.Add(PortraitCategory.BasicPreference, "apikey sk-abcdefghijklmnopqrstuvwxyz123456", explicit = true),
                PortraitOp.Add(PortraitCategory.InteractionStyle, "回答控制在三句话以内", explicit = true),
            ),
        )
        assertEquals(2, bg.rejectedSensitive)
        assertEquals(1, bg.addedCore)
        assertFalse(store.renderCorePortrait().contains("13800138000"))
        assertFalse(store.renderCorePortrait().contains("Abc12345"))
    }

    @Test
    fun distillerUsesOnlyUserUtterancesVerifiesExplicitAndFallsBackSilentlyOnError() = runBlocking {
        val (store, _) = newStore()
        store.addManual(PortraitCategory.OperationTaboos, "禁止自动付款")
        val provider = LocalPortraitMemoryProvider(store)

        val state = store.currentState()
        val msg = PortraitDistiller.buildUserMessage(
            utterances = listOf("以后点咖啡都要冰美式，少冰"),
            conciseSummary = "已帮用户打开点单页面",
            state = state,
        )
        assertTrue(msg.contains("以后点咖啡都要冰美式"))
        assertTrue(msg.contains("[PINNED]"))
        assertFalse(msg.contains("phone_tap"))

        val fakeExplicitModel = FakeModel(
            ModelReply(
                listOf(
                    Part.Text(
                        """{"ops":[
                            {"op":"ADD","category":"basic_preference","content":"喜欢早上喝冰美式","explicit":true},
                            {"op":"DELETE","target_id":"${state.coreEntries.first().id}"}
                        ]}""",
                    ),
                ),
                StopReason.EndTurn,
                null,
            ),
        )
        // Utterance has NO explicit "记住/以后都" trigger phrase -> should NOT become explicit core!
        val noTriggerSummary = PortraitDistiller(fakeExplicitModel).distill(
            userUtterances = listOf("帮我点一杯冰美式"),
            finalSummary = "已完成下单前准备",
            provider = provider,
        )
        assertEquals(0, noTriggerSummary.addedCore)
        assertEquals(1, noTriggerSummary.addedCandidate)
        assertEquals(1, store.currentState().coreEntries.size)

        // Error fallback returns empty summary cleanly without throwing
        val failSummary = PortraitDistiller(FakeModel(ModelError.Network())).distill(
            userUtterances = listOf("记住以后都发中文"),
            finalSummary = "完成",
            provider = provider,
        )
        assertEquals(PortraitBatchSummary(), failSummary)
    }

    @Test
    fun mem0RestProviderSyncsAndPullsThroughV1MemoriesApi() = runBlocking {
        val (store, _) = newStore()
        val requests = mutableListOf<Triple<String, String, String?>>()
        val transport = object : Mem0RestTransport {
            override fun request(method: String, url: String, apiKey: String?, bodyJson: String?): Mem0HttpResponse {
                requests += Triple(method, url, bodyJson)
                return if (method == "GET") {
                    Mem0HttpResponse(
                        200,
                        """{"results":[{"memory":"回答先给结论再给细节","metadata":{"category":"interaction_style"}}]}""",
                    )
                } else {
                    Mem0HttpResponse(200, """{"results":[]}""")
                }
            }
        }
        val provider = Mem0RestMemoryProvider(
            endpointUrl = "https://mem0.example.com",
            apiKey = { "test-mem0-key" },
            userId = { "u-42" },
            localCache = store,
            transport = transport,
        )

        provider.addManual(PortraitCategory.AppsAndHabits, "习惯用高德地图导航")
        val pulled = provider.pullFromRemote()
        assertEquals(1, pulled)
        assertTrue(requests.any { it.first == "POST" && it.second == "https://mem0.example.com/v1/memories/" })
        assertTrue(requests.any { it.first == "GET" && it.second.contains("/v1/memories/?user_id=u-42") })
        assertTrue(store.renderCorePortrait().contains("回答先给结论再给细节"))

        provider.clearAll()
        assertTrue(requests.any { it.first == "DELETE" && it.second.contains("/v1/memories/?user_id=u-42") })
        assertEquals("", store.renderCorePortrait())
    }

    @Test
    fun sessionIsolationAndStaticPromptCacheSlotWorkAsDesigned() {
        assertEquals("c:chat-a", SessionIsolation.workspaceId("chat-a"))
        assertEquals("p:proj-1", SessionIsolation.workspaceId("chat-a", "proj-1"))
        assertTrue(SessionIsolation.isStandaloneIsolated("chat-a", "chat-b"))
        assertFalse(SessionIsolation.isStandaloneIsolated("chat-a", "chat-a"))

        val base = "SYSTEM_CORE"
        assertEquals(base, SystemPrompt.withUserPortrait(base, ""))
        val injected = SystemPrompt.withUserPortrait(base, "[基础偏好] 喜欢简洁回复")
        assertTrue(injected.startsWith(base))
        assertTrue(injected.contains("Long-Term User Portrait"))
        assertTrue(injected.contains("[基础偏好] 喜欢简洁回复"))
    }

    @Test
    fun distillerParsesCodeFencedJsonAndFallsBackForExplicitCommands() = runBlocking {
        val (store, _) = newStore()
        val provider = LocalPortraitMemoryProvider(store)

        val fencedModel = FakeModel(
            ModelReply(
                listOf(
                    Part.Text(
                        "好的，提取如下 {meta: ignored}:\n```json\n{\"ops\":[{\"op\":\"ADD\",\"category\":\"apps_and_habits\",\"content\":\"平时常用高德地图导航\",\"explicit\":true}]}\n```",
                    ),
                ),
                StopReason.EndTurn,
                null,
            ),
        )
        val fencedSummary = PortraitDistiller(fencedModel).distill(
            userUtterances = listOf("记住以后我常用高德地图导航"),
            finalSummary = "完成",
            provider = provider,
        )
        assertEquals(1, fencedSummary.addedCore)
        assertTrue(store.renderCorePortrait().contains("平时常用高德地图导航"))

        // Explicit command falls back locally when network fails or model returns NOOP
        val report = PortraitDistiller(FakeModel(ModelError.Network())).distillDetailed(
            userUtterances = listOf("记住我以后回答尽量控制在3行以内"),
            finalSummary = "",
            provider = provider,
            fallbackOnError = true,
        )
        assertTrue(report.usedLocalFallback)
        assertTrue(report.summary.addedCore > 0)
        assertTrue(store.renderCorePortrait().contains("回答尽量控制在3行以内"))
    }

    @Test
    fun portraitSessionTrackerTriggersEvery3TurnsAndImmediateOnSessionEnd() {
        val tracker = PortraitSessionTriggerTracker()
        val p1 = tracker.recordTurn("c1", listOf("第一句话"), "答1")
        assertEquals(PortraitTriggerKind.IdleTimeout, p1.kind)
        val p2 = tracker.recordTurn("c1", listOf("第二句话"), "答2")
        assertEquals(PortraitTriggerKind.IdleTimeout, p2.kind)
        val p3 = tracker.recordTurn("c1", listOf("第三句话"), "答3")
        assertEquals(PortraitTriggerKind.TurnCadence, p3.kind)

        val immediate = tracker.recordTurn("c2", listOf("帮我总结刚才的内容"), "已完成", immediate = true)
        assertEquals(PortraitTriggerKind.ExplicitImmediate, immediate.kind)
        assertEquals(PortraitTriggerPolicy.EXPLICIT_DEBOUNCE_MS, immediate.debounceMs)
    }

    @Test
    fun highConfidenceNaturalPreferenceEntersCoreAndSetPinnedToggles() = runBlocking {
        val (store, _) = newStore()
        val provider = LocalPortraitMemoryProvider(store)
        val model = FakeModel(
            ModelReply(
                listOf(
                    Part.Text(
                        """{"ops":[{"op":"ADD","category":"interaction_style","content":"喜欢先给结论再展开细节","explicit":false,"high_confidence":true}]}""",
                    ),
                ),
                StopReason.EndTurn,
                null,
            ),
        )
        val summary = PortraitDistiller(model).distill(
            userUtterances = listOf("我一般看回复习惯先看结论再看具体细节"),
            finalSummary = "完成",
            provider = provider,
        )
        assertEquals(1, summary.addedCore)
        assertTrue(store.renderCorePortrait().contains("喜欢先给结论再展开细节"))

        val added = store.addManual(PortraitCategory.BasicPreference, "平时喝美式", pinned = false)
        assertTrue(added is PortraitMutationResult.Applied)
        val entryId = store.currentState().coreEntries.first { it.content == "平时喝美式" }.id
        assertFalse(store.currentState().coreEntries.first { it.id == entryId }.pinned)
        assertTrue(store.setPinned(entryId, true) is PortraitMutationResult.Applied)
        assertTrue(store.currentState().coreEntries.first { it.id == entryId }.pinned)
        assertTrue(store.setPinned(entryId, false) is PortraitMutationResult.Applied)
        assertFalse(store.currentState().coreEntries.first { it.id == entryId }.pinned)
    }

    @Test
    fun reversalPhraseUpdatesConflictingUnpinnedEntry() = runBlocking {
        val (store, _) = newStore()
        val provider = LocalPortraitMemoryProvider(store)
        store.addManual(PortraitCategory.InteractionStyle, "回答尽量控制在3行以内", pinned = false)

        val report = PortraitDistiller(FakeModel(ModelError.Network())).distillDetailed(
            userUtterances = listOf("以后不用只写3行了，回答尽量详细展开"),
            finalSummary = "",
            provider = provider,
            fallbackOnError = true,
        )
        assertTrue(report.usedLocalFallback)
        assertEquals(1, report.summary.updated)
        val rendered = store.renderCorePortrait()
        assertFalse(rendered.contains("控制在3行以内"))
        assertTrue(rendered.contains("尽量详细展开"))
    }
}
