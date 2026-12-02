package com.wangzan101.mika.core.cap.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 联网 MCP 市场拉取与适配层：
 * 对接官方开源 MCP Registry (`https://registry.modelcontextprotocol.io/v0.1/servers`)，
 * 并将条目转换为 Mika 原生 [McpPreset]（远程 Streamable HTTP / SSE 免装直连，或 npm/PyPI stdio 包经沙箱下载安装）。
 */
object McpOnlineRegistry {
    const val OFFICIAL_REGISTRY_URL = "https://registry.modelcontextprotocol.io/v0.1/servers"

    private val json = Json { ignoreUnknownKeys = true }
    private val pinnedVersionRe = Regex("[0-9][A-Za-z0-9.+-]*")
    private val fieldIdRe = Regex("[A-Za-z][A-Za-z0-9_-]*")
    private val envNameRe = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val headerNameRe = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val reservedHeaders = setOf(
        "authorization", "accept", "content-type", "content-length", "host",
        "mcp-session-id", "mcp-protocol-version",
    )

    /** 精选并适配好 Mika 的开源 MCP 服务（免 Key 远程直连 + 官方开源本地包）。 */
    fun curatedOpenSource(): List<McpPreset> = listOf(
        McpPreset(
            id = "online.deepwiki",
            name = "DeepWiki",
            summary = McpCopy(mapOf(
                "zh" to "免 Key · 免费查阅任意 GitHub 开源项目文档、架构与源码问答（远程直连）",
                "en" to "Free remote MCP for querying any GitHub repository docs and architecture (no key required)",
            )),
            category = "code",
            transport = "streamable-http",
            auth = "none",
            endpoint = "https://mcp.deepwiki.com/mcp",
            officialSource = "https://docs.devin.ai/work-with-devin/deepwiki-mcp",
        ),
        McpPreset(
            id = "online.context7",
            name = "Context7",
            summary = McpCopy(mapOf(
                "zh" to "免 Key · Upstash 开源，实时获取全球技术栈与框架最新官方文档（远程直连）",
                "en" to "Upstash open-source remote MCP for up-to-date library and framework documentation",
            )),
            category = "code",
            transport = "streamable-http",
            auth = "none",
            endpoint = "https://mcp.context7.com/mcp",
            officialSource = "https://github.com/upstash/context7",
        ),
        McpPreset(
            id = "online.gitmcp",
            name = "GitMCP Docs",
            summary = McpCopy(mapOf(
                "zh" to "免 Key · 开源 GitHub 文档与代码检索服务（远程直连）",
                "en" to "Open-source remote MCP for searching GitHub docs and code",
            )),
            category = "docs",
            transport = "streamable-http",
            auth = "none",
            endpoint = "https://gitmcp.io/docs",
            officialSource = "https://github.com/idosal/git-mcp",
        ),
        McpPreset(
            id = "online.mcp-fetch",
            name = "Fetch (官方开源)",
            summary = McpCopy(mapOf(
                "zh" to "官方参考服务 · 抓取网页并转为干净 Markdown（沙箱联网下载 PyPI 包）",
                "en" to "Official MCP reference server for fetching web pages as clean Markdown (PyPI stdio)",
            )),
            category = "web",
            transport = "stdio",
            auth = "none",
            command = listOf("mcp-server-fetch"),
            packageSpec = McpPackageSpec(
                ecosystem = "pypi",
                name = "mcp-server-fetch",
                version = "0.6.2",
                source = "https://pypi.org/project/mcp-server-fetch/",
            ),
            officialSource = "https://github.com/modelcontextprotocol/servers/tree/main/src/fetch",
        ),
        McpPreset(
            id = "online.mcp-time",
            name = "Time (官方开源)",
            summary = McpCopy(mapOf(
                "zh" to "官方参考服务 · 全球时间查询与时区换算（沙箱联网下载 PyPI 包）",
                "en" to "Official MCP reference server for time and timezone conversion (PyPI stdio)",
            )),
            category = "time",
            transport = "stdio",
            auth = "none",
            command = listOf("mcp-server-time"),
            packageSpec = McpPackageSpec(
                ecosystem = "pypi",
                name = "mcp-server-time",
                version = "0.6.2",
                source = "https://pypi.org/project/mcp-server-time/",
            ),
            officialSource = "https://github.com/modelcontextprotocol/servers/tree/main/src/time",
        ),
        McpPreset(
            id = "online.mcp-sequential-thinking",
            name = "Sequential Thinking (官方开源)",
            summary = McpCopy(mapOf(
                "zh" to "官方参考服务 · 结构化多步推理画布，提升复杂任务规划能力（沙箱下载 npm 包）",
                "en" to "Official MCP reference server for structured step-by-step reflective thinking (npm stdio)",
            )),
            category = "llm",
            transport = "stdio",
            auth = "none",
            command = listOf("mcp-server-sequential-thinking"),
            packageSpec = McpPackageSpec(
                ecosystem = "npm",
                name = "@modelcontextprotocol/server-sequential-thinking",
                version = "2025.12.18",
                source = "https://www.npmjs.com/package/@modelcontextprotocol/server-sequential-thinking",
            ),
            officialSource = "https://github.com/modelcontextprotocol/servers/tree/main/src/sequentialthinking",
        ),
    )

    /** 联网拉取官方 MCP Registry 目录，并与精选开源服务合并去重。 */
    suspend fun fetch(
        http: OkHttpClient,
        query: String = "",
        limit: Int = 40,
        baseUrl: String = OFFICIAL_REGISTRY_URL,
    ): Result<List<McpPreset>> = withContext(Dispatchers.IO) {
        val q = query.trim()
        val curated = curatedOpenSource().filter { p ->
            q.isEmpty() || p.name.contains(q, ignoreCase = true) ||
                p.summary.values.values.any { it.contains(q, ignoreCase = true) } ||
                p.id.contains(q, ignoreCase = true)
        }
        val urlBuilder = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("version", "latest")
            .addQueryParameter("limit", limit.coerceIn(5, 80).toString())
        if (q.isNotEmpty()) urlBuilder.addQueryParameter("search", q)
        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("Accept", "application/json")
            .header("User-Agent", "Mika-Android-MCP/1.0")
            .get()
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("MCP Registry HTTP ${resp.code}"))
                }
                val body = resp.body?.string().orEmpty()
                val fetched = parseRegistryResponse(body)
                val merged = mergeUnique(curated, fetched)
                Result.success(merged)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 解析官方 MCP Registry API (`v0.1/servers`) 返回的 JSON 并转换为 Mika 兼容的 [McpPreset] 列表。 */
    fun parseRegistryResponse(jsonText: String): List<McpPreset> {
        val root = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return emptyList()
        val items = (root["servers"] as? JsonArray) ?: return emptyList()
        val byName = LinkedHashMap<String, Pair<Boolean, McpPreset>>()
        for (el in items) {
            val wrapper = el as? JsonObject ?: continue
            val server = (wrapper["server"] as? JsonObject) ?: wrapper
            val meta = (wrapper["_meta"] as? JsonObject)?.get("io.modelcontextprotocol.registry/official") as? JsonObject
            val status = meta?.str("status")?.lowercase()
            if (status == "deleted" || status == "deprecated") continue
            val isLatest = meta?.get("isLatest")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: true
            val rawName = server.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val existing = byName[rawName]
            if (existing != null && existing.first && !isLatest) continue
            val preset = toPreset(server, rawName) ?: continue
            byName[rawName] = isLatest to preset
        }
        val seenIds = mutableSetOf<String>()
        return byName.values.map { it.second }.filter { preset ->
            seenIds.add(preset.id) && isValidMikaPreset(preset)
        }
    }

    private fun mergeUnique(primary: List<McpPreset>, secondary: List<McpPreset>): List<McpPreset> {
        val seenIds = LinkedHashSet<String>()
        val seenUrls = LinkedHashSet<String>()
        val out = mutableListOf<McpPreset>()
        fun addIfNew(p: McpPreset) {
            val urlKey = p.endpoint.trim().lowercase().removeSuffix("/")
            if (!seenIds.add(p.id)) return
            if (urlKey.isNotEmpty() && !seenUrls.add(urlKey)) return
            out += p
        }
        primary.forEach(::addIfNew)
        secondary.forEach(::addIfNew)
        return out
    }

    private fun toPreset(server: JsonObject, rawName: String): McpPreset? {
        val id = sanitizeId(rawName)
        val displayName = server.str("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: rawName.substringAfterLast('/').replace('-', ' ').replace('_', ' ')
                .split(' ').filter { it.isNotBlank() }
                .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
                .ifBlank { rawName }
        val desc = server.str("description")?.trim().orEmpty().ifBlank { displayName }
        val officialSource = pickOfficialSource(server, rawName)
        val category = inferCategory(rawName, displayName, desc)

        // 1. 优先适配远程 Streamable HTTP / SSE（手机端零安装、最稳定流畅）
        val remotes = server["remotes"] as? JsonArray
        if (remotes != null) {
            val picked = pickRemote(remotes)
            if (picked != null) {
                val (transport, url, fields) = picked
                val auth = if (fields.isNotEmpty()) "fields" else "none"
                val tagZh = if (auth == "none") "在线远程 · 免装直连 · " else "在线远程 · "
                return McpPreset(
                    id = id,
                    name = displayName.take(60),
                    summary = McpCopy(mapOf("zh" to "$tagZh$desc", "en" to desc)),
                    category = category,
                    transport = transport,
                    auth = auth,
                    endpoint = url,
                    fields = fields,
                    officialSource = officialSource,
                )
            }
        }

        // 2. 其次适配 npm / pypi stdio 本地开源包（由 Mika 沙箱 McpPackageManager 联网下载安装）
        val packages = server["packages"] as? JsonArray
        if (packages != null) {
            val stdioPreset = pickStdioPackage(packages, id, displayName, desc, category, officialSource)
            if (stdioPreset != null) return stdioPreset
        }

        return null
    }

    private fun pickRemote(remotes: JsonArray): Triple<String, String, List<McpPresetField>>? {
        var fallbackSse: Triple<String, String, List<McpPresetField>>? = null
        for (el in remotes) {
            val r = el as? JsonObject ?: continue
            val rawType = r.str("type")?.lowercase().orEmpty()
            val transport = when {
                rawType == "streamable-http" || rawType == "streamable_http" || rawType == "http" -> "streamable-http"
                rawType == "sse" || rawType == "http-sse" -> "http-sse"
                else -> continue
            }
            val url = r.str("url")?.trim().orEmpty()
            if (!url.startsWith("https://") || url.contains('{') || url.contains('}')) continue
            val fields = parseRemoteHeaders(r["headers"] as? JsonArray)
            val candidate = Triple(transport, url, fields)
            if (transport == "streamable-http") return candidate
            if (fallbackSse == null) fallbackSse = candidate
        }
        return fallbackSse
    }

    private fun parseRemoteHeaders(headers: JsonArray?): List<McpPresetField> {
        if (headers == null) return emptyList()
        val fields = mutableListOf<McpPresetField>()
        val usedIds = mutableSetOf<String>()
        for (el in headers) {
            val h = el as? JsonObject ?: continue
            val name = h.str("name")?.trim().orEmpty()
            if (name.isEmpty()) continue
            val isRequired = h.bool("isRequired") ?: false
            val isSecret = h.bool("isSecret") ?: name.contains("auth", true) || name.contains("key", true) || name.contains("token", true)
            val helpText = h.str("description")?.trim()?.takeIf { it.isNotEmpty() }
            if (name.equals("Authorization", ignoreCase = true)) {
                val fid = uniqueFieldId("api_token", usedIds)
                fields += McpPresetField(
                    id = fid,
                    label = McpCopy(mapOf("zh" to "访问令牌 (Token)", "en" to "Access Token")),
                    secret = true,
                    required = isRequired,
                    help = helpText?.let { McpCopy(mapOf("zh" to it, "en" to it)) },
                    target = "bearer",
                )
            } else if (headerNameRe.matches(name) && name.lowercase() !in reservedHeaders) {
                val fid = uniqueFieldId(name, usedIds)
                fields += McpPresetField(
                    id = fid,
                    label = McpCopy(mapOf("zh" to name, "en" to name)),
                    secret = isSecret,
                    required = isRequired,
                    help = helpText?.let { McpCopy(mapOf("zh" to it, "en" to it)) },
                    target = "header",
                    name = name,
                )
            }
        }
        return fields
    }

    private fun pickStdioPackage(
        packages: JsonArray,
        id: String,
        displayName: String,
        desc: String,
        category: String,
        officialSource: String,
    ): McpPreset? {
        for (el in packages) {
            val pkg = el as? JsonObject ?: continue
            val eco = pkg.str("registryType")?.lowercase().orEmpty()
            if (eco != "npm" && eco != "pypi") continue
            val transportType = (pkg["transport"] as? JsonObject)?.str("type")?.lowercase() ?: "stdio"
            if (transportType != "stdio") continue
            val identifier = pkg.str("identifier")?.trim().orEmpty()
            val version = pkg.str("version")?.trim().orEmpty()
            if (identifier.isEmpty() || !pinnedVersionRe.matches(version)) continue

            val envFields = parseEnvFields(pkg["environmentVariables"] as? JsonArray)
            val binName = inferBinaryName(eco, identifier)
            val pkgSource = if (eco == "npm") "https://www.npmjs.com/package/$identifier"
            else "https://pypi.org/project/$identifier/"
            val label = if (eco == "npm") "npm 包 · " else "PyPI 包 · "
            return McpPreset(
                id = id,
                name = displayName.take(60),
                summary = McpCopy(mapOf("zh" to "$label$desc", "en" to desc)),
                category = category,
                transport = "stdio",
                auth = if (envFields.isNotEmpty()) "fields" else "none",
                command = listOf(binName),
                fields = envFields,
                packageSpec = McpPackageSpec(
                    ecosystem = eco,
                    name = identifier,
                    version = version,
                    source = pkgSource,
                ),
                officialSource = officialSource,
            )
        }
        return null
    }

    private fun parseEnvFields(envs: JsonArray?): List<McpPresetField> {
        if (envs == null) return emptyList()
        val fields = mutableListOf<McpPresetField>()
        val usedIds = mutableSetOf<String>()
        for (el in envs) {
            val e = el as? JsonObject ?: continue
            val name = e.str("name")?.trim().orEmpty()
            if (!envNameRe.matches(name)) continue
            val isRequired = e.bool("isRequired") ?: false
            val isSecret = e.bool("isSecret") ?: (name.contains("KEY", true) || name.contains("TOKEN", true) || name.contains("SECRET", true))
            val helpText = e.str("description")?.trim()?.takeIf { it.isNotEmpty() }
            val fid = uniqueFieldId(name, usedIds)
            fields += McpPresetField(
                id = fid,
                label = McpCopy(mapOf("zh" to name, "en" to name)),
                secret = isSecret,
                required = isRequired,
                help = helpText?.let { McpCopy(mapOf("zh" to it, "en" to it)) },
                target = "env",
                name = name,
            )
        }
        return fields
    }

    private fun inferBinaryName(ecosystem: String, identifier: String): String {
        val base = identifier.substringAfterLast('/')
        return when {
            ecosystem == "npm" && identifier.startsWith("@modelcontextprotocol/server-") ->
                "mcp-server-${identifier.removePrefix("@modelcontextprotocol/server-")}"
            else -> base
        }
    }

    private fun pickOfficialSource(server: JsonObject, rawName: String): String {
        val repoUrl = (server["repository"] as? JsonObject)?.str("url")?.trim()
        if (repoUrl != null && repoUrl.startsWith("https://")) return repoUrl
        val siteUrl = server.str("websiteUrl")?.trim()
        if (siteUrl != null && siteUrl.startsWith("https://")) return siteUrl
        return "https://registry.modelcontextprotocol.io/?q=${rawName.replace("/", "%2F")}"
    }

    private fun sanitizeId(rawName: String): String {
        val body = rawName.lowercase().map { ch ->
            when {
                ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '-' -> ch
                else -> '-'
            }
        }.joinToString("").replace(Regex("-{2,}"), "-").trim('-', '.')
        return "online.${body.ifEmpty { "server" }.take(64)}"
    }

    private fun uniqueFieldId(raw: String, used: MutableSet<String>): String {
        val clean = raw.map { ch ->
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("").trimStart { it !in 'A'..'Z' && it !in 'a'..'z' }
        val base = (if (clean.isNotEmpty() && fieldIdRe.matches(clean)) clean else "field").lowercase()
        var candidate = base
        var n = 2
        while (!used.add(candidate)) candidate = "${base}_$n".also { n++ }
        return candidate
    }

    private fun inferCategory(name: String, title: String, desc: String): String {
        val hay = "$name $title $desc".lowercase()
        return when {
            listOf("github", "git", "code", "repo", "docs", "context7", "wiki").any { it in hay } -> "code"
            listOf("search", "web", "fetch", "crawl", "browser", "scrape").any { it in hay } -> "web"
            listOf("sql", "postgres", "mongo", "database", "supabase", "analytics", "file").any { it in hay } -> "database"
            listOf("map", "weather", "geo", "location", "route", "travel").any { it in hay } -> "maps"
            listOf("slack", "discord", "email", "mail", "chat", "wechat", "telegram").any { it in hay } -> "chat"
            listOf("memory", "llm", "ai", "agent", "think", "vector").any { it in hay } -> "llm"
            listOf("aws", "cloud", "cloudflare", "vercel", "docker", "k8s").any { it in hay } -> "cloud"
            else -> "tasks"
        }
    }

    private fun isValidMikaPreset(preset: McpPreset): Boolean =
        runCatching {
            val wrapped = McpCatalog(McpCatalog.CurrentFormatVersion, listOf(preset))
            McpCatalogParser.parse(Json.encodeToString(McpCatalog.serializer(), wrapped))
            true
        }.getOrDefault(false)

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}
