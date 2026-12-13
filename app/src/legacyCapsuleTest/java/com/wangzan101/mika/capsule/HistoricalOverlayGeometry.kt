// Historical presentation fixture only. No overlay host, service, or production entry point.
package com.wangzan101.mika.capsule

import android.view.Gravity
import androidx.compose.ui.unit.IntRect
import com.wangzan101.mika.cap.phone.a11y.OverlayPlacement
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr

internal const val LEGACY_BALL_DP = 56

internal data class ArcFrame(
    val side: DockSide,
    val spots: List<ArcSpot>,
    val from: ArcSpot,
    val reach: Int,
    val cover: ArcSpot,
    val placement: OverlayPlacement,
) {
    companion object {
        /**
         * 把 [ArcLayout.spots] 给的屏幕坐标 [screen] 换成窗口里的:窗口外侧、上边离最外、最上的按钮或胶囊那块 [keep] 各留 [pad](阴影边)。
         * 胶囊中心在 ([cx], [cy]),[keep] 是它让开前那个窗口占的地方(屏幕坐标);[half] 是按钮半径;
         * 标签最多伸到屏幕横坐标 [inner](停右边时是左边那条线,停左边时是右边那条线);[screenWidth] 是屏幕宽(停右边时窗口按离右边的距离摆)。
         */
        fun of(
            screen: List<ArcSpot>, side: DockSide, cx: Int, cy: Int, screenWidth: Int, inner: Int, half: Int, pad: Int, keep: IntRect,
        ): ArcFrame? {
            if (screen.isEmpty()) return null
            val top = minOf(screen.minOf { it.y } - half, keep.top) - pad
            val bottom = keep.bottom - top
            return if (side == DockSide.Right) {
                val outer = maxOf(screen.maxOf { it.x } + half, keep.right) + pad
                ArcFrame(
                    side, screen.map { ArcSpot(outer - it.x, it.y - top) }, ArcSpot(outer - cx, cy - top),
                    reach = outer - inner, cover = ArcSpot(outer - keep.left, bottom),
                    placement = OverlayPlacement(Gravity.TOP or Gravity.RIGHT, screenWidth - outer, top),
                )
            } else {
                val outer = minOf(screen.minOf { it.x } - half, keep.left) - pad
                ArcFrame(
                    side, screen.map { ArcSpot(it.x - outer, it.y - top) }, ArcSpot(cx - outer, cy - top),
                    reach = inner - outer, cover = ArcSpot(keep.right - outer, bottom),
                    placement = OverlayPlacement(Gravity.TOP or Gravity.LEFT, outer, top),
                )
            }
        }
    }
}

object CapsuleCopy {
    val STOP: String get() = tr(R.string.capsule_stop)
    val EXPAND: String get() = tr(R.string.capsule_expand)
    val TALK: String get() = tr(R.string.capsule_talk)
    val SWAP_SIDE: String get() = tr(R.string.capsule_swap_side)
    const val IDLE = "Mika"

    /** 读屏时一颗图标的说法:在做什么、要不要你处理、结果;好几件时的件数已在 [CapsuleView.Shown.text] 里。 */
    fun describe(view: CapsuleView.Shown): String = when {
        view.kind == CapsuleKind.Idle -> IDLE
        view.kind == CapsuleKind.Notice -> tr(R.string.notice_hint_capsule_desc, view.count)
        view.kind.needsYou -> tr(R.string.capsule_desc_needs, view.text)
        view.kind == CapsuleKind.Running -> tr(R.string.capsule_desc_running, view.text)
        view.kind == CapsuleKind.Held || view.kind == CapsuleKind.Cancelled -> tr(R.string.capsule_desc_other, view.text)
        else -> "Mika ${view.text}"
    }
}

internal data class CapsuleWindowVisibility(val capsule: Boolean, val card: Boolean)

internal fun capsuleWindowVisibility(
    expanded: Boolean, cardOut: Boolean, closing: Boolean, arcOpen: Boolean, arcClosing: Boolean = false, launching: Boolean = false,
): CapsuleWindowVisibility =
    CapsuleWindowVisibility(capsule = !launching && (!arcOpen || arcClosing) && (!expanded || !cardOut || closing), card = expanded)
