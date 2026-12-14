package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudApi
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Recognize a complete, owner-authored intent, never a substring, revision or model field.
private val folderWish = Regex("""(?:请|帮我)?在我(?:选|选择)的(?:目录|文件夹)(?:中|里)(?:新建|创建) *([1-8一二两三四五六七八]) *个空文件夹[。！!]?""")
internal fun folderCount(text: String): Int? {
    val n = folderWish.matchEntire(text.trim())?.groupValues?.get(1)?.single() ?: return null
    if (n == '两') return 2
    return n.digitToIntOrNull() ?: ("一二三四五六七八".indexOf(n) + 1)
}

internal class LocalDirectoryEntry(val id: String, val name: String, val directory: Boolean)

// Implementations MUST offer create-new (no reuse or overwrite), stable direct-child IDs,
// complete bounded listings and independent emptiness checks. Not a generic provider plugin.
internal interface SelectedTree {
    val identity: String
    fun checkGrant()
    fun listChildren(): List<LocalDirectoryEntry>
    fun createNew(name: String): String
    fun empty(id: String): Boolean
}

/** This is a foreground user-granted action, not a general-purpose model tool. A successful
 * claim means new names were created and the entire requested set was observed empty. No
 * physical inode identity, guarantee against concurrent external edits or third-party effect. */
internal class FolderOutcome(
    private val tree: SelectedTree,
    private val journal: PlanJournal,
    private val api: CloudApi,
    private val sign: (ByteArray) -> ByteArray,
    private val current: () -> Boolean,
    private val now: () -> Long,
) {
    suspend fun execute(task: String, scope: String, goal: String, pkg: String, version: String, observed: (Int) -> Unit) {
        val count = requireNotNull(folderCount(goal))
        val canonical = "在我选的目录中新建${count}个空文件夹"
        fun fence() {
            check(current())
            tree.checkGrant()
            check(current())
        }
        fence()
        val parent = tree.identity.also { require(it.isNotBlank()) }
        val salt = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")
        fun tag(raw: String) = planHash(Mac.getInstance("HmacSHA256").run {
            init(salt); doFinal(raw.toByteArray())
        })
        val root = tag("root:$parent")
        val prefix = "Mika-" + newPlanId().take(16)
        val names = (1..count).map { "$prefix-$it" }
        val created = mutableListOf<String>()
        val actions = mutableSetOf<String>()
        val link = api.restrictedTo(current)
        var cp = ""
        var action = ""

        fun inspect(): Set<String> {
            fence()
            check(tree.identity == parent)
            val entries = tree.listChildren()
            val ids = entries.map { it.id }.toSet()
            check(entries.size <= 512 - count + created.size && entries.size == ids.size && ids.none { it.isBlank() || it == parent })
            names.forEachIndexed { i, name ->
                val matches = entries.filter { it.name.equals(name, ignoreCase = true) }
                if (i < created.size) {
                    val entry = matches.single()
                    check(entry.name == name && entry.directory && entry.id == created[i] && tree.empty(entry.id))
                } else check(matches.isEmpty())
            }
            fence()
            return ids
        }

        for (step in 1..count + 1) {
            if (step > 1) delay(300) // Respect the existing four requests/second/device lane.
            inspect()
            observed(created.size)
            val objects = created.map { tag("child:$it") }
            val frame = newPlanId()
            val message = listOf("mika/saf-mkdir/v1", task, pkg, version, canonical, "1", cp, step.toString(),
                frame, action, root, count.toString(), objects.joinToString(",")).joinToString("\n")
            val request = buildJsonObject {
                put("task_id", task); put("step", step); put("frame_id", frame)
                put("app_package", pkg); put("app_version", version)
                put("goal", canonical); put("goal_revision_id", 1)
                if (step > 1) {
                    put("checkpoint_id", cp)
                    put("receipt", buildJsonObject { put("action_id", action); put("result", "VERIFIED") })
                }
                put("folder_v1", buildJsonObject {
                    put("required", count); put("root", root)
                    put("objects", JsonArray(objects.map { JsonPrimitive(it) }))
                    put("signature", Base64.getEncoder().encodeToString(sign(message.toByteArray())))
                })
            }
            val started = now()
            val out = link.planV2(request)
            fence()
            require(out["task_id"] == JsonPrimitive(task) && out["step"] == JsonPrimitive(step) &&
                out["goal_revision_id"] == JsonPrimitive(1))
            if (step > count) {
                check(planState(out, task, step) == "VERIFIED_DONE" && out["checkpoint_id"] == JsonPrimitive(cp) &&
                    out["checkpoint_mode"] == JsonPrimitive("TERMINAL") && "action_type" !in out)
                inspect()
                journal.settle(scope, task)
                return
            }
            require(out.keys == setOf("task_id", "step", "frame_id", "action_id", "ttl_ms", "checkpoint_id",
                "goal_revision_id", "action_type", "folder_root", "learning_allowed", "reuse_allowed"))
            require(out["frame_id"] == JsonPrimitive(frame) && out["ttl_ms"] == JsonPrimitive(60_000) &&
                out["action_type"] == JsonPrimitive("saf_mkdir_v1") && out["folder_root"] == JsonPrimitive(root) &&
                out["learning_allowed"] == JsonPrimitive(false) && out["reuse_allowed"] == JsonPrimitive(false))
            action = out.getValue("action_id").jsonPrimitive.content
            cp = out.getValue("checkpoint_id").jsonPrimitive.content
            require(action.matches(Regex("act_[0-9a-f]{32}")) && actions.add(action) && cp.matches(Regex("cp_[0-9a-f]{32}")))
            val before = inspect()
            check(now() - started in 0L until 60_000L)
            val permit = link.planStatusV2(task, action)
            require(planState(permit, task, step) == "RUNNING" && permit["checkpoint_id"] == JsonPrimitive(cp) &&
                permit["goal_revision_id"] == JsonPrimitive(1) && permit["checkpoint_mode"] == JsonPrimitive("RECEIPT"))
            // A delayed preflight must not mask revocation, collision or any change
            // in the direct-child set observed immediately before the check.
            check(inspect() == before)
            val name = names[step - 1]
            // A pending ordinal in this tree blocks a second invocation even with a new random name.
            val key = planHash("saf-mkdir-v1:$parent:$step".toByteArray())
            fence()
            journal.reserve(scope, task, key)
            try {
                fence()
                check(now() - started in 0L until 60_000L && tree.identity == parent)
            } catch (e: Exception) {
                journal.unreserve(scope, task, key) // strictly before provider handoff
                throw e
            }
            val id = tree.createNew(name)
            check(id.isNotBlank() && id != parent && id !in before && id !in created)
            created += id
            inspect()
        }
    }
}
