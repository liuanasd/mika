package com.wangzan101.mika.core.screen.vision

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.screen.uistate.UiTreeNode
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.max
import kotlin.math.min

enum class SomSource(val wire: String) {
    TREE("tree"),
    OCR("ocr"),
    ICON("icon"),
}

/** 端侧图标框检测结果（归一化坐标 0..999）。 */
data class IconBox(
    val bounds: List<Int>,
    val confidence: Float,
    val label: String = "icon",
)

/** 合并去重后的 Set-of-Mark（SoM）可点击元素，坐标均为 0..999 归一化屏幕坐标。 */
data class SomBox(
    val id: Int,
    val label: String,
    val bounds: List<Int>,
    val source: SomSource,
    val confidence: Float = 1f,
    val ref: String? = null,
) {
    val normCenterX: Int get() = ((bounds[0] + bounds[2]) / 2).coerceIn(0, 999)
    val normCenterY: Int get() = ((bounds[1] + bounds[3]) / 2).coerceIn(0, 999)
}

/**
 * 去壳版端侧 Set-of-Mark（SoM）框合并与结构化输出器：
 * - 将「UI 树控件 + 端侧 OCR 文字框 + YOLOv8 图标框」按优先级（TREE > OCR > ICON）进行 IoU/NMS 去重合并；
 * - 识别空 UI 树或仅含 `SurfaceView` / `GLSurfaceView` / `TextureView` 的游戏/自绘界面，配合 OCR + 图标检测注入结构化可点击清单。
 */
object SomAnnotator {
    private val SURFACE_ROLES = setOf("SurfaceView", "GLSurfaceView", "TextureView")
    private val CONTAINER_ROLES = setOf("View", "ViewGroup", "FrameLayout", "LinearLayout", "RelativeLayout")

    fun iou(a: List<Int>, b: List<Int>): Float {
        if (a.size != 4 || b.size != 4) return 0f
        val x1 = max(a[0], b[0])
        val y1 = max(a[1], b[1])
        val x2 = min(a[2], b[2])
        val y2 = min(a[3], b[3])
        val inter = max(0, x2 - x1).toLong() * max(0, y2 - y1).toLong()
        if (inter <= 0L) return 0f
        val areaA = max(0, a[2] - a[0]).toLong() * max(0, a[3] - a[1]).toLong()
        val areaB = max(0, b[2] - b[0]).toLong() * max(0, b[3] - b[1]).toLong()
        val union = areaA + areaB - inter
        return if (union <= 0L) 0f else (inter.toDouble() / union.toDouble()).toFloat()
    }

    private fun validBox(b: List<Int>): Boolean {
        if (b.size != 4) return false
        val w = (b[2] - b[0]).coerceAtLeast(0)
        val h = (b[3] - b[1]).coerceAtLeast(0)
        if (w < 8 || h < 8) return false
        val areaRatio = (w.toDouble() * h.toDouble()) / (999.0 * 999.0)
        return areaRatio <= 0.85
    }

    private data class Candidate(
        val label: String,
        val bounds: List<Int>,
        val source: SomSource,
        val priority: Int,
        val confidence: Float,
        val ref: String? = null,
    )

    /** 合并三路元素并执行 NMS/IoU 去重，按阅读顺序分配 `[1]..[N]` 编号。 */
    fun merge(
        elements: List<UiElement>,
        ocrLines: List<VisibleTextLine>,
        icons: List<IconBox>,
        iouThreshold: Float = 0.45f,
        maxBoxes: Int = 80,
    ): List<SomBox> {
        val raw = mutableListOf<Candidate>()
        for (e in elements) {
            if (!e.clickable && !e.editable && e.name.isBlank()) continue
            if (!validBox(e.bounds)) continue
            val lbl = e.name.trim().ifEmpty { e.role }
            raw += Candidate(lbl, e.bounds, SomSource.TREE, priority = 3, confidence = 1f, ref = e.ref)
        }
        for (line in ocrLines) {
            if (line.text.isBlank() || !validBox(line.bounds)) continue
            raw += Candidate(line.text.trim(), line.bounds, SomSource.OCR, priority = 2, confidence = line.confidence ?: 0.9f)
        }
        for (icon in icons) {
            if (!validBox(icon.bounds)) continue
            raw += Candidate(icon.label.ifBlank { "icon" }, icon.bounds, SomSource.ICON, priority = 1, confidence = icon.confidence)
        }

        val ordered = raw.sortedWith(compareByDescending<Candidate> { it.priority }.thenByDescending { it.confidence })
        val kept = mutableListOf<Candidate>()
        for (cand in ordered) {
            val overlaps = kept.any { existing -> iou(existing.bounds, cand.bounds) >= iouThreshold }
            if (!overlaps) {
                kept += cand
                if (kept.size >= maxBoxes) break
            }
        }

        return kept
            .sortedWith(compareBy<Candidate> { it.bounds[1] / 36 }.thenBy { it.bounds[0] })
            .mapIndexed { idx, c ->
                SomBox(
                    id = idx + 1,
                    label = c.label,
                    bounds = c.bounds,
                    source = c.source,
                    confidence = c.confidence,
                    ref = c.ref,
                )
            }
    }

    /** 结构化文本元素清单，如 `[1] "开始游戏" (500, 720)`，供纯文本/多模态模型直接点击。 */
    fun formatStructuredElements(boxes: List<SomBox>): String =
        boxes.joinToString("\n") { b ->
            val labelText = if (b.source == SomSource.ICON && b.label == "icon") "icon" else "\"${b.label}\""
            "[${b.id}] $labelText (${b.normCenterX}, ${b.normCenterY})"
        }

    fun toJsonArray(boxes: List<SomBox>): JsonArray = buildJsonArray {
        for (b in boxes) {
            add(buildJsonObject {
                put("id", b.id)
                put("label", b.label)
                put("x", b.normCenterX)
                put("y", b.normCenterY)
                put("bounds", buildJsonArray { b.bounds.forEach { add(JsonPrimitive(it)) } })
                put("source", b.source.wire)
                b.ref?.let { put("ref", it) }
            })
        }
    }

    /** 空树或只有自绘表面的树可用 SoM 补读，不影响普通控件树的分类。 */
    fun isSurfaceOrEmptyTree(s: ScreenSnapshot): Boolean =
        !s.protected && (s.elements.isEmpty() || isSurfaceOnlyTree(s))

    /** 只有实际出现自绘表面且没有可读文字或普通可操作节点，才将树判为 Surface。 */
    fun isSurfaceOnlyTree(s: ScreenSnapshot): Boolean {
        if (s.protected || s.elements.any { it.name.isNotBlank() }) return false
        fun isSurface(role: String): Boolean = role.substringAfterLast('.') in SURFACE_ROLES
        var hasSurfaceNode = s.elements.any { isSurface(it.role) }
        var hasMeaningfulLeaf = s.elements.any {
            (it.clickable || it.editable) && !isSurface(it.role) && it.role.substringAfterLast('.') !in CONTAINER_ROLES
        }
        fun scan(node: UiTreeNode) {
            val simpleRole = node.role.substringAfterLast('.')
            val surface = isSurface(simpleRole)
            if (surface) hasSurfaceNode = true
            if (!node.text.isNullOrBlank() || !node.description.isNullOrBlank() || !node.hintText.isNullOrBlank()) {
                hasMeaningfulLeaf = true
            } else if (!surface && simpleRole !in CONTAINER_ROLES && node.clickable) {
                hasMeaningfulLeaf = true
            }
            node.children.forEach(::scan)
        }
        s.windows.forEach { w -> w.nodes.forEach(::scan) }
        return hasSurfaceNode && !hasMeaningfulLeaf
    }
}
