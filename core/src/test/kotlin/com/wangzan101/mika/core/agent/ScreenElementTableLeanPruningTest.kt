package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.TokenEstimate
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenElementTableLeanPruningTest {

    private fun sampleNoisyScreen(): JsonObject {
        val longStaticText = "超长商品描述文案".repeat(45)
        val longEditableDraft = "用户正在编辑的简历正文内容".repeat(25)
        return buildJsonObject {
            put("ok", true)
            putJsonObject("screen") {
                put("snapshotId", "snap-42")
                put("currentApp", "com.hpbr.bosszhipin")
                putJsonArray("elements") {
                    // Decorative empty non-interactive containers (should be pruned in lean mode)
                    repeat(6) { idx ->
                        addJsonObject {
                            put("ref", "@d$idx")
                            put("role", "container")
                            put("name", "")
                            put("clickable", false)
                            put("bounds", "[0,${idx * 10},1080,${idx * 10 + 10}]")
                        }
                    }
                    // Interactive button without label (must be kept!)
                    addJsonObject {
                        put("ref", "@e1")
                        put("role", "button")
                        put("name", "")
                        put("clickable", true)
                        put("bounds", "[900,100,1040,180]")
                    }
                    // Actionable buttons
                    addJsonObject {
                        put("ref", "@e2")
                        put("role", "button")
                        put("name", "立即沟通")
                        put("clickable", true)
                        put("bounds", "[100,2000,980,2120]")
                    }
                    // Long static text (should be clipped to <= 181 chars)
                    addJsonObject {
                        put("ref", "@e3")
                        put("role", "text")
                        put("name", longStaticText)
                        put("clickable", false)
                        put("bounds", "[40,400,1040,1200]")
                    }
                    // Editable field with long text (must NOT be clipped!)
                    addJsonObject {
                        put("ref", "@e4")
                        put("role", "edit")
                        put("name", longEditableDraft)
                        put("clickable", true)
                        put("editable", true)
                        put("bounds", "[40,1300,1040,1600]")
                    }
                }
                // Redundant verbose A11y tree mirror (should be stripped at birth in lean mode)
                putJsonArray("tree") {
                    repeat(12) { idx ->
                        addJsonObject {
                            put("id", "node-$idx")
                            put("cls", "android.widget.LinearLayout")
                            put("text", "冗余无障碍树节点内容 $idx " + "padding ".repeat(8))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun leanModeStripsTreeDropsDecorativeNodesClipsStaticTextAndSavesTokens() {
        val rawObj = sampleNoisyScreen()
        val rawStr = rawObj.toString()
        val legacyPacked = ScreenElementTable.text(rawObj, enabled = true, lean = false)
        val leanPacked = ScreenElementTable.text(rawObj, enabled = true, lean = true)

        // Legacy mode preserves "tree" untouched for backward compatibility with golden tests.
        assertTrue("Legacy mode must keep tree key", legacyPacked.contains("\"tree\""))

        // Lean mode strips redundant "tree", drops empty decorative @d0..@d5, keeps @e1..@e4, packs into elementTables.
        assertFalse("Lean mode must strip duplicate tree", leanPacked.contains("\"tree\""))
        assertTrue("Lean mode must pack into elementTables", leanPacked.contains(ScreenElementTable.KEY))
        assertFalse("Decorative empty nodes should be pruned", leanPacked.contains("@d0"))
        assertTrue("Nameless clickable button must be preserved", leanPacked.contains("@e1"))
        assertTrue("Actionable button must be preserved", leanPacked.contains("立即沟通"))
        assertTrue("Editable draft must not be clipped", leanPacked.contains("用户正在编辑的简历正文内容".repeat(25)))
        assertTrue("Long static text must be clipped with ellipsis", leanPacked.contains("…"))
        assertFalse("Full unclipped static text should not remain", leanPacked.contains("超长商品描述文案".repeat(45)))

        val rawTokens = TokenEstimate.of(rawStr)
        val leanTokens = TokenEstimate.of(leanPacked)
        assertTrue(
            "Expected >= 40% token savings (raw=$rawTokens, lean=$leanTokens)",
            leanTokens <= rawTokens * 0.60,
        )
    }

    @Test
    fun leanModeStripsVerboseTreeChangesFromIncrementalScreenDiffs() {
        val diffObj = buildJsonObject {
            put("ok", true)
            put("changed", false)
            putJsonObject("screen") {
                put("snapshotId", "p26")
                put("base", "p25")
                put("currentApp", "com.hpbr.bosszhipin")
                put("full", false)
                putJsonArray("added") {
                    addJsonObject {
                        put("ref", "@e1000")
                        put("role", "RelativeLayout")
                        put("name", "搜索")
                    }
                }
                putJsonObject("treeChanges") {
                    putJsonArray("updated") {
                        repeat(12) { idx ->
                            addJsonObject {
                                put("path", "w4366/0/0/0/0/0/0/0/0/0/0/1/0/0/0/0/$idx")
                                putJsonObject("node") {
                                    put("role", "TextView")
                                    put("ref", "@e100$idx")
                                    put("clickable", true)
                                }
                            }
                        }
                    }
                }
            }
        }
        val legacy = ScreenElementTable.text(diffObj, enabled = true, lean = false)
        val lean = ScreenElementTable.text(diffObj, enabled = true, lean = true)

        assertTrue(legacy.contains("\"treeChanges\""))
        assertFalse("Lean mode must strip treeChanges on incremental diffs", lean.contains("\"treeChanges\""))
        assertTrue("Structured added elements must stay intact", lean.contains("@e1000"))
        assertTrue("Expected >50% token drop on incremental diff", TokenEstimate.of(lean) < TokenEstimate.of(legacy) * 0.5)
    }
}
