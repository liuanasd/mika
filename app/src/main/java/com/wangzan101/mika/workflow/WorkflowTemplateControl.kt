package com.wangzan101.mika.workflow

import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.core.remote.RemoteTaskApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Workflow descriptions only. No task launcher or live-run controls are available here. */
internal class WorkflowTemplateControl(private val store: () -> WorkflowStore) {
    fun handle(req: HttpRequest): HttpResponse = try {
        when (req.path) {
            "/api/v1/control/workflows" -> {
                if (req.method != "GET") method("GET")
                else if (req.query.isNotEmpty()) invalid()
                else {
                    val templates = store().templateSnapshot()
                    response(200, buildJsonArray {
                        templates.forEach { template ->
                            add(buildJsonObject {
                                put("id", template.id)
                                put("revision", template.revision)
                                put("title", template.title)
                                put("step_count", template.steps.size)
                            })
                        }
                    }.let { buildJsonObject { put("templates", it) } }.toString())
                }
            }
            "/api/v1/control/workflow" -> when (req.method) {
                "GET" -> {
                    val id = req.query.takeIf { it.startsWith("id=") }?.removePrefix("id=")
                    if (id == null || !ID.matches(id)) invalid()
                    else {
                        val templates = store().templateSnapshot()
                        val template = templates.find { it.id == id }
                        if (template == null) error(404, "not_found", "Workflow template not found")
                        else response(200, Json.encodeToString(template))
                    }
                }
                "POST" -> save(req)
                else -> method("GET, POST")
            }
            else -> error(404, "not_found", "No such workflow endpoint")
        }
    } catch (e: WorkflowException) {
        when (e.problem) {
            WorkflowProblem.Changed -> error(409, "revision_conflict", "Fetch the latest revision before editing")
            WorkflowProblem.Full -> error(409, "workflow_capacity", "Template capacity reached")
            WorkflowProblem.Invalid -> invalid()
            else -> error(503, "workflow_unavailable", "Workflow store unavailable")
        }
    }

    private fun save(req: HttpRequest): HttpResponse {
        if (req.query.isNotEmpty()) return invalid()
        if (req.body.size > 128 * 1024) return error(413, "body_too_large", "Workflow body is too large")
        if (req.header("content-type")?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
            return error(415, "unsupported_media_type", "Expected application/json")
        }
        val body = try {
            Json.parseToJsonElement(req.body.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        } ?: return invalid()
        if (body.keys != setOf("id", "expected_revision", "title", "steps")) return invalid()
        val id = body.str("id", 80)?.takeIf(ID::matches) ?: return invalid()
        val expected = (body["expected_revision"] as? JsonPrimitive)
            ?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0 until Int.MAX_VALUE } ?: return invalid()
        val title = body.str("title", 100) ?: return invalid()
        val steps = (body["steps"] as? JsonArray)?.takeIf { it.size in 2..WorkflowStore.MAX_STEPS } ?: return invalid()
        val validated = steps.map {
            val step = it as? JsonObject ?: return invalid()
            if (step.keys != setOf("id", "title", "instruction")) return invalid()
            WorkflowStep(
                id = step.str("id", 80)?.takeIf(ID::matches) ?: return invalid(),
                title = step.str("title", 100) ?: return invalid(),
                instruction = step.str("instruction", 2000) ?: return invalid(),
            )
        }
        val saved = store().saveTemplateRemotely(id, expected, title, validated)
        return response(if (expected == 0) 201 else 200, Json.encodeToString(saved))
    }

    private fun JsonObject.str(key: String, limit: Int): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() && it.length <= limit }

    private fun invalid() = error(400, "invalid_workflow", "Invalid workflow template request")
    private fun method(allow: String) =
        error(405, "method_not_allowed", "Unsupported method", mapOf("Allow" to allow))
    private fun response(status: Int, body: String) = HttpResponse.json(status, body, NO_STORE)
    private fun error(status: Int, code: String, message: String, headers: Map<String, String> = emptyMap()) =
        RemoteTaskApi.error(status, code, message, NO_STORE + headers)

    companion object {
        private val ID = Regex("[A-Za-z0-9_\\-]{1,80}")
        private val NO_STORE = mapOf("Cache-Control" to "no-store")
    }
}
