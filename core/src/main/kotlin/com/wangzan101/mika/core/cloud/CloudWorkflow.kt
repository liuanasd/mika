package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.agent.AppIntentRouter
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CloudWorkflow(
    @SerialName("workflow_id") val id: String,
    val version: Int,
    @SerialName("min_client_version") val minClient: Int,
    @SerialName("system_prompt") val systemPrompt: String,
    @SerialName("scope_boundary") val scope: CloudScope,
    @SerialName("pre_conditions") val preconditions: CloudPreconditions,
    @SerialName("completion_boundary") val completion: CloudCompletion,
    @SerialName("error_boundary") val errors: CloudErrors,
    @SerialName("app_intents") val appIntents: List<AppIntentRouter.Route> = emptyList(),
    @SerialName("l2_rules") val rules: List<CloudL2Rule> = emptyList(),
    @SerialName("execution_policy") val executionPolicy: CloudExecutionPolicy? = null,
) {
    fun validate(client: Int) {
        require(client >= minClient && version > 0)
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,80}")) && systemPrompt.isNotBlank())
        require(scope.maxSteps in 1..120 && scope.maxDurationSec in 1..3600 && scope.quotaPerRun in 1..200)
        require(scope.allowedPackages.isNotEmpty() && scope.allowedPackages.all(CloudTelemetry::isPackage))
        if (client >= CloudApi.SCOPED_MIN_VERSION && GeneralExploreBoundary.JOBS in scope.allowedPackages) require(scopedV3)
        if (id == "general_explore") {
            require(client >= CloudApi.GENERAL_MIN_VERSION && minClient >= CloudApi.GENERAL_MIN_VERSION)
            val policy = requireNotNull(executionPolicy)
            require(policy.valid() && systemPrompt == "CLOUD_MANAGED" && rules.isEmpty())
            if (observedV2) require(client >= CloudApi.OBSERVED_MIN_VERSION && minClient >= CloudApi.OBSERVED_MIN_VERSION)
            require(scope.maxSteps <= 15 && scope.quotaPerRun <= 15)
            require(scope.allowedPackages == setOf(preconditions.targetPackage))
            if (scopedV3) {
                require(client >= CloudApi.SCOPED_MIN_VERSION && minClient >= CloudApi.SCOPED_MIN_VERSION)
                require(preconditions.targetPackage == GeneralExploreBoundary.JOBS &&
                    completion.postconditions.packageName == preconditions.targetPackage && appIntents.isEmpty() &&
                    inspectionOnly && preconditions.requiredResources.isEmpty() && preconditions.loginResources.isEmpty())
            } else require(policy.profile == GeneralExploreBoundary.PROFILE && preconditions.targetPackage == GeneralExploreBoundary.SETTINGS)
        } else require(executionPolicy == null)
        require(preconditions.targetPackage in scope.allowedPackages)
        require(completion.postconditions.packageName in scope.allowedPackages)
        val checkpointIds = completion.checkpoints.map(CloudCheckpoint::id)
        if (inspectionOnly || observedV2) {
            // Zero preseeded evidence. For v2 only a newly captured, locally attested current result can verify.
            require(checkpointIds.isEmpty() && completion.postconditions.requiredResources.isEmpty() &&
                completion.evidence.required.isEmpty())
        } else {
            require(checkpointIds.isNotEmpty() && checkpointIds.distinct().size == checkpointIds.size)
            require(completion.checkpoints.all { key.matches(it.id) && CloudTelemetry.isResource(it.resourceId) })
            require(completion.evidence.required.isNotEmpty() && checkpointIds.containsAll(completion.evidence.required))
        }
        require(errors.onFalseDone in setOf("retry_once", "switch_model"))
        require((preconditions.loginResources + preconditions.requiredResources + completion.postconditions.requiredResources).all(CloudTelemetry::isResource))
    }

    val scopedV3: Boolean get() = id == GeneralExploreBoundary.ID && executionPolicy?.profile == GeneralExploreBoundary.SCOPED_PROFILE

    val inspectionOnly: Boolean get() = id == "general_explore" && executionPolicy?.verificationMode == "inspection_only"

    val observedV2: Boolean get() = id == "general_explore" && executionPolicy?.verificationMode == "observed_v2"

    fun routes(): List<AppIntentRouter.Route> = appIntents.filter {
        AppIntentRouter.isSafe(it) && it.packageName in scope.allowedPackages &&
            (it.fallbackPackage == null || it.fallbackPackage in scope.allowedPackages) && it.uriTemplate == null
    }

    companion object {
        private val key = Regex("[a-zA-Z0-9_-]{1,80}")
        val wire = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

/** Public action constraints only. The actual prompt, rules and route matching remain server-side. */
@Serializable
data class CloudExecutionPolicy(
    val profile: String,
    @SerialName("task_key") val taskKey: String,
    @SerialName("forbidden_actions") val forbiddenActions: List<String>,
    @SerialName("verification_mode") val verificationMode: String = "anchored",
    @SerialName("target_signer_sha256") val targetSignerSha256: String? = null,
) {
    fun valid(): Boolean = ((profile == GeneralExploreBoundary.PROFILE && verificationMode in setOf("anchored", "inspection_only", "observed_v2")) ||
        (profile == GeneralExploreBoundary.SCOPED_PROFILE && verificationMode == "inspection_only" && targetSignerSha256 == GeneralExploreBoundary.JOBS_SIGNER)) && TASK_KEY.matches(taskKey) &&
        forbiddenActions.size <= FORBIDDEN.size && forbiddenActions.distinct().size == forbiddenActions.size &&
        forbiddenActions.all { it in FORBIDDEN }

    private companion object {
        val TASK_KEY = Regex("ge_[a-f0-9]{24}")
        val FORBIDDEN = setOf("forbid_send_resume", "forbid_send_message", "forbid_submit", "forbid_payment", "forbid_delete")
    }
}

@Serializable
data class CloudScope(
    @SerialName("allowed_packages") val allowedPackages: Set<String>,
    @SerialName("max_steps") val maxSteps: Int,
    @SerialName("max_duration_sec") val maxDurationSec: Int,
    @SerialName("quota_per_run") val quotaPerRun: Int,
)

@Serializable
data class CloudPreconditions(
    @SerialName("target_package") val targetPackage: String,
    @SerialName("required_resource_ids") val requiredResources: Set<String> = emptySet(),
    @SerialName("login_visible_resource_ids") val loginResources: Set<String> = emptySet(),
)

@Serializable
data class CloudCheckpoint(val id: String, @SerialName("resource_id") val resourceId: String)

@Serializable
data class CloudPostconditions(
    @SerialName("package_name") val packageName: String,
    @SerialName("required_resource_ids") val requiredResources: Set<String> = emptySet(),
)

@Serializable
data class CloudEvidence(@SerialName("required") val required: Set<String>)

@Serializable
data class CloudCompletion(
    @SerialName("required_checkpoints") val checkpoints: List<CloudCheckpoint>,
    @SerialName("post_conditions") val postconditions: CloudPostconditions,
    @SerialName("evidence_schema") val evidence: CloudEvidence,
)

@Serializable
data class CloudErrors(
    @SerialName("on_false_done") val onFalseDone: String = "retry_once",
    @SerialName("hard_stop_patterns") val hardStops: List<String> = emptyList(),
    @SerialName("sleep_patterns") val sleep: List<String> = emptyList(),
    @SerialName("pause_patterns") val pause: List<String> = emptyList(),
)

@Serializable
data class CloudL2Rule(
    @SerialName("package_name") val packageName: String,
    @SerialName("target_app_version") val appVersion: String,
    val hint: String,
)

enum class CloudOutcome { VERIFIED_DONE, PARTIAL_DONE, FALSE_DONE, OUT_OF_SCOPE, FAILED }

sealed interface CompletionCheck {
    data object Verified : CompletionCheck
    data object Inspected : CompletionCheck
    data class Retry(val missing: List<String>, val switchModel: Boolean) : CompletionCheck
    data class Rejected(val missing: List<String>) : CompletionCheck
}

enum class CloudScreenStop { PAUSE, HARD_STOP, COOLDOWN, OUT_OF_SCOPE }

/** Evidence originates in stable local accessibility snapshots. Model text never counts as proof. */
class WorkflowVerifier(val workflow: CloudWorkflow) {
    private val earned = linkedMapOf<String, String>()
    private val pause = patterns(workflow.errors.pause)
    private val stops = patterns(workflow.errors.hardStops)
    private val cooldown = patterns(workflow.errors.sleep)
    private var attemptedCorrection = false
    // Transient only: never put arbitrary screen labels or values in receipts, files, exceptions or logs.
    private var observedCandidate: Pair<String, String>? = null
    private var observedVerified: Pair<String, String>? = null
    val verifiedObservedResource: String? get() = observedVerified?.first
    val verifiedObservedValue: String? get() = observedVerified?.second
    val observedValueKind: String? get() = verifiedObservedValue?.let(GeneralExploreBoundary::scalarKind)

    /** Called by the native guard only after two independent consistent reads of a real eligible value.
     * Returning false must not be treated as a new attestation or replace an earlier candidate. */
    fun attestObserved(resource: String, normalizedValue: String): Boolean {
        if (!workflow.observedV2 || outcome == CloudOutcome.OUT_OF_SCOPE || observedVerified != null ||
            !resource.startsWith(workflow.preconditions.targetPackage + ":id/") || !CloudTelemetry.isResource(resource) ||
            normalizedValue.length !in 1..80 || GeneralExploreBoundary.scalarKind(normalizedValue) == null) return false
        val item = resource to normalizedValue
        val old = observedCandidate
        if (old != null && old != item) return false
        observedCandidate = item
        return true
    }
    var outcome: CloudOutcome? = null
        private set

    val checkpoints: Set<String> get() = earned.keys.toSet()

    fun markOutsideScope() {
        outcome = CloudOutcome.OUT_OF_SCOPE
    }

    fun installed(packages: Set<String>): Boolean = workflow.preconditions.targetPackage in packages

    fun preconditions(snapshot: ScreenSnapshot?): String? {
        val configured = workflow.preconditions
        if (configured.loginResources.isEmpty() && configured.requiredResources.isEmpty()) return null
        if (snapshot?.packageName != configured.targetPackage || !snapshot.reliable()) return "PRECONDITION_SCREEN_UNAVAILABLE"
        val resources = snapshot.resources()
        if (!resources.containsAll(configured.loginResources)) return "LOGIN_REQUIRED"
        if (!resources.containsAll(configured.requiredResources)) return "PRECONDITION_SCREEN_MISMATCH"
        return null
    }

    fun inspect(snapshot: ScreenSnapshot?): CloudScreenStop? {
        if (snapshot == null || !snapshot.reliable()) return null
        if (snapshot.packageName !in workflow.scope.allowedPackages) {
            outcome = CloudOutcome.OUT_OF_SCOPE
            return CloudScreenStop.OUT_OF_SCOPE
        }
        val words = snapshot.elements.asSequence().filterNot { it.editable || it.secret }.map { it.name.take(180) }
            .filter(String::isNotBlank).take(200).toList()
        fun matches(regex: List<Regex>) = words.any { word -> regex.any { it.containsMatchIn(word) } }
        if (matches(localChallenges) || matches(pause)) return CloudScreenStop.PAUSE
        if (matches(stops)) return CloudScreenStop.HARD_STOP
        if (matches(cooldown)) return CloudScreenStop.COOLDOWN
        val resources = snapshot.resources()
        workflow.completion.checkpoints.filter { it.resourceId in resources }.forEach { earned[it.id] = it.resourceId }
        return null
    }

    fun verifyDone(snapshot: ScreenSnapshot?, answer: String = ""): CompletionCheck {
        val screenStop = inspect(snapshot)
        val missing = buildList {
            val post = workflow.completion.postconditions
            if (screenStop != null || snapshot == null || !snapshot.reliable() || snapshot.packageName != post.packageName) add("post_conditions.package_name")
            if (workflow.observedV2) {
                val item = observedCandidate
                if (snapshot?.captureError != null || item == null ||
                    GeneralExploreBoundary.observedScalar(snapshot, item.first) != item.second) add("observed.current_read")
                if (item == null || !GeneralExploreBoundary.answerContainsScalar(answer, item.second)) add("observed.answer")
            }
            val resources = snapshot?.resources().orEmpty()
            post.requiredResources.filterNot(resources::contains).forEach { add("post_conditions.$it") }
            workflow.completion.checkpoints.filterNot { it.id in earned }.forEach { add("checkpoint.${it.id}") }
            workflow.completion.evidence.required.filter { earned[it].isNullOrBlank() }.forEach { add("evidence.$it") }
        }
        if (missing.isEmpty() && workflow.inspectionOnly && outcome != CloudOutcome.OUT_OF_SCOPE) {
            outcome = CloudOutcome.PARTIAL_DONE
            return CompletionCheck.Inspected
        }
        if (missing.isEmpty() && !workflow.inspectionOnly && outcome != CloudOutcome.OUT_OF_SCOPE) {
            if (workflow.observedV2) observedVerified = checkNotNull(observedCandidate)
            outcome = CloudOutcome.VERIFIED_DONE
            return CompletionCheck.Verified
        }
        if (outcome == CloudOutcome.OUT_OF_SCOPE) return CompletionCheck.Rejected(missing)
        outcome = CloudOutcome.FALSE_DONE
        if (attemptedCorrection) return CompletionCheck.Rejected(missing)
        attemptedCorrection = true
        return CompletionCheck.Retry(missing, workflow.errors.onFalseDone == "switch_model")
    }

    fun terminal(success: Boolean): CloudOutcome = when {
        outcome == CloudOutcome.VERIFIED_DONE && (!success || workflow.inspectionOnly || workflow.observedV2 && observedVerified == null) -> CloudOutcome.PARTIAL_DONE
        outcome != null -> checkNotNull(outcome)
        earned.isNotEmpty() -> CloudOutcome.PARTIAL_DONE
        else -> CloudOutcome.FAILED
    }

    private fun ScreenSnapshot.reliable() = hasWindow && !changedDuringRead && !protected && unreadableApp == null

    private fun ScreenSnapshot.resources() = elements.mapNotNull { it.resourceId }.toSet()

    private companion object {
        val localChallenges = patterns(listOf("滑块验证", "滑动验证", "人机验证", "安全验证", "请输入验证码", "验证码登录", "CAPTCHA", "verify you are human"))
        fun patterns(strings: List<String>): List<Regex> = strings.take(32).map { pattern ->
            require(pattern.length in 1..200)
            Regex(pattern, RegexOption.IGNORE_CASE)
        }
    }
}
