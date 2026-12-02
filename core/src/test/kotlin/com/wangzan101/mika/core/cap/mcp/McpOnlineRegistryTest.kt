package com.wangzan101.mika.core.cap.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOnlineRegistryTest {

    @Test fun parsesOfficialRegistryRemoteAndStdioAndDeduplicatesVersions() {
        val sampleJson = """
            {
              "servers": [
                {
                  "server": {
                    "name": "io.github.upstash/context7",
                    "title": "Context7 Docs",
                    "description": "Old version",
                    "version": "1.0.0",
                    "remotes": [{ "type": "streamable-http", "url": "https://old.context7.com/mcp" }]
                  },
                  "_meta": { "io.modelcontextprotocol.registry/official": { "status": "active", "isLatest": false } }
                },
                {
                  "server": {
                    "name": "io.github.upstash/context7",
                    "title": "Context7 Docs",
                    "description": "Up-to-date docs for any library",
                    "version": "2.0.0",
                    "websiteUrl": "https://context7.com",
                    "remotes": [{ "type": "streamable-http", "url": "https://mcp.context7.com/mcp" }]
                  },
                  "_meta": { "io.modelcontextprotocol.registry/official": { "status": "active", "isLatest": true } }
                },
                {
                  "server": {
                    "name": "io.github.mcp/fetch-tool",
                    "description": "Fetch web pages cleanly",
                    "repository": { "url": "https://github.com/modelcontextprotocol/servers" },
                    "packages": [
                      {
                        "registryType": "pypi",
                        "identifier": "mcp-server-fetch",
                        "version": "0.6.2",
                        "transport": { "type": "stdio" },
                        "environmentVariables": [
                          { "name": "FETCH_API_KEY", "description": "Optional API key", "isRequired": false, "isSecret": true }
                        ]
                      }
                    ]
                  },
                  "_meta": { "io.modelcontextprotocol.registry/official": { "status": "active", "isLatest": true } }
                }
              ]
            }
        """.trimIndent()

        val presets = McpOnlineRegistry.parseRegistryResponse(sampleJson)
        assertEquals(2, presets.size)

        val remote = presets.first { it.name == "Context7 Docs" }
        assertEquals("streamable-http", remote.transport)
        assertEquals("https://mcp.context7.com/mcp", remote.endpoint)
        assertEquals("none", remote.auth)
        assertEquals("code", remote.category)

        val stdio = presets.first { it.transport == "stdio" }
        assertEquals("fields", stdio.auth)
        assertEquals(listOf("mcp-server-fetch"), stdio.command)
        assertNotNull(stdio.packageSpec)
        assertEquals("pypi", stdio.packageSpec!!.ecosystem)
        assertEquals("0.6.2", stdio.packageSpec!!.version)
        assertEquals(1, stdio.fields.size)
        assertEquals("FETCH_API_KEY", stdio.fields.single().name)
        assertTrue(stdio.fields.single().secret)
    }

    @Test fun curatedOpenSourcePresetsAllPassMikaCatalogValidator() {
        val curated = McpOnlineRegistry.curatedOpenSource()
        assertTrue(curated.size >= 5)
        assertTrue(curated.any { it.id == "online.deepwiki" && it.transport == "streamable-http" && it.auth == "none" })
        assertTrue(curated.any { it.id == "online.context7" && it.transport == "streamable-http" && it.auth == "none" })
        assertTrue(curated.any { it.transport == "stdio" && it.packageSpec != null })

        // Ensure Mika's strict resolver accepts every curated preset without errors
        val resolver = McpPresetResolver()
        curated.forEach { preset ->
            val resolved = resolver.resolveStructure(preset, emptyMap())
            if (preset.transport == "stdio") assertTrue(resolved.argv.isNotEmpty())
            else assertTrue(resolved.url.startsWith("https://"))
        }
    }
}
