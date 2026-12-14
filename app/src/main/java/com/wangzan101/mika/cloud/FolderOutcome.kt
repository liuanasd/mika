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
    private val edit: (suspend (FolderBatch) -> String?)? = null,
) {
    suspend fun execute(task: String, scope: String, goal: String, pkg: String, version: String, observed: (Int) -> Unit): FolderBatch? {
        var batch = FolderBatch.from(goal)
        if (batch != null) requireNotNull(edit)
        val count = batch?.required ?: requireNotNull(folderCount(goal))
        val canonical = "在我选的目录中新建${count}个空文件夹"
        fun fence() {
            check(current())
            tree.checkGrant()
            check(current())
        }
        fence()
        // Re-entry has no authenticated replay of a previous local dispatch. A
        // fresh partial/cancel response cannot settle an older uncertain write.
        check(!journal.unresolved(scope, task))
        val parent = tree.identity.also { require(it.isNotBlank()) }
        val salt = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")
        fun tag(raw: String) = planHash(Mac.getInstance("HmacSHA256").run {
            init(salt); doFinal(raw.toByteArray())
        })
        val root = tag("root:$parent")
        val prefix = "Mika-" + newPlanId().take(16)
        fun nameFor(index: Int) = "$prefix-${index + 1}"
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
            val target = batch?.required ?: count
            check(entries.size <= 512 - target + created.size && entries.size == ids.size && ids.none { it.isBlank() || it == parent })
            (0 until target).forEach { i ->
                val name = nameFor(i)
                val matches = entries.filter { it.name.equals(name, ignoreCase = true) }
                if (i < created.size) {
                    val entry = matches.single()
                    check(entry.name == name && entry.directory && entry.id == created[i] && tree.empty(entry.id))
                } else check(matches.isEmpty())
            }
            fence()
            return ids
        }

        var operation = "next"
        val checkpoints = mutableSetOf<String>()
        // Bounded by max items + revisions + final verification.
        for (round in 1..96) {
            if (round > 1) delay(300)
            inspect()
            observed(created.size)
            val plan = batch
            val step = created.size + 1
            val revision = plan?.revision ?: 1
            val sentRevision = if (operation == "revise") revision - 1 else revision
            val received = if (operation == "next") action else ""
            val pending = if (operation == "next") "" else action
            val objects = created.map { tag("child:$it") }
            check(plan == null || plan.owners.size == objects.size)
            val frame = newPlanId()
            val domain = if (plan == null) "mika/saf-mkdir/v1" else "mika/saf-mkdir/subgoals/v1"
            val message = (listOf(domain, task, pkg, version, canonical, sentRevision.toString(), cp,
                step.toString(), frame, received, root, count.toString(), objects.joinToString(",")) +
                plan?.signingSuffix(operation, pending).orEmpty()).joinToString("\n")
            val request = buildJsonObject {
                put("task_id", task); put("step", step); put("frame_id", frame)
                put("app_package", pkg); put("app_version", version)
                put("goal", canonical); put("goal_revision_id", sentRevision)
                if (cp.isNotEmpty()) put("checkpoint_id", cp)
                if (received.isNotEmpty()) {
                    put("receipt", buildJsonObject { put("action_id", received); put("result", "VERIFIED") })
                }
                put("folder_v1", buildJsonObject {
                    put("required", count); put("root", root)
                    put("objects", JsonArray(objects.map { JsonPrimitive(it) }))
                    if (plan != null) plan.fields(this, operation, pending)
                    put("signature", Base64.getEncoder().encodeToString(sign(message.toByteArray())))
                })
            }
            val started = now()
            val out = link.planV2(request)
            fence()
            require(out["task_id"] == JsonPrimitive(task) && out["step"] == JsonPrimitive(step) &&
                out["goal_revision_id"] == JsonPrimitive(revision))
            if (plan != null) require(out["outcome_mode"] == JsonPrimitive(GROUP_MODE))
            val terminal = if (plan == null) step > count else plan.next == null || operation == "settle"
            if (terminal) {
                if (plan != null) {
                    require(out.keys == setOf("task_id", "step", "state", "checkpoint_id",
                        "goal_revision_id", "checkpoint_mode", "outcome_mode"))
                    require(out["state"] == JsonPrimitive(plan.verdict))
                } else check(planState(out, task, step) == "VERIFIED_DONE")
                check(out["checkpoint_id"] == JsonPrimitive(cp) &&
                    out["checkpoint_mode"] == JsonPrimitive("TERMINAL") && "action_type" !in out)
                inspect() // even a matching signed prefix can have changed during the final POST
                journal.settle(scope, task)
                return plan
            }
            val extra = if (plan == null) emptySet() else setOf("outcome_mode", "subgoal_id")
            require(out.keys == setOf("task_id", "step", "frame_id", "action_id", "ttl_ms", "checkpoint_id",
                "goal_revision_id", "action_type", "folder_root", "learning_allowed", "reuse_allowed") + extra)
            require(out["frame_id"] == JsonPrimitive(frame) && out["ttl_ms"] == JsonPrimitive(60_000) &&
                out["action_type"] == JsonPrimitive("saf_mkdir_v1") && out["folder_root"] == JsonPrimitive(root) &&
                out["learning_allowed"] == JsonPrimitive(false) && out["reuse_allowed"] == JsonPrimitive(false))
            action = out.getValue("action_id").jsonPrimitive.content
            cp = out.getValue("checkpoint_id").jsonPrimitive.content
            require(action.matches(Regex("act_[0-9a-f]{32}")) && actions.add(action) && cp.matches(Regex("cp_[0-9a-f]{32}")))
            if (plan != null) {
                require(checkpoints.add(cp) && out["subgoal_id"] == JsonPrimitive(requireNotNull(plan.next).id))
                inspect()
                check(now() - started in 0L until 60_000L)
                val note = requireNotNull(edit)(plan)
                fence()
                check(now() - started in 0L until 60_000L)
                if (note != null) {
                    operation = if (note == SETTLE_GROUPS) "settle" else "revise"
                    if (operation == "revise") batch = requireNotNull(plan.revise(note))
                    continue // the old action is signed for retirement, never preflighted or dispatched
                }
            }
            val before = inspect()
            check(now() - started in 0L until 60_000L)
            val permit = link.planStatusV2(task, action)
            require(planState(permit, task, step) == "RUNNING" && permit["checkpoint_id"] == JsonPrimitive(cp) &&
                permit["goal_revision_id"] == JsonPrimitive(revision) && permit["checkpoint_mode"] == JsonPrimitive("RECEIPT"))
            // A delayed preflight must not mask revocation, collision or any change
            // in the direct-child set observed immediately before the check.
            check(inspect() == before)
            val name = nameFor(step - 1)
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
            batch = plan?.observed()
            operation = "next"
        }
        error("exhausted folder revision bound")
    }
}
