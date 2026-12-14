package com.wangzan101.mika.cloud

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.ViewConfiguration
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/** The relay binds the model's normalized L2 point to one exact L2 region; L3 can only
 * select an OCR ref. Only the center of its freshly revalidated local crop box can be hit.
 * Neither the model nor a stored observation can inject device pixels into a gesture. */
internal object V33PlanGesture {
    private fun rect(item: PlanControl, region: Rect): Rect {
        val b = item.bounds1000
        planRequire(b.size == 4 && b.all { it in 0..1000 } && b[0] < b[2] && b[1] < b[3],
            "STALE_FRAME", "无法定位当前屏幕目标。")
        fun x(v: Int) = region.left + ((region.width() * v.toLong() + 500) / 1000).toInt()
        fun y(v: Int) = region.top + ((region.height() * v.toLong() + 500) / 1000).toInt()
        return Rect(x(b[0]), y(b[1]), x(b[2]), y(b[3]))
    }

    suspend fun issue(
        service: AccessibilityService, frame: PlanFrame, proposal: PlanProposal, goal: String,
        preflight: (Rect, Int, Int) -> Unit, handoff: () -> Unit, route: (String) -> Unit,
    ): Boolean {
        val region = requireNotNull(frame.region)
        val item = frame.target(proposal.targetRef)
        PlanPrivacy.guardVisual(goal, item, proposal.type)
        val box = rect(item, region)
        // v4.4 C08-2: when the relay forwarded a validated vision_region_v1 box,
        // inverse-map it against this frame's real crop rect into display pixels.
        // The tapped point must remain inside the freshly revalidated crop.
        val mapped = proposal.visionRegion?.let { vr ->
            val (px, py) = mapNormalizedRegionToDisplayPx(
                vr.xMin, vr.yMin, vr.xMax, vr.yMax,
                cropLeft = region.left, cropTop = region.top, cropWidth = region.width(), cropHeight = region.height(),
            )
            planRequire(region.contains(px.toInt(), py.toInt()), "STALE_FRAME", "视觉坐标超出当前屏幕范围。")
            px.toInt() to py.toInt()
        }
        val x = mapped?.first ?: box.centerX()
        val y = mapped?.second ?: box.centerY()
        planRequire(!proposal.inBurst && box.width() >= 4 && box.height() >= 4 && region.contains(box) &&
            frame.items.none { it.ref != item.ref && rect(it, region).contains(x, y) },
            "NO_ACTION_SUPPORT", "屏幕控件位置不够清晰，未执行。")
        var x2 = x
        var y2 = y
        val duration = when (proposal.type) {
            "tap" -> 65L
            "long_press" -> (ViewConfiguration.getLongPressTimeout().toLong() + 150L).also {
                planRequire(it in 250..3_000L, "NO_ACTION_SUPPORT", "当前长按时长无法安全执行。")
            }
            "swipe" -> {
                val w = region.width()
                val h = region.height()
                // Travel stays inside the captured region. No edge navigation,
                // notification shade, unbounded displacement or model duration.
                when (proposal.direction) {
                    "up" -> y2 = maxOf(y - h / 3, region.top + h / 12)
                    "down" -> y2 = minOf(y + h / 3, region.bottom - h / 12)
                    "left" -> x2 = maxOf(x - w / 3, region.left + w / 12)
                    "right" -> x2 = minOf(x + w / 3, region.right - w / 12)
                    else -> throw PlanHalt("NO_ACTION_SUPPORT", "不支持的滑动方向。")
                }
                planRequire(abs(x - x2) + abs(y - y2) >= minOf(w, h) / 9 &&
                    (if (x != x2) abs(x - x2) >= w / 9 else abs(y - y2) >= h / 9),
                    "NO_ACTION_SUPPORT", "滑动空间不足，未执行。")
                360L
            }
            else -> throw PlanHalt("NO_ACTION_SUPPORT", "不支持该屏幕手势。")
        }
        val swept = Rect(minOf(x, x2), minOf(y, y2), maxOf(x, x2) + 1, maxOf(y, y2) + 1)
        planRequire(region.contains(swept), "STALE_FRAME", "手势超出当前可操作范围。")
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            if (proposal.type == "swipe") lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration)).build()
        currentCoroutineContext().ensureActive()
        // Never replay an issued gesture on cancellation or a missing callback.
        return withTimeoutOrNull(duration + 1_400L) {
            suspendCancellableCoroutine<Boolean> { waiting ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        if (waiting.isActive) waiting.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription) {
                        if (waiting.isActive) waiting.resume(false)
                    }
                }
                preflight(swept, x, y)
                if (!waiting.isActive) return@suspendCancellableCoroutine
                handoff()
                route("visual_" + proposal.type)
                if (service.dispatchGesture(gesture, callback, null)) {
                    com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                } else if (waiting.isActive) waiting.resume(false)
            }
        } ?: false
    }
}

/** v4.4 C08-2: inverse-map a validated vision_region_v1 normalized [0,1000] box to
 * the target display's physical pixel centre using the real crop rect. Never dispatch
 * raw model pixels; the box must first pass relay validateVisionRegionV1. */
internal fun mapNormalizedRegionToDisplayPx(
    xMin: Int, yMin: Int, xMax: Int, yMax: Int,
    cropLeft: Int, cropTop: Int, cropWidth: Int, cropHeight: Int,
): Pair<Float, Float> {
    require(xMin in 0..999 && xMax in (xMin + 1)..1000) { "INVALID_X_REGION" }
    require(yMin in 0..999 && yMax in (yMin + 1)..1000) { "INVALID_Y_REGION" }
    require(cropWidth > 0 && cropHeight > 0) { "INVALID_CROP" }
    val cx = cropLeft + ((xMin + xMax) / 2000f) * cropWidth
    val cy = cropTop + ((yMin + yMax) / 2000f) * cropHeight
    return cx to cy
}
