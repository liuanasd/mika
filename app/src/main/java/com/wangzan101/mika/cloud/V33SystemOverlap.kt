package com.wangzan101.mika.cloud

/** TYPE_SYSTEM is a mixed bucket (including application overlays). No raw owner
 * metadata leaves V33VisualWindow. A touch region alone is never pixel proof. */
internal object V33SystemOverlap {
    enum class Layer { BELOW, SAME, ABOVE }
    enum class Owner { UNREAD, UNKNOWN, OTHER, SELF_UNBOUND, SELF_BANNER }
    enum class Touch { EMPTY, DISJOINT, INTERSECTS }
    enum class Decision { REFUSE, BEHIND_TARGET, MASK_BANNER, CROP_STATUS }
    enum class Edge { TOP, BOTTOM, SIDE, INTERIOR, OUTSIDE }
    enum class Span { FULL, PARTIAL }
    enum class Depth { THIN, MEDIUM, LARGE, INVALID }
    enum class Trust { UNCHECKED, OTHER, NON_SYSTEM, SIGNATURE, NO_PERMISSION, UNKNOWN, VERIFIED }
    enum class BarRole { UNKNOWN, STATUS, OTHER, UNNAMED }
    data class Shape(val edge:Edge, val span:Span, val depth:Depth)

    /** Independent of OEM, screen resolution and absolute pixel distances. */
    fun shape(width:Int,height:Int,left:Int,top:Int,right:Int,bottom:Int,density:Float):Shape {
        if (width<=0 || height<=0 || left<0 || top<0 || right>width || bottom>height ||
            left>=right || top>=bottom || !density.isFinite() || density<=0f)
            return Shape(Edge.OUTSIDE,Span.PARTIAL,Depth.INVALID)
        val edge=when {
            top==0 -> Edge.TOP
            bottom==height -> Edge.BOTTOM
            left==0 || right==width -> Edge.SIDE
            else -> Edge.INTERIOR
        }
        val span=if(left==0 && right==width) Span.FULL else Span.PARTIAL
        val depth=when {
            bottom-top <= minOf(height/12,width/6,(72*density).toInt()) -> Depth.THIN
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

    fun decide(
        exactWindow: Boolean, targetExclusive: Boolean, passive: Boolean, layer: Layer,
        touch: Touch, targetCoversOverlap: Boolean, owner: Owner, trustedStatus: Boolean = false,
    ): Decision {
        if (!exactWindow || !targetExclusive || !passive || touch == Touch.EMPTY) return Decision.REFUSE
        return when {
            layer == Layer.BELOW && targetCoversOverlap -> Decision.BEHIND_TARGET
            layer == Layer.ABOVE && owner == Owner.SELF_BANNER -> Decision.MASK_BANNER
            layer == Layer.ABOVE && owner == Owner.OTHER && trustedStatus && touch == Touch.INTERSECTS ->
                Decision.CROP_STATUS
            else -> Decision.REFUSE
        }
    }
}
