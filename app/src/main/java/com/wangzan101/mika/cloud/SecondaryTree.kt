package com.wangzan101.mika.cloud

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary

/** Strictly local mirror admission. Never serialize a text, node or intermediate tree. */
internal object SecondaryTree {
    enum class Verdict { PUBLIC, UNKNOWN, PROTECTED }
    private val opaque = Regex("WebView|SurfaceView|TextureView|EditText|ComposeView|VideoView", RegexOption.IGNORE_CASE)

    fun inspect(root: AccessibilityNodeInfo, window: Int, pkg: String): Verdict {
        var count = 0
        var opaqueArea = false
        var visibleLabels = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (++count > 240 || depth > 26 || node.windowId != window ||
                node.packageName?.toString() != pkg || node.childCount > 120) {
                opaqueArea = true
                return false
            }
            val kind = node.inputType and InputType.TYPE_MASK_CLASS
            val variation = node.inputType and InputType.TYPE_MASK_VARIATION
            if (node.isPassword || kind == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD ||
                kind == InputType.TYPE_CLASS_TEXT && variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) ||
                DevPrivacyFence.protectedNode(node) || PlanPrivacy.hiddenId(node.viewIdResourceName.orEmpty())) return true
            if (node.isEditable || node.inputType != InputType.TYPE_NULL || opaque.containsMatchIn(node.className?.toString().orEmpty()))
                opaqueArea = true
            for (text in listOfNotNull(node.text, node.contentDescription, node.hintText, node.paneTitle)) {
                if (text.length > 320) { opaqueArea = true; continue }
                val label = text.toString()
                if (PlanPrivacy.protected(label) || GeneralExploreBoundary.isChallenge(label)) return true
                if (!PlanPrivacy.safeLabel(label)) opaqueArea = true
                if (node.isVisibleToUser && label.isNotBlank()) visibleLabels++
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index)
                if (child == null) opaqueArea = true else if (visit(child, depth + 1)) return true
            }
            return false
        }
        return when {
            visit(root, 0) -> Verdict.PROTECTED
            opaqueArea || visibleLabels == 0 -> Verdict.UNKNOWN
            else -> Verdict.PUBLIC
        }
    }
}
