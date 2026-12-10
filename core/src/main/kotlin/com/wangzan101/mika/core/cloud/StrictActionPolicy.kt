package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.screen.uistate.ModelSnapshot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Optional, capability-gated per-assignment policy. Labels are data in the trusted contract, not model output. */
@Serializable
data class StrictActionPolicy(
    val version: Int,
    @SerialName("allowed_tap_labels") val allowedTapLabels: List<String>,
) {
    // A decoded workflow is per assignment. This transient, synchronised budget cannot be supplied on the wire.
    @kotlinx.serialization.Transient
    private val spent = mutableSetOf<String>()

    @Synchronized internal fun spend(label: String) = spent.add(label)

    fun validate(minClient: Int) {
        require(version == 1 && minClient >= MIN_CLIENT)
        require(allowedTapLabels.size <= 16 && allowedTapLabels.distinct().size == allowedTapLabels.size)
        require(allowedTapLabels.all { it.isNotBlank() && it.length <= 80 && it == it.trim() &&
            it.none { ch -> Character.isISOControl(ch) || Character.getType(ch) == Character.FORMAT.toInt() } })
    }

    fun permitsTool(name: String) = name in TOOLS

    fun permitsTapShape(args: JsonObject) = args.keys == setOf("ref", "snapshotId") &&
        listOf("ref", "snapshotId").all { (args[it] as? JsonPrimitive)?.let { v -> v.isString && v.content.isNotBlank() } == true }

    internal fun permit(frame: ModelSnapshot?, ref: String, id: String): StrictTapPermit? {
        if (frame == null || frame.snapshotId != id || !frame.port.hasWindow || frame.port.changedDuringRead ||
            frame.port.unreadableApp != null || frame.port.protected) return null
        val e = frame.elements.singleOrNull { it.ref == ref } ?: return null
        if (!e.clickable || e.editable || e.secret || e.name !in allowedTapLabels ||
            frame.elements.count { it.clickable && it.name == e.name } != 1) return null
        val portRef = frame.toPort[ref] ?: return null
        val pkg = frame.port.packageName ?: return null
        return StrictTapPermit(this, pkg, portRef, frame.port.snapshotId, e.name, e.resourceId, e.className)
    }

    companion object {
        const val MIN_CLIENT = 81
        private val TOOLS = setOf("phone_launch_app", "phone_observe", "phone_list_elements", "phone_tap", "wait", "end_not_done")
    }
}

/** Only the explicit tool-tap path can mint a permit; implicit launch/recovery/replay taps cannot. */
class StrictTapPermit internal constructor(
    private val policy: StrictActionPolicy,
    private val pkg: String,
    val portRef: String,
    val portSnapshot: String,
    private val label: String,
    private val resource: String?,
    private val clazz: String?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<StrictTapPermit>
    private val used = AtomicBoolean(false)

    fun consumeFor(policy: StrictActionPolicy, packageName: String?, ref: String, snapshot: String,
                   currentText: String?, currentDescription: String?, currentResource: String?,
                   currentClass: String?, currentClickable: Boolean, safeWindow: Boolean, currentLabelMatches: Int): Boolean {
        // Burn first, including mismatch: retry requires a new observation and a new expressly authorised action.
        if (!used.compareAndSet(false, true) || this.policy !== policy || packageName != pkg ||
            ref != portRef || snapshot != portSnapshot || !safeWindow || !currentClickable || currentLabelMatches != 1 ||
            currentResource != resource || currentClass != clazz) return false
        val labels = listOfNotNull(currentText, currentDescription).filter { it.isNotEmpty() }
        return labels.isNotEmpty() && labels.all { it == label } && label in policy.allowedTapLabels && policy.spend(label)
    }
}
