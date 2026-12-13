package com.wangzan101.mika.cloud

/** TYPE_SYSTEM is a mixed bucket (including application overlays). No raw owner
 * metadata leaves V33VisualWindow. A touch region alone is never pixel proof. */
internal object V33SystemOverlap {
    enum class Layer { BELOW, SAME, ABOVE }
    enum class Owner { UNREAD, UNKNOWN, OTHER, SELF_UNBOUND, SELF_BANNER }
    enum class Touch { EMPTY, DISJOINT, INTERSECTS }
    enum class Decision { REFUSE, BEHIND_TARGET, MASK_BANNER, CROP_STATUS, CROP_GESTURE }
    enum class Edge { TOP, BOTTOM, LEFT, RIGHT, INTERIOR, OUTSIDE }
    enum class Span { FULL, PARTIAL }
    enum class Depth { THIN, MEDIUM, LARGE, INVALID }
    enum class Trust { UNCHECKED, OTHER, NON_SYSTEM, SIGNATURE, NO_PERMISSION, UNKNOWN, VERIFIED }
    enum class BarRole { UNKNOWN, STATUS, OTHER, UNNAMED, NAVIGATION, GESTURE_LEFT, GESTURE_RIGHT, GESTURE_BOTTOM }
    data class Shape(val edge:Edge, val span:Span, val depth:Depth)

    const val SYSTEM_UI="com.android.systemui"
    const val GESTURE_UI="com.vivo.upslide"

    // Called only after package / platform signature / authority verification.
    // Window titles are compared exactly, not retained, forwarded or used as actions.
    fun role(owner:String, title:CharSequence?):BarRole = when(owner) {
        SYSTEM_UI -> when {
            title.isNullOrEmpty() -> BarRole.UNNAMED
            title.contentEquals("StatusBar") -> BarRole.STATUS
            title.contentEquals("NavigationBar") || title.contentEquals("NavigationBar0") -> BarRole.NAVIGATION
            else -> BarRole.OTHER
        }
        GESTURE_UI -> when {
            title.contentEquals("SideSlideGestureBar-Left") -> BarRole.GESTURE_LEFT
            title.contentEquals("SideSlideGestureBar-Right") -> BarRole.GESTURE_RIGHT
            title.contentEquals("SideSlideGestureBar-Bottom") -> BarRole.GESTURE_BOTTOM
            else -> BarRole.OTHER
        }
        else -> BarRole.OTHER
    }

    /** Independent of OEM, screen resolution and absolute pixel distances. */
    fun shape(width:Int,height:Int,left:Int,top:Int,right:Int,bottom:Int,density:Float):Shape {
        if (width<=0 || height<=0 || left<0 || top<0 || right>width || bottom>height ||
            left>=right || top>=bottom || !density.isFinite() || density<=0f)
            return Shape(Edge.OUTSIDE,Span.PARTIAL,Depth.INVALID)
        // A side strip can span the full display or omit only the bounded
        // top/bottom system-bar corners. A partial-height handle cannot qualify.
        val corner=minOf(height/12,width/6,(72*density).toInt())
        if ((left==0 || right==width) && right-left<width && bottom-top>height/2) {
            val side=if(left==0) Edge.LEFT else Edge.RIGHT
            val extent=if(top<=corner && height-bottom<=corner) Span.FULL else Span.PARTIAL
            val thickness=if(right-left<=minOf(width/12,height/12,(40*density).toInt())) Depth.THIN else Depth.LARGE
            return Shape(side,extent,thickness)
        }
        val edge=when {
            top==0 -> Edge.TOP
            bottom==height -> Edge.BOTTOM
            else -> Edge.INTERIOR
        }
        val span=if(left==0 && right==width) Span.FULL else Span.PARTIAL
        val depth=when {
            bottom-top <= corner -> Depth.THIN
            bottom-top <= height/4 -> Depth.MEDIUM
            else -> Depth.LARGE
        }
        return Shape(edge,span,depth)
    }

    // Mandatory top-gesture insets may extend just below the visible status strip.
    // They cannot establish a bar without an independent OS status height.
    fun statusBand(height:Int, mandatoryTop:Int):Int =
        if (height>0 && mandatoryTop>=height && mandatoryTop.toLong()*4<=height.toLong()*5)
            mandatoryTop else height.coerceAtLeast(0)

    fun trustedStatus(trust:Trust, role:BarRole, shape:Shape, visibleRoot:Boolean,
                      exactPlatformHeight:Boolean):Boolean =
        trust==Trust.VERIFIED && visibleRoot && shape.edge==Edge.TOP && shape.span==Span.FULL &&
            shape.depth==Depth.THIN && (role==BarRole.STATUS || role==BarRole.UNNAMED && exactPlatformHeight)

    fun trustedGesture(trust:Trust, role:BarRole, shape:Shape, visibleRoot:Boolean):Boolean =
        trust==Trust.VERIFIED && visibleRoot && shape.span==Span.FULL && shape.depth==Depth.THIN &&
            when(shape.edge) {
                Edge.LEFT -> role==BarRole.GESTURE_LEFT || role==BarRole.NAVIGATION
                Edge.RIGHT -> role==BarRole.GESTURE_RIGHT || role==BarRole.NAVIGATION
                Edge.BOTTOM -> role==BarRole.GESTURE_BOTTOM || role==BarRole.NAVIGATION
                else -> false
            }

    fun decide(
        exactWindow: Boolean, targetExclusive: Boolean, passive: Boolean, layer: Layer,
        touch: Touch, targetCoversOverlap: Boolean, owner: Owner, trustedStatus: Boolean = false,
        trustedGesture: Boolean = false,
    ): Decision {
        if (!exactWindow || !targetExclusive || !passive || touch == Touch.EMPTY) return Decision.REFUSE
        return when {
            layer == Layer.BELOW && targetCoversOverlap -> Decision.BEHIND_TARGET
            layer == Layer.ABOVE && owner == Owner.SELF_BANNER -> Decision.MASK_BANNER
            layer == Layer.ABOVE && owner == Owner.OTHER && trustedStatus && touch == Touch.INTERSECTS ->
                Decision.CROP_STATUS
            layer == Layer.ABOVE && owner == Owner.OTHER && trustedGesture && touch == Touch.INTERSECTS ->
                Decision.CROP_GESTURE
            else -> Decision.REFUSE
        }
    }
}
