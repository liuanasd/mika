package com.wangzan101.mika.cloud

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import com.wangzan101.mika.settings.SafetyPreferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Zero-friction passive user demonstration recorder.
 *
 * Only active while a task is in PAUSED_FOR_HUMAN. If the user manually taps or scrolls
 * 1-2 steps on the phone to unblock Mika and then clicks Resume, these desensitized
 * structural steps are automatically attached to `resume_held=true` (`user_demo_steps`)
 * so Relay can continue immediately AND learn the demonstration in L2 memory.
 *
 * Security invariants:
 *  - Strictly ignores Mika's own UI, password fields, S1/S2 sensitive controls, and raw typed text.
 *  - Keeps at most 3 steps in memory; cleared immediately on consume/stop.
 */
internal object UserDemoRecorder {
    private const val MAX_STEPS = 3

    internal data class DemoStep(
        val actionType: String,
        val appPackage: String,
        val targetResource: String = "",
        val role: String = "",
        val label: String = "",
        val x: Int = 0,
        val y: Int = 0,
    ) {
        fun wire(): JsonObject = buildJsonObject {
            put("action_type", actionType)
            if (appPackage.isNotBlank()) put("app_package", appPackage)
            if (targetResource.isNotBlank()) put("target_resource", targetResource)
            if (role.isNotBlank()) put("role", role)
            if (label.isNotBlank()) put("label", label)
            if (x in 1..1000 && y in 1..1000) {
                put("x", x)
                put("y", y)
            }
        }
    }

    @Volatile private var activeTaskId: String = ""
    @Volatile private var enabled: Boolean = true
    private val steps = ArrayDeque<DemoStep>(MAX_STEPS)

    @Synchronized
    fun setEnabled(on: Boolean) {
        enabled = on
        if (!on) stop()
    }

    @Synchronized
    fun start(taskId: String) {
        if (!enabled || taskId.isBlank()) return
        activeTaskId = taskId
        steps.clear()
    }

    @Synchronized
    fun stop(taskId: String? = null) {
        if (taskId == null || activeTaskId == taskId) {
            activeTaskId = ""
            steps.clear()
        }
    }

    @Synchronized
    fun consume(taskId: String): List<DemoStep> {
        if (activeTaskId != taskId) return emptyList()
        val out = steps.toList()
        activeTaskId = ""
        steps.clear()
        return out
    }

    fun toJsonArray(list: List<DemoStep>): JsonArray = JsonArray(list.map(DemoStep::wire))

    fun onEvent(event: AccessibilityEvent, ownPackage: String, screenWidth: Int, screenHeight: Int) {
        if (!enabled || activeTaskId.isEmpty()) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == ownPackage || pkg.startsWith("com.wangzan101.mika")) return
        if (event.isPassword) return
        val action = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "tap"
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "long_press"
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> "scroll"
            else -> return
        }
        val source = runCatching { event.source }.getOrNull()
        try {
            if (source != null && source.isPassword && !SafetyPreferences.current().allowS1) return
            val rawRes = source?.viewIdResourceName?.trim().orEmpty()
            val rawRole = (source?.className ?: event.className)?.toString()?.substringAfterLast('.').orEmpty()
            val rawLabel = (source?.text ?: source?.contentDescription ?: event.contentDescription
                ?: event.text?.firstOrNull())?.toString()?.trim().orEmpty().take(32)
            // Never record S1/S2 sensitive or secret text into user demonstrations.
            if (rawLabel.isNotBlank() && (!PlanPrivacy.safeLabel(rawLabel, 32) || PlanPrivacy.protected(rawLabel))) return
            if (rawRes.isNotBlank() && PlanPrivacy.hiddenId(rawRes)) return

            var nx = 0
            var ny = 0
            if (source != null && screenWidth > 0 && screenHeight > 0) {
                val rect = Rect()
                source.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    nx = ((rect.centerX().toFloat() / screenWidth) * 1000f).toInt().coerceIn(0, 1000)
                    ny = ((rect.centerY().toFloat() / screenHeight) * 1000f).toInt().coerceIn(0, 1000)
                }
            }
            recordStep(DemoStep(action, pkg, rawRes, rawRole, rawLabel, nx, ny))
        } finally {
            @Suppress("DEPRECATION")
            runCatching { source?.recycle() }
        }
    }

    @Synchronized
    internal fun recordStep(step: DemoStep) {
        if (activeTaskId.isEmpty()) return
        // Deduplicate consecutive identical scroll spam.
        if (step.actionType == "scroll" && steps.lastOrNull()?.actionType == "scroll" &&
            steps.lastOrNull()?.appPackage == step.appPackage) return
        if (steps.size >= MAX_STEPS) steps.removeFirst()
        steps.addLast(step)
    }
}
