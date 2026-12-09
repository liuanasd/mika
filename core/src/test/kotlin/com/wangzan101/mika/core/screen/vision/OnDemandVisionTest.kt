package com.wangzan101.mika.core.screen.vision

import com.wangzan101.mika.core.screen.uistate.*
import com.wangzan101.mika.core.screen.visual.Shots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class OnDemandVisionTest {
    private val matchText = """{"id":1,"status":"MATCHED","pageRelevance":0.91,"confidence":0.84}"""
    private val box = SomBox(1, "icon", listOf(100, 100, 240, 250), SomSource.ICON)
    private val image = VisionImage("image/jpeg", byteArrayOf(1, 2, 3), 540, 1080)
    private fun match() = VisionMatch(1, VisionStatus.MATCHED, 0.91, 0.84)
    private val png = byteArrayOf(1, 2)

    @Test fun selectsOnlyAllowedTriggersAndShortCircuitsUniqueText() {
        assertNull(visionTrigger(true, 1, true, false, false))
        assertNull(visionTrigger(false, 0, false, false, false))
        assertEquals(VisionTrigger.UNLABELED_ICON, visionTrigger(false, 0, true, false, false))
        assertEquals(VisionTrigger.AMBIGUOUS_CANDIDATES, visionTrigger(false, 2, true, false, false))
        assertEquals(VisionTrigger.IMAGE_CONTENT, visionTrigger(true, 1, false, true, false))
        assertEquals(VisionTrigger.TEXT_ACTION_FAILED, visionTrigger(true, 1, false, false, true))
    }

    @Test fun nativeGeminiBuildsBoundUrlAndParsesStrictStatus() = runTest {
        var requests = 0
        val provider = ConfiguredVisionProvider(
            VisionProviderConfig(VisionProviderType.GEMINI_NATIVE, "https://vision.example/v1beta/", "models/gemini-test", "fake-gemini-key"),
        ) { request ->
            requests++
            assertEquals("https://vision.example/v1beta/models/gemini-test:generateContent", request.url)
            assertEquals("fake-gemini-key", request.headers["x-goog-api-key"])
            assertFalse(request.body.contains("fake-gemini-key"))
            val parts = Json.parseToJsonElement(request.body).jsonObject["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray
            assertTrue(parts[0].jsonObject["text"]!!.jsonPrimitive.content.contains("acceptedIds"))
            assertEquals("AQID", parts[1].jsonObject["inlineData"]!!.jsonObject["data"]!!.jsonPrimitive.content)
            VisionHttpResponse(200, buildJsonObject { putJsonArray("candidates") { addJsonObject {
                putJsonObject("content") { putJsonArray("parts") { addJsonObject { put("text", matchText) } } }
            } } }.toString())
        }
        assertEquals(match(), provider.match(VisionQuery("find the icon", listOf(box)), image))
        assertEquals(1, requests)
    }

    @Test fun openAiCompatibleUsesRuntimeEndpointAndInlineImage() = runTest {
        val provider = ConfiguredVisionProvider(
            VisionProviderConfig(VisionProviderType.OPENAI_COMPATIBLE, "https://private.example/custom/v1", "qwen-runtime", "fake-token"),
        ) { request ->
            assertEquals("https://private.example/custom/v1/chat/completions", request.url)
            assertEquals("Bearer fake-token", request.headers["Authorization"])
            val body = Json.parseToJsonElement(request.body).jsonObject
            assertEquals("qwen-runtime", body["model"]!!.jsonPrimitive.content)
            val parts = body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
            assertEquals("data:image/jpeg;base64,AQID", parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
            VisionHttpResponse(200, buildJsonObject { putJsonArray("choices") { addJsonObject {
                putJsonObject("message") { put("content", matchText) }
            } } }.toString())
        }
        assertEquals(match(), provider.match(VisionQuery("find the icon", listOf(box)), image))
    }

    @Test fun rejectsMalformedIDsAndNonNumericOutOfRangeAndUnknownFields() {
        val bad = listOf(
            matchText.replace("\"id\":1", "\"id\":2"),
            matchText.replace("\"id\":1", "\"id\":\"1\""),
            matchText.replace("\"id\":1", "\"id\":null"),
            matchText.replace("MATCHED", "NEED_SCROLL"),
            matchText.replace("MATCHED", "SOMETHING_NEW"),
            matchText.replace("0.91", "\"0.91\""),
            matchText.replace("0.91", "1.01"),
            matchText.replace("0.84", "NaN"),
            matchText.replace("\"id\":1,", "\"id\":1,\"id\":1,"),
            matchText.replace("\"id\":1,", "\"extra\":1,\"id\":1,"),
            "prefix $matchText",
        )
        for (value in bad) assertNull(value, parseVisionMatch(value, setOf(1)))
        for (status in listOf(VisionStatus.NO_RELEVANT_TARGET, VisionStatus.NEED_SCROLL)) {
            val out = parseVisionMatch(matchText.replace("MATCHED", status.name).replace("\"id\":1", "\"id\":null"), setOf(1))
            assertNotNull(out)
            assertEquals(status, out?.status)
        }
    }

    @Test fun cleartextPrivateEndpointsAndErrorsDoNotReachParser() = runTest {
        val configs = listOf("http://outside.example/v1", "https://user:password@outside.example", "https://outside.example?key=bad")
        for (url in configs) {
            val provider = ConfiguredVisionProvider(VisionProviderConfig(VisionProviderType.OPENAI_COMPATIBLE, url, "vlm", "key")) {
                error("unsafe URL must not open transport")
            }
            assertNull(provider.match(VisionQuery("target", listOf(box)), image))
        }
        val unavailable = ConfiguredVisionProvider(VisionProviderConfig(VisionProviderType.OPENAI_COMPATIBLE, "https://vision.example", "vlm", "key")) {
            VisionHttpResponse(429, matchText)
        }
        assertNull(unavailable.match(VisionQuery("target", listOf(box)), image))
    }

    @Test fun blockedBeforeCaptureHasNoSideEffects() = runTest {
        val runtime = OnDemandVisionRuntime(
            provider = { _, _ -> error("unexpected upload") }, imagePort = { _, _, _ -> error("unexpected annotation") },
        )
        val router = OnDemandVision(runtime)
        assertNull(router.find("a", "target", VisionTrigger.IMAGE_CONTENT, { false }, { error("unexpected capture") }, { error("unexpected candidates") }))
    }

    @Test fun staleDuringAnnotationBlocksTransport() = runTest {
        var checked = 0
        val runtime = OnDemandVisionRuntime(
            provider = { _, _ -> error("unexpected upload") }, imagePort = { _, marks, edge ->
                assertEquals(listOf(box), marks)
                assertEquals(1080, edge)
                image
            },
        )
        val router = OnDemandVision(runtime)
        assertNull(router.find("a", "target", VisionTrigger.IMAGE_CONTENT, { ++checked == 1 }, { png }, { listOf(box) }))
        assertEquals(2, checked)
    }

    @Test fun timeoutCancelsProviderAndSnapshotIsNotRetried() = runTest {
        var calls = 0
        var cancelled = false
        val metrics = mutableListOf<List<Long>>()
        val router = OnDemandVision(
            OnDemandVisionRuntime({ _, _ ->
                try { calls++; delay(100); match() } finally { cancelled = true }
            }, { _, _, _ -> image }, { a, b, c -> metrics += listOf(a, b, c) }, timeoutMs = 40),
            nanoTime = { testScheduler.currentTime * 1_000_000 },
        )
        repeat(2) {
            assertNull(router.find("same-snapshot", "target", VisionTrigger.AMBIGUOUS_CANDIDATES, { true }, { png }, { listOf(box) }))
        }
        assertTrue(cancelled)
        assertEquals(1, calls)
        assertEquals(listOf(listOf(0L, 0L, 40L)), metrics)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun concurrentSameSnapshotIsNotSentTwiceAndOuterCancellationPropagates() = runTest {
        var calls = 0
        val router = OnDemandVision(OnDemandVisionRuntime({ _, _ -> calls++; awaitCancellation() }, { _, _, _ -> image }))
        suspend fun find() = router.find("same", "target", VisionTrigger.UNLABELED_ICON, { true }, { png }, { listOf(box) })
        val pending = async { find() }
        runCurrent()
        assertNull(find())
        pending.cancel()
        try { pending.await(); fail("caller cancellation must propagate") } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun oversizedEncodedImageIsNeverSentAndStaleProviderAnswerIsDiscarded() = runTest {
        val router = OnDemandVision(OnDemandVisionRuntime(
            { _, _ -> throw AssertionError("oversized image was uploaded") },
            { _, _, _ -> image.copy(height = 1081) },
        ))
        assertNull(router.find("oversized", "target", VisionTrigger.IMAGE_CONTENT, { true }, { png }, { listOf(box) }))
        var safeChecks = 0
        val stale = OnDemandVision(OnDemandVisionRuntime({ _, _ -> match() }, { _, _, _ -> image }))
        assertNull(stale.find("stale", "target", VisionTrigger.IMAGE_CONTENT, { ++safeChecks < 3 }, { png }, { listOf(box) }))
        assertEquals(3, safeChecks)
    }

    @Test fun exactTextUsesNoImageAndFlagSecureAndCredentialNeverReachCapturePort() = runTest {
        val button = element("Settings")
        val exact = SnapshotPort(snap(listOf(button)))
        val r = session(exact).visionLookup("open settings", "Settings")
        assertEquals("elements", r?.get("source")?.jsonPrimitive?.content)
        assertEquals(0, exact.captures)
        val flag = SnapshotPort(snap(listOf(button), protected = true))
        assertNull(session(flag).visionLookup("read the picture", imageContent = true))
        assertEquals(0, flag.captures)
        val password = SnapshotPort(snap(listOf(element("Password", secret = true))))
        assertNull(session(password).visionLookup("read the picture", imageContent = true))
        assertEquals(0, password.captures)
    }

    @Test fun osProtectionAndStalePageDoNotUpload() = runTest {
        val state = snap(listOf(element(""), element("Settings").copy(ref = "@e2")))
        val protected = SnapshotPort(state).apply { osProtected = true }
        val secure = session(protected).visionLookup("find icon")
        assertEquals(false, secure?.get("found")?.jsonPrimitive?.booleanOrNull)
        assertEquals(0, protected.captures)
        val stale = SnapshotPort(state).apply { changeInCapture = true }
        val result = session(stale).visionLookup("find icon")
        assertEquals(false, result?.get("found")?.jsonPrimitive?.booleanOrNull)
        assertEquals(1, stale.captures)
    }

    private fun session(p: SnapshotPort): ScreenSession =
        ScreenSession(Surface(ScreenFamily("phone", "p"), p, { it }, ""), false, true, false, { null }, Shots(),
            onDemandVision = OnDemandVisionRuntime({ _, _ -> throw AssertionError("an unsafe screenshot was uploaded") }, { _, _, _ -> image }))

    private fun element(label: String, secret: Boolean = false) =
        UiElement("@e1", "Button", label, 100, 100, listOf(100, 100, 240, 250), null, true, secret, false, secret = secret)

    private fun snap(elements: List<UiElement>, protected: Boolean = false): ScreenSnapshot =
        ScreenSnapshot("p1", "test.phone.screen", elements, 720, 1600, protected = protected)

    private class SnapshotPort(private var frame: ScreenSnapshot) : ScreenPort {
        var captures = 0
        var osProtected = false
        var changeInCapture = false
        override suspend fun snapshot() = frame
        override suspend fun isProtected() = osProtected
        override suspend fun screenshotPng(): ByteArray = error("must use bound capture")
        override suspend fun screenshotForExternalModel(expected: ScreenSnapshot): ByteArray {
            captures++
            if (changeInCapture) frame = frame.copy(elements = frame.elements.map { it.copy(name = "Other screen") })
            return byteArrayOf(1)
        }
        override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Failed("not_run")
        override suspend fun tapXY(x: Int, y: Int) = ActionResult.Failed("not_run")
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Failed("not_run")
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Failed("not_run")
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Failed("not_run")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Failed("not_run")
        override suspend fun back() = ActionResult.Failed("not_run")
        override suspend fun pressKey(keyCode: Int) = ActionResult.Failed("not_run")
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Failed("not_run")
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps(): List<Pair<String, String>> = emptyList()
    }
}
