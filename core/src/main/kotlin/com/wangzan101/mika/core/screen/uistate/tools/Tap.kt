package com.wangzan101.mika.core.screen.uistate.tools

import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenFamily
import com.wangzan101.mika.core.safety.gate.GateTarget
import com.wangzan101.mika.core.prompt.Feedback
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.TapBlacklist
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.COORD
import com.wangzan101.mika.core.tool.LOCATED_REF
import com.wangzan101.mika.core.tool.REF
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.SNAP
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.argStr
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.refExpired
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.screen.uistate.toPx
import com.wangzan101.mika.core.screen.uistate.validScreenOrFail
import com.wangzan101.mika.core.screen.uistate.DESCRIBED_ELEMENT
import com.wangzan101.mika.core.screen.uistate.DESCRIBED_ROLE
import com.wangzan101.mika.core.screen.vision.LOCATE_SCREEN_CHANGE
import com.wangzan101.mika.core.screen.vision.hamming
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.wangzan101.mika.core.screen.uistate.action
import com.wangzan101.mika.core.screen.uistate.described
import com.wangzan101.mika.core.screen.uistate.lastOrSnapshot
import com.wangzan101.mika.core.screen.uistate.lastSnapshot
import com.wangzan101.mika.core.screen.uistate.located
import com.wangzan101.mika.core.screen.uistate.locatedInfo
import com.wangzan101.mika.core.screen.uistate.screen
import com.wangzan101.mika.core.screen.uistate.session
import com.wangzan101.mika.core.screen.uistate.withSoftPortTap
import com.wangzan101.mika.core.screen.uistate.withPortRef
import com.wangzan101.mika.core.screen.uistate.actionRef

internal class Tap(f: ScreenFamily) : ScreenTool(f, "tap") {
    override val verb = Verb.Tap
    override val batchable = true
    override val routable = f.routable
    override val label = "点击"
    override val risk = Risk.External
    override val gateTarget = GateTarget.Tap
    override val showsScreenAfter = true
    override val reportsEffect = true
    override val logged = true
    override val def by lazy { ToolDef(name,
        describe(),
        mapOf(
            "ref" to str(REF), "snapshotId" to str(SNAP),
            "somId" to int("SoM box number (1..N) from somElements.", 1, 500),
            "x" to int(COORD, 0, 999), "y" to int(COORD, 0, 999),
            "target" to str("Short label of what is being tapped (coordinate taps)."),
            DESCRIBED_ELEMENT to str(DESCRIBE_TAP), DESCRIBED_ROLE to str(DESCRIBE_ROLE),
            "clicks" to int("1 taps once (default), 2 double-taps.", 1, 2),
        )) }

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val phone = name == "phone_tap"
        // Ref and coordinates can point at different controls. Reject the ambiguity;
        // never turn an expired ref into a coordinate click.
        val input = if (phone) Args(a.tool, JsonObject(a.o.mapValues { (key, value) ->
            if (key !in setOf("ref", "snapshotId") || value !is JsonPrimitive || !value.isString) value
            else if (key == "snapshotId" && value.content.isBlank()) kotlinx.serialization.json.JsonNull
            else JsonPrimitive(value.content.trim())
        })) else a
        val somId = input.int("somId", 1, 500)
        val x = input.coord("x"); val y = input.coord("y")
        val clicks = input.int("clicks", 1, 2) ?: 1
        val target = input.str("target", max = 80)
        // The execution entrance resolves descriptions; do not guess when that didn't happen.
        if (input.str(DESCRIBED_ELEMENT) != null) throw ArgError(DESCRIBED_ELEMENT, "could not be resolved to an element here; use ref+snapshotId")
        if (phone && input.str("ref") != null && (somId != null || x != null || y != null)) {
            throw ArgError("ref", "conflicts with somId or x/y; send exactly one target")
        }
        val ref = ctx.actionRef(input, located = true)
        if (ref != null) {
            if (somId != null || x != null || y != null) throw ArgError("x", "give ref+snapshotId, somId, or x+y, not both")
        } else if (somId != null) {
            if (x != null || y != null) throw ArgError("x", "give either somId or x+y, not both")
        } else {
            if (!phone && ctx.described && target == null) throw ArgError("target", "required for a coordinate tap after ${family.tool("describe")}: say what you are tapping")
            if (x == null) throw ArgError("x", "required with y when no ref or somId is given")
            if (y == null) throw ArgError("y", "required with x when no ref or somId is given")
            if (phone && ctx.described && target == null) throw ArgError("target", "required for a coordinate tap after ${family.tool("describe")}: say what you are tapping")
        }
        val twice = clicks == 2
        if (somId != null) {
            val box = ctx.session.lastSomBoxes.firstOrNull { it.id == somId }
                ?: return fail("som_id_not_found", "SoM ID $somId was not found in the latest observation; call observe again.")
            val (s, screenErr) = ctx.validScreenOrFail()
            if (screenErr != null) return screenErr
            return guardedCoordinateTap(
                ctx, box.normCenterX, box.normCenterY,
                toPx(box.normCenterX, s!!.width), toPx(box.normCenterY, s.height),
                twice,
                extraFields = mapOf("somId" to JsonPrimitive(somId), "target" to JsonPrimitive(box.label)),
            )
        }
        if (ref != null) {
            // A cloud Settings navigation can never be relocated, softened to coordinates, or replayed.
            if (phone && (ctx.lastSnapshot?.trustedSettingsFrame != null || ctx.lastSnapshot?.scopedNativeFrame == true)) {
                val snap = ctx.lastSnapshot ?: return refExpired(Feedback["ref_expired"], "settings_frame_stale")
                if (input.o.keys != setOf("ref", "snapshotId") || snap.snapshotId != ref.second ||
                    snap.elements.singleOrNull { it.ref == ref.first }?.semanticNavigation != true)
                    return refExpired(Feedback["ref_expired"], "settings_frame_stale")
                return ctx.withPortRef(ref) { r ->
                    val targetRef = requireNotNull(r)
                    ctx.action(ctx.screen.tapRef(targetRef.first, targetRef.second))
                }
            }
            if (LOCATED_REF.matches(ref.first)) return tapLocated(ref.first, ref.second, twice, ctx)
            if (input.str("snapshotId") == null) return ctx.withPortRef(ref) { r ->
                val (portRef, portSnapshot) = requireNotNull(r)
                ctx.action(if (twice) ctx.screen.doubleTapRef(portRef, portSnapshot) else ctx.screen.tapRef(portRef, portSnapshot))
            }
            return ctx.withSoftPortTap(
                ref = ref,
                fallbackTap = { nx, ny, w, h, label ->
                    guardedCoordinateTap(
                        ctx, nx, ny, toPx(nx, w), toPx(ny, h), twice,
                        extraFields = if (label.isNotBlank()) mapOf("target" to JsonPrimitive(label)) else emptyMap(),
                    )
                },
            ) { r ->
                ctx.action(if (twice) ctx.screen.doubleTapRef(r.first, r.second) else ctx.screen.tapRef(r.first, r.second))
            }
        }
        val (s, screenErr) = ctx.validScreenOrFail()
        if (screenErr != null) return screenErr
        val normX = x!!.coerceIn(0, 999)
        val normY = y!!.coerceIn(0, 999)
        return guardedCoordinateTap(ctx, normX, normY, toPx(x, s!!.width), toPx(y, s.height), twice)
    }

    private suspend fun guardedCoordinateTap(
        ctx: ToolContext,
        normX: Int,
        normY: Int,
        pxX: Int,
        pxY: Int,
        twice: Boolean,
        extraFields: Map<String, JsonPrimitive> = emptyMap(),
    ): ToolExecution {
        val screenKey = TapBlacklist.screenKeyOf(ctx.lastSnapshot)
        ctx.session.tapBlacklist.blockedReason(screenKey, normX, normY)?.let { reason ->
            return fail("tap_blacklisted", reason)
        }
        val rawResult = tapAt(ctx, pxX, pxY, twice)
        val exec = ctx.action(rawResult)
        val advice = if (rawResult is ActionResult.Ok) {
            ctx.session.tapBlacklist.recordOutcome(
                screenKey = screenKey,
                normX = normX,
                normY = normY,
                changed = rawResult.changed,
                appSwitched = rawResult.appSwitched,
                switchedByTarget = rawResult.switchedByTarget,
            )
        } else null
        val mergedExtra = buildMap {
            putAll(extraFields)
            if (advice?.blacklisted == true) put("tapBlacklisted", JsonPrimitive(true))
            val existingHint = (exec.content["hint"] as? JsonPrimitive)?.content
            val combinedHint = listOfNotNull(existingHint, advice?.correctiveHint)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            if (combinedHint.isNotBlank()) put("hint", JsonPrimitive(combinedHint))
        }
        return if (mergedExtra.isEmpty()) exec else ToolExecution(JsonObject(exec.content + mergedExtra), changed = exec.changed)
    }

    private suspend fun tapAt(ctx: ToolContext, x: Int, y: Int, twice: Boolean) =
        if (twice) ctx.screen.doubleTapXY(x, y) else ctx.screen.tapXY(x, y)

    /** 点 find_visually 找到的点:先重新截图,和找到时的画面差太多(或截不到)就不点。 */
    private suspend fun tapLocated(ref: String, snapshotId: String, twice: Boolean, ctx: ToolContext): ToolExecution {
        val (normPt, _) = ctx.located.get(ref, snapshotId) ?: return refExpired(Feedback["located_stale"], "located_stale")
        val (x, y) = locatedPixel(ctx, ref, snapshotId) ?: return refExpired(Feedback["located_stale"], "located_stale")
        val info = ctx.locatedInfo[ref]
        val target = info?.target
        val extra = buildMap {
            target?.let { put("located", JsonPrimitive(it)) }
            if (info?.unverified == true) put("unverifiedPoint", JsonPrimitive(true))
        }
        val result = guardedCoordinateTap(ctx, normPt.x, normPt.y, x, y, twice, extra)
        if (target == null || result.content["ok"] != JsonPrimitive(true)) return result
        val hint = listOfNotNull(Feedback["located.unverified"].takeIf { info.unverified }, (result.content["hint"] as? JsonPrimitive)?.content)
            .filter { it.isNotBlank() }
        val finalExtra = buildMap {
            if (hint.isNotEmpty()) put("hint", JsonPrimitive(hint.joinToString(" ")))
        }
        return if (finalExtra.isEmpty()) result else ToolExecution(JsonObject(result.content + finalExtra), changed = result.changed)
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext): String =
        refTarget(o, r, ctx.lastSnapshot) ?: o.argStr("target") ?: "${o["x"]},${o["y"]}"
}

/**
 * find_visually 找到的点([ref] 是 @vN)此刻的像素位置:先重新截图,和找到时的画面差太多(或截不到)为 null,不往那里点。
 * 换算像素按此刻的一屏(读不到再退回最近一次)。
 */
internal suspend fun locatedPixel(ctx: ToolContext, ref: String, snapshotId: String): Pair<Int, Int>? {
    val (p, hash) = ctx.located.get(ref, snapshotId) ?: return null
    val screen = ctx.screen
    val png = if (screen.isProtected()) null else screen.screenshotPng()
    if (png == null || hamming(ctx.config.vision!!.ops.aHash(png), hash) > LOCATE_SCREEN_CHANGE) return null
    val s = ctx.session.peek() ?: ctx.lastOrSnapshot()
    return toPx(p.x, s.width) to toPx(p.y, s.height)
}

/** 按编号操作时动作清单里写的对象:看图找到的点写它找的是什么,其余写元素的名字,都没有写编号。 */
internal fun refTarget(o: JsonObject, r: ToolExecution, last: ScreenSnapshot?): String? = o.argStr("ref")?.let { ref ->
    (r.content["located"] as? JsonPrimitive)?.content
        ?: last?.elements?.firstOrNull { it.ref == ref }?.name?.takeIf(String::isNotBlank) ?: ref
}

internal const val DESCRIBE_TAP = "Instead of ref+snapshotId: the element's visible text or accessible name, as shown on the screen. It must match exactly one element on the screen right now."
internal const val DESCRIBE_ROLE = "Optional with element: the element's role as shown in the element list (e.g. button, link, textbox), to tell same-named elements apart."
