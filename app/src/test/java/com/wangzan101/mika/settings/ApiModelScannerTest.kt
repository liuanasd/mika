package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelListResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApiModelScannerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun testStore(): ProviderStore {
        val plainCipher = object : KeyCipher {
            override fun encrypt(plain: ByteArray): ByteArray = plain
            override fun decrypt(data: ByteArray): ByteArray = data
        }
        return ProviderStore(tmp.newFolder("providers"), plainCipher)
    }

    @Test fun mergeImportedModelsDeduplicatesUpgradesMetadataAndCountsNew() {
        val existing = listOf(
            ListedModel(id = "gpt-4o", vision = null),
            ListedModel(id = "legacy-model", vision = false),
        )
        val scanned = listOf(
            ListedModel(id = "gpt-4o", vision = true, toolCalls = true, contextTokens = 128_000),
            ListedModel(id = "claude-sonnet-4", vision = true, toolCalls = true, reasoning = true),
            ListedModel(id = "deepseek-chat", toolCalls = true),
        )
        val (merged, added) = ApiModelScanner.mergeImportedModels(existing, scanned)
        assertEquals(4, merged.size)
        assertEquals(2, added)
        val upgraded = merged.first { it.id == "gpt-4o" }
        assertEquals(true, upgraded.vision)
        assertEquals(128_000, upgraded.contextTokens)
        assertTrue(merged.any { it.id == "legacy-model" })
        assertTrue(merged.any { it.id == "claude-sonnet-4" })
    }

    @Test fun likelyChatModelClassifierDistinguishesChatFromUtilityModels() {
        assertTrue(ApiModelScanner.isLikelyChatModel(ListedModel("gpt-4o")))
        assertTrue(ApiModelScanner.isLikelyChatModel(ListedModel("claude-sonnet-4-20250514")))
        assertTrue(ApiModelScanner.isLikelyChatModel(ListedModel("deepseek-reasoner")))
        assertFalse(ApiModelScanner.isLikelyChatModel(ListedModel("text-embedding-3-large")))
        assertFalse(ApiModelScanner.isLikelyChatModel(ListedModel("whisper-1")))
        assertFalse(ApiModelScanner.isLikelyChatModel(ListedModel("tts-1-hd")))
        assertFalse(ApiModelScanner.isLikelyChatModel(ListedModel("dall-e-3")))
        assertFalse(ApiModelScanner.isLikelyChatModel(ListedModel("bge-reranker-v2-m3")))
        assertFalse(ApiModelScanner.isLikelyChatModel(ListedModel("custom-model", chat = false)))
    }

    @Test fun deriveProviderNameExtractsCleanHost() {
        assertEquals("relay.example.com", ApiModelScanner.deriveProviderName("https://api.relay.example.com/v1", ProviderConfig.Kind.OpenAiCompat))
        assertEquals("my-proxy.io", ApiModelScanner.deriveProviderName("https://my-proxy.io:8443/v1", ProviderConfig.Kind.OpenAiCompat))
    }

    @Test fun scanConfiguredProvidersAndImportSelectedMergesIntoStore() = runBlocking {
        val store = testStore()
        val p = store.connect(
            name = "MyRelay",
            kind = ProviderConfig.Kind.OpenAiCompat,
            baseUrl = "https://relay.example.com/v1",
            apiKey = "test-placeholder-token",
            models = listOf(ListedModel("gpt-4o-mini")),
        )
        val scanner = ApiModelScanner()
        scanner.scanConfiguredProviders(this, store) {
            ModelListResult.Ok(
                listOf(
                    ListedModel("gpt-4o-mini", vision = true),
                    ListedModel("claude-sonnet-4", vision = true, toolCalls = true),
                    ListedModel("text-embedding-3-small"),
                ),
            )
        }
        while (scanner.state.value.scanning) delay(20)
        assertEquals(3, scanner.state.value.totalDiscovered)
        assertEquals(2, scanner.state.value.totalNew)
        assertEquals(3, scanner.state.value.selectedCount)

        // Filter to chat-only and import
        val keys = scanner.state.value.items.map { it.key }.toSet()
        scanner.selectOnlyChat(keys)
        assertEquals(2, scanner.state.value.selectedCount)

        val summary = scanner.importSelected(store)
        assertEquals(1, summary.providerCount)
        assertEquals(2, summary.importedCount)
        assertEquals(1, summary.newlyAddedCount)
        val updated = store.provider(p.id)
        assertNotNull(updated)
        assertEquals(setOf("gpt-4o-mini", "claude-sonnet-4"), updated!!.models!!.map { it.id }.toSet())
    }

    @Test fun scanCustomApiCreatesProviderAndImportsAllModels() = runBlocking {
        val store = testStore()
        val scanner = ApiModelScanner()
        scanner.scanCustomApi(
            scope = this,
            store = store,
            name = "",
            kind = ProviderConfig.Kind.OpenAiCompat,
            baseUrl = "https://gateway.example.org/v1",
            apiKey = "demo-key-placeholder",
        ) { _, _, _ ->
            ModelListResult.Ok(
                listOf(
                    ListedModel("qwen-max", toolCalls = true),
                    ListedModel("deepseek-v3", toolCalls = true),
                    ListedModel("gemini-2.5-pro", vision = true, toolCalls = true),
                ),
            )
        }
        while (scanner.state.value.scanning) delay(20)
        assertEquals(3, scanner.state.value.totalDiscovered)
        val summary = scanner.importSelected(store)
        assertEquals(1, summary.providerCount)
        assertEquals(3, summary.importedCount)
        assertEquals(3, summary.newlyAddedCount)
        assertNotNull(summary.firstProviderId)
        val saved = store.provider(summary.firstProviderId!!)
        assertNotNull(saved)
        assertEquals("gateway.example.org", saved!!.name)
        assertEquals(3, saved.models?.size)
    }
}
