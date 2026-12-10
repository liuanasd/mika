package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.screen.uistate.ModelSnapshot
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StrictActionPolicyTest {
    private val policy = StrictActionPolicy(1, listOf("Example action"))
    private val element = UiElement("@e1", "button", "Example action", 1, 1, listOf(0,0,2,2), "org.example:id/action",
        true, false, false, className="android.widget.Button")
    private val port = ScreenSnapshot("port-snapshot", "org.example", listOf(element), 3, 3)
    private val frame = ModelSnapshot("p1",port,listOf(element), mapOf("@e1" to "@e4"))
    private fun permit(frame:ModelSnapshot=this.frame) = policy.permit(frame, "@e1","p1")
    private fun use(p: StrictTapPermit, text:String?="Example action", desc:String?=null, pkg:String="org.example",
                    ref:String="@e4", snap:String="port-snapshot", resource:String?=element.resourceId,
                    cls:String?=element.className, clickable:Boolean=true, wnd:Boolean=true, matches:Int=1) =
        p.consumeFor(policy,pkg,ref,snap,text,desc,resource,cls,clickable,wnd,matches)
    private fun args(vararg pairs:Pair<String,String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })

    @Test fun invalidVersionOrOlderClientCannotActivateStrictPolicy() {
        assertThrows(IllegalArgumentException::class.java) { policy.validate(80) }
        assertThrows(IllegalArgumentException::class.java) { policy.copy(version=2).validate(81) }
        assertThrows(IllegalArgumentException::class.java) { policy.copy(allowedTapLabels=listOf("A","A")).validate(81) }
        assertThrows(IllegalArgumentException::class.java) { policy.copy(allowedTapLabels=listOf("A\u202eB")).validate(81) }
        policy.validate(81)
    }
    private fun contract() = CloudWorkflow("test_workflow",1,81,"Read only",CloudScope(setOf("org.example"),3,90,3),
        CloudPreconditions("org.example"), CloudCompletion(listOf(CloudCheckpoint("ok","org.example:id/status")),
            CloudPostconditions("org.example"),CloudEvidence(setOf("ok"))), CloudErrors(),strictActionPolicy=policy)

    @Test fun dispatcherGuardStopsUntrustedToolBeforeExecutionAndPreservesPackageGate() = kotlinx.coroutines.test.runTest {
        val f = contract()
        val guard = CloudRunGuard(WorkflowVerifier(f), { port }, {}, switchModel = {})
        val denied = com.wangzan101.mika.core.model.Part.ToolCall("a", "phone_type_text", "{}")
        assertTrue(guard.beforeAction(denied, args(), {}) is CloudRunGuard.Step.Halt)
        assertEquals("CLOUD_ACTION_POLICY_DENIED",guard.errorCode)
        val tap = com.wangzan101.mika.core.model.Part.ToolCall("b", "phone_tap", "{}")
        assertTrue(guard.beforeAction(tap,args("x" to "50","y" to "50"), {}) is CloudRunGuard.Step.Halt)
        val freshGuard = CloudRunGuard(WorkflowVerifier(f), { port }, {}, switchModel = {})
        val launch = com.wangzan101.mika.core.model.Part.ToolCall("c", "phone_launch_app", "{}")
        assertTrue(freshGuard.beforeAction(launch,args("package" to "org.other"), {}) is CloudRunGuard.Step.Halt)
        assertEquals("CLOUD_PACKAGE_NOT_ALLOWED",freshGuard.errorCode)
    }

    @Test fun noTextEntrySharingGesturesOrImagesArePermitted() {
        for (tool in listOf("phone_type_text","phone_press_key","phone_swipe","phone_screenshot",
            "phone_open_link","phone_back","phone_scroll","phone_share_image","do_steps","unknown")) assertFalse(tool,policy.permitsTool(tool))
        for (tool in listOf("phone_observe","phone_tap","phone_launch_app")) assertTrue(policy.permitsTool(tool))
    }
    @Test fun onlyExplicitRefAndSnapshotNoAlternateTargetOrDoubleClick() {
        assertTrue(policy.permitsTapShape(args("ref" to "@e1","snapshotId" to "p1")))
        for (extra in listOf("x","y","somId","clicks","target","role")) assertFalse(policy.permitsTapShape(args("ref" to "@e1","snapshotId" to "p1",extra to "1")))
        assertFalse(policy.permitsTapShape(args("ref" to "@e1")))
    }
    @Test fun rejectStaleSnapshotRefAndAmbiguousOrHiddenTargets() {
        assertNull(policy.permit(frame,"@e2","p1")); assertNull(policy.permit(frame,"@e1","p0"))
        assertNull(permit(frame.copy(elements=listOf(element,element.copy(ref="@e2")))))
        assertNull(permit(frame.copy(elements=listOf(element.copy(secret=true)))))
        assertNull(permit(frame.copy(elements=listOf(element.copy(editable=true)))))
        assertNull(permit(frame.copy(elements=listOf(element.copy(name="Other action")))))
        assertNull(permit(frame.copy(port=port.copy(protected=true))))
        assertNull(permit(frame.copy(port=port.copy(changedDuringRead=true))))
    }
    @Test fun staleNodeOrConflictingDescriptionNeverAuthorisesAndPermitIsBurned() {
        assertFalse(use(permit()!!,text="Other action"))
        assertFalse(use(permit()!!,desc="Different action"))
        assertFalse(use(permit()!!,pkg="org.other"))
        assertFalse(use(permit()!!,ref="@e1"))
        assertFalse(use(permit()!!,snap="old"))
        assertFalse(use(permit()!!,resource="org.example:id/reused"))
        assertFalse(use(permit()!!,cls="android.widget.EditText"))
        assertFalse(use(permit()!!,clickable=false))
        assertFalse(use(permit()!!,matches=2))
        val token=permit()!!; assertFalse(use(token,wnd=false)); assertFalse(use(token))
    }
    @Test fun oneExactActionOncePerAssignmentAndNoCrossAssignmentReuse() {
        val p=permit()!!; assertTrue(use(p)); assertFalse(use(p))
        assertFalse(use(permit()!!))
        val clone=policy.copy(); val t=clone.permit(frame,"@e1","p1")!!
        assertFalse(use(t))
        val wire=CloudWorkflow.wire.encodeToString(StrictActionPolicy.serializer(),policy)
        assertFalse(wire.contains("spent"))
    }
    @Test fun missingPolicyIsLegacyButStrictContractCannotBeStrippedByV80() {
        val f=CloudWorkflow("test_workflow",1,80,"Read only",CloudScope(setOf("org.example"),3,90,3),
            CloudPreconditions("org.example"), CloudCompletion(listOf(CloudCheckpoint("ok","org.example:id/status")),
                CloudPostconditions("org.example"),CloudEvidence(setOf("ok"))), CloudErrors())
        val wire=CloudWorkflow.wire
        val s=wire.encodeToString(CloudWorkflow.serializer(),f)
        assertNull(wire.decodeFromString(CloudWorkflow.serializer(),s).strictActionPolicy)
        f.validate(80)
        assertThrows(IllegalArgumentException::class.java) { f.copy(strictActionPolicy=policy).validate(81) }
        assertThrows(IllegalArgumentException::class.java) { f.copy(minClient=81,strictActionPolicy=policy).validate(80) }
        f.copy(minClient=81,strictActionPolicy=policy).validate(81)
    }
}
