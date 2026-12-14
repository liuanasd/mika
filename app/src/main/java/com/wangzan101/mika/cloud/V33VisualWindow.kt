package com.wangzan101.mika.cloud

import android.app.KeyguardManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cloud.V33DevPerception.Root
import com.wangzan101.mika.cloud.V33SystemOverlap.BarRole
import com.wangzan101.mika.cloud.V33SystemOverlap.Edge
import com.wangzan101.mika.cloud.V33SystemOverlap.Strip
import com.wangzan101.mika.cloud.V33SystemOverlap.Trust
import com.wangzan101.mika.cloud.V33SystemOverlap.Decision
import com.wangzan101.mika.cloud.V33SystemOverlap.Layer
import com.wangzan101.mika.cloud.V33SystemOverlap.Owner
import com.wangzan101.mika.cloud.V33SystemOverlap.Touch
import com.wangzan101.mika.cap.phone.a11y.ControlBorderWindow
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.cap.phone.a11y.OverlayExclusion
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.VisualWindowEvents
import com.wangzan101.mika.settings.SafetyPreferences

/** Closed local codes. Never include names, packages, bounds, model data or exception text. */
internal enum class CaptureDetail {
    POWER_UNAVAILABLE, KEYGUARD_UNAVAILABLE, SCREEN_LOCKED,
    NO_APP, NO_ACTIVE_APP, MULTIPLE_ACTIVE_APPS, INACTIVE_EXTRA_EMPTY, INACTIVE_EXTRA_OVERLAP,
    INACTIVE_EXTRA_DISJOINT, IME_PRESENT, NO_ROOT, NO_OWNER, NO_DISPLAY, NO_WINDOW_MANAGER,
    EMPTY_APP_BOUNDS, EMPTY_ROOT_BOUNDS, APP_OFF_DISPLAY, INSET_EMPTY, ROOT_DISJOINT, CROP_DISJOINT,
    INVALID_AREA, EMPTY_SYSTEM_BOUNDS, EMPTY_OVERLAY_BOUNDS, EMPTY_OTHER_BOUNDS,
    SYSTEM_OVERLAP, NON_OVERLAY_OVERLAP, OVERLAY_ROOT_UNKNOWN, FOREIGN_OVERLAY, FOCUSED_OVERLAY, ACTIVE_OVERLAY,
    TREE_LIMIT, FOREIGN_NODE, MISSING_CHILD, NO_PUBLIC_ANCHOR,
    LEGACY_NO_CONTROL_PROOF, INVALID_PROJECTION_SIZE, UNIFORM_BITMAP, OCR_INPUT_LIMIT, OCR_OUTPUT_LIMIT,
    BUFFER_UNSUPPORTED, BUFFER_SHAPE, BUFFER_CROP, BUFFER_LIMIT, BUFFER_COPY, CALLBACK_FAILURE,
    ACCESS_DENIED, CAPTURE_FAILURE, NATIVE_UNSUPPORTED, NATIVE_RATE_LIMIT, NATIVE_FAILURE, CALLBACK_TIMEOUT,
    NO_RECOGNITION, NO_ALLOWED_LINES,
    GENERATION_CHANGED, DISPLAY_EPOCH_CHANGED, SERVICE_CHANGED, LEASE_CHANGED, IDENTITY_CHANGED,
    CONNECTION_CHANGED, POLICY_CHANGED, TARGET_CHANGED, OWNER_CHANGED, CALLBACK_EXPIRED, FRAME_MISMATCH, VISUAL_GEOMETRY_CHANGED, VISUAL_LAYER_CHANGED, VISUAL_TREE_CHANGED,
    // A protected surface that is neither credential (S1) nor financial (S2); the engine may leave it with BACK.
    PRIVATE_SOFT,
}

/** Metadata only. Never traverses other applications or stores the text of a private node. */
@Suppress("DEPRECATION")
internal object V33VisualWindow {
    class Refusal(val code:String, val detail:CaptureDetail?=null) : Exception(code)
    class PublicControl(val label:String,val rect:Rect)
    data class LayerProof(val id:Int, val appLayer:Int, val layer:Int, val bounds:Rect, val decision:Decision,
                          val barBottom:Int?, val edge:Edge, val role:BarRole, val candidate:Strip?)
    private fun stableEvent(check: VisualWindowEvents.Check) =
        check == VisualWindowEvents.Check.CLEAN || check == VisualWindowEvents.Check.MASKED_CHROME

    class Bound(
        val service:ScreenAccessibility, val pkg:String, val version:Long, val id:Int,
        val display:Rect, val win:Rect, val area:Rect, val masks:List<Rect>,
        val controls:List<PublicControl>, val generation:Long, val epoch:Pair<Boolean,Long>,
        val stamp:Int, val identity:Any?, val policyRevision:Long, val connection:Any, val knownPublicPage:Boolean,
        val layerProofs:List<LayerProof>, val requestedCrop:Rect?, val ownMasks:Map<Int,Rect>,
        val croppedIsland:Set<Int>, val edgeBars:Set<Int>, val foregroundBits:Int,
        val border:VisualWindowEvents.Border?,
    ) {
        fun same(other:Bound,checkGeneration:Boolean=true) =
            compare(other,checkGeneration)==null

        fun compare(other:Bound,checkGeneration:Boolean=true):CaptureDetail? = when {
            service !== other.service || pkg != other.pkg || version != other.version || id != other.id ->
                CaptureDetail.TARGET_CHANGED
            display != other.display || win != other.win || area != other.area || requestedCrop != other.requestedCrop ->
                CaptureDetail.VISUAL_GEOMETRY_CHANGED
            foregroundBits!=other.foregroundBits -> CaptureDetail.TARGET_CHANGED
            masks != other.masks || layerProofs != other.layerProofs || ownMasks != other.ownMasks ||
                croppedIsland!=other.croppedIsland || edgeBars!=other.edgeBars || border!=other.border ->
                CaptureDetail.VISUAL_LAYER_CHANGED
            stamp != other.stamp || knownPublicPage != other.knownPublicPage -> CaptureDetail.VISUAL_TREE_CHANGED
            epoch != other.epoch -> CaptureDetail.DISPLAY_EPOCH_CHANGED
            identity !== other.identity -> CaptureDetail.IDENTITY_CHANGED
            connection !== other.connection -> CaptureDetail.CONNECTION_CHANGED
            policyRevision != other.policyRevision -> CaptureDetail.POLICY_CHANGED
            checkGeneration && !stableEvent(ScreenAccessibility.visualWindowChange(generation,other.generation,
                ownMasks.keys+croppedIsland, croppedBars(layerProofs)+edgeBars, id, box(area), border=border)) -> CaptureDetail.GENERATION_CHANGED
            else -> null
        }
    }
    private fun box(r:Rect)=VisualWindowEvents.Box(r.left,r.top,r.right,r.bottom)

    private fun croppedBars(proofs:List<LayerProof>) = proofs.asSequence()
        .filter { it.decision==Decision.CROP_STATUS || it.decision==Decision.CROP_GESTURE }
        .map { it.id }.toSet()

    private fun refuse(s:String, detail:CaptureDetail?=null):Nothing = throw Refusal(s, detail)
    private fun changed(detail:CaptureDetail):Nothing = throw Refusal("WINDOW_CHANGED",detail)
    private fun uncertain(detail:CaptureDetail):Nothing = throw Refusal("CAPTURE_UNCERTAIN", detail)

    // Inspect only the geometry of extra app windows, never their roots. Classification
    // does not grant capture: ambiguous, empty and disjoint multi-app states still fail.
    private fun singleApp(apps:List<AccessibilityWindowInfo>):AccessibilityWindowInfo {
        if(apps.isEmpty()) uncertain(CaptureDetail.NO_APP)
        val active=apps.filter { it.isActive || it.isFocused }
        if(active.isEmpty()) uncertain(CaptureDetail.NO_ACTIVE_APP)
        val target=active.singleOrNull() ?: uncertain(CaptureDetail.MULTIPLE_ACTIVE_APPS)
        if(apps.size==1) return target
        val bounds=Rect().also(target::getBoundsInScreen)
        if(bounds.isEmpty) uncertain(CaptureDetail.EMPTY_APP_BOUNDS)
        var empty=false
        for(extra in apps) {
            if(extra===target) continue
            val other=Rect().also(extra::getBoundsInScreen)
            if(other.isEmpty) empty=true
            else if(Rect.intersects(bounds,other)) uncertain(CaptureDetail.INACTIVE_EXTRA_OVERLAP)
        }
        uncertain(if(empty) CaptureDetail.INACTIVE_EXTRA_EMPTY else CaptureDetail.INACTIVE_EXTRA_DISJOINT)
    }
    // The canonical SystemUI name is an additional restriction, not an identity
    // proof. Fail closed on absent package visibility, signing or role authority.
    private fun barAuthority(pm:PackageManager, owner:String):Trust {
        if(owner!=V33SystemOverlap.SYSTEM_UI && owner!=V33SystemOverlap.GESTURE_UI) return Trust.OTHER
        return try {
            val info=pm.getApplicationInfo(owner,0)
            when {
                !info.enabled || (info.flags and (ApplicationInfo.FLAG_SYSTEM or
                    ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))==0 -> Trust.NON_SYSTEM
                owner==V33SystemOverlap.GESTURE_UI && info.uid!=android.os.Process.SYSTEM_UID -> Trust.NON_SYSTEM
                pm.checkSignatures("android",owner)!=PackageManager.SIGNATURE_MATCH -> Trust.SIGNATURE
                pm.checkPermission("android.permission.STATUS_BAR_SERVICE",owner)!=PackageManager.PERMISSION_GRANTED ->
                    Trust.NO_PERMISSION
                else -> Trust.VERIFIED
            }
        } catch(_:Exception) { Trust.UNKNOWN }
    }

    internal fun geometrySystemBar(pm:PackageManager, w:AccessibilityWindowInfo):Boolean {
        if(Build.VERSION.SDK_INT<34 || w.isActive || w.isFocused || w.isAccessibilityFocused ||
            w.isInPictureInPictureMode || w.childCount!=0) return false
        val node=w.getRoot(0) ?: return false
        return try {
            val owner=node.packageName?.toString() ?: return false
            node.windowId==w.id && node.isVisibleToUser && !node.isEditable && !node.isPassword &&
                !node.isFocused && !node.isAccessibilityDataSensitive && barAuthority(pm,owner)==Trust.VERIFIED
        } finally { node.recycle() }
    }

    // API 34+ takes exactly the requested window, never the display. Reading an
    // underlying layer or guessing an upper bar from screen position is forbidden.
    private fun systemOverlap(
        app:MikaApp, target:AccessibilityWindowInfo, other:AccessibilityWindowInfo,
        bounds:Rect, clipped:Rect, banner:Rect, voice:Boolean, display:Rect, insets:WindowInsets,
        audit:V33DevPerception?,
    ):LayerProof {
        if (Build.VERSION.SDK_INT < 34 || voice) uncertain(CaptureDetail.SYSTEM_OVERLAP)
        val layer=when {
            other.layer<target.layer -> Layer.BELOW
            other.layer>target.layer -> Layer.ABOVE
            else -> Layer.SAME
        }
        val exclusive=target.isActive && target.isFocused && target.id>=0 && target.layer>=0 &&
            target.displayId==Display.DEFAULT_DISPLAY && !target.isInPictureInPictureMode
        val passive=!other.isActive && !other.isFocused && !other.isAccessibilityFocused &&
            !other.isInPictureInPictureMode && other.id>=0 && other.layer>=0 &&
            other.displayId==Display.DEFAULT_DISPLAY && other.childCount==0
        val touchRegion=Region().also(other::getRegionInScreen)
        val rectangle=touchRegion.isRect && touchRegion.bounds==bounds
        val touch=when {
            touchRegion.isEmpty -> Touch.EMPTY
            touchRegion.op(clipped,Region.Op.INTERSECT) -> Touch.INTERSECTS
            else -> Touch.DISJOINT
        }
        val targetRegion=Region().also(target::getRegionInScreen)
        val covered=!targetRegion.isEmpty && !Region(clipped).op(targetRegion,Region.Op.DIFFERENCE)
        val shape=V33SystemOverlap.shape(display.width(),display.height(),bounds.left-display.left,
            bounds.top-display.top,bounds.right-display.left,bounds.bottom-display.top,
            (app as android.content.Context).resources.displayMetrics.density)
        var trust=Trust.UNCHECKED
        var role=BarRole.UNKNOWN
        var trustedStatus=false
        var trustedGesture=false
        var candidate:Strip?=null
        var rootProof=false
        var rootFlag=Root.UNCHECKED
        var heightProof=false
        var barBottom:Int?=null
        // No content traversal. Only after system+signature+privilege proof,
        // compare the OS window role to one closed value; never retain its title.
        val owner=if(layer!=Layer.ABOVE || !exclusive || !passive) Owner.UNREAD else {
            val node=other.getRoot(0)
            if(node==null) {
                rootFlag=Root.MISSING
                Owner.UNKNOWN
            } else try {
                when {
                    node.windowId!=other.id || node.packageName.isNullOrBlank() -> {
                        rootFlag=Root.MISMATCH
                        Owner.UNKNOWN
                    }
                    node.packageName.toString()!=app.packageName -> {
                        val pkg=node.packageName.toString()
                        trust=barAuthority(app.packageManager,pkg)
                        if(trust==Trust.VERIFIED) {
                            role=V33SystemOverlap.role(pkg,other.title)
                            val rootBounds=Rect().also(node::getBoundsInScreen)
                            val strip=Rect(bounds)
                            if(role==BarRole.STATUS || role==BarRole.UNNAMED) {
                                val declared=insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                                val height=if(declared>0) declared else runCatching {
                                    val res=(app as android.content.Context).resources
                                    val id=res.getIdentifier("status_bar_height","dimen","android")
                                    if(id>0) res.getDimensionPixelSize(id) else 0
                                }.getOrDefault(0)
                                val mandatory=insets.getInsetsIgnoringVisibility(WindowInsets.Type.mandatorySystemGestures()).top
                                val band=V33SystemOverlap.statusBand(height,mandatory)
                                heightProof=height>0 && bounds.height() in height..band
                                strip.bottom=maxOf(strip.bottom,display.top+band)
                            } else if(app.packageManager.checkPermission("android.permission.INTERNAL_SYSTEM_WINDOW",pkg)
                                    !=PackageManager.PERMISSION_GRANTED) {
                                trust=Trust.NO_PERMISSION
                            }
                            val stripShape=V33SystemOverlap.shape(display.width(),display.height(),
                                strip.left-display.left,strip.top-display.top,strip.right-display.left,
                                strip.bottom-display.top,(app as android.content.Context).resources.displayMetrics.density)
                            rootFlag=when {
                                !node.isVisibleToUser -> Root.HIDDEN
                                node.isFocused -> Root.FOCUSED
                                node.isEditable -> Root.EDITABLE
                                node.isPassword || node.isAccessibilityDataSensitive -> Root.PRIVATE
                                rootBounds.isEmpty -> Root.EMPTY
                                !strip.contains(rootBounds) -> Root.OUTSIDE
                                else -> Root.OK
                            }
                            rootProof=rootFlag==Root.OK
                            trustedStatus=V33SystemOverlap.trustedStatus(trust,role,stripShape,rootProof,heightProof)
                            if(trustedStatus) barBottom=strip.bottom
                            trustedGesture=V33SystemOverlap.trustedGesture(trust,role,shape,rootProof)
                            candidate=Strip.verified(other.id,pkg,trust,role,rootProof,rectangle,
                                display.width(),display.height(),(app as android.content.Context).resources.displayMetrics.density,
                                bounds.left-display.left,bounds.top-display.top,
                                bounds.right-display.left,bounds.bottom-display.top)
                        }
                        Owner.OTHER
                    }
                    node.isVisibleToUser && !node.isFocused && !node.isEditable && !node.isPassword &&
                        !node.isAccessibilityDataSensitive && !banner.isEmpty && bounds==banner &&
                        Rect().also(node::getBoundsInScreen).contains(bounds) -> Owner.SELF_BANNER
                    else -> Owner.SELF_UNBOUND
                }
            } finally { node.recycle() }
        }
        val decision=V33SystemOverlap.decide(Build.VERSION.SDK_INT>=34 && !voice,
            exclusive,passive,layer,touch,covered,owner,trustedStatus,trustedGesture,candidate)
        audit?.overlap(shape,layer,owner,touch,exclusive,passive,covered,trust,role,rootFlag,heightProof,rectangle,decision)
        if(com.wangzan101.mika.BuildConfig.APPLICATION_ID.endsWith(".dev"))
            android.util.Log.i("MikaPerception","overlap=SYSTEM layer=$layer owner=$owner touch=$touch " +
                "exclusive=$exclusive passive=$passive covered=$covered decision=$decision " +
                "edge=" + shape.edge + " span=" + shape.span + " depth=" + shape.depth +
                " authority=$trust role=$role rootProof=$rootProof heightProof=$heightProof")
        if(decision==Decision.REFUSE) uncertain(CaptureDetail.SYSTEM_OVERLAP)
        return LayerProof(other.id,target.layer,other.layer,Rect(bounds),decision,barBottom,shape.edge,role,candidate)
    }

    private val unsafeSurface = Regex("""(?i)(?:private[_-]?key|auth[_-]?code|pay[_-]?code|password_input|otp_code|sms_code)""")
    private val privatePkg = Regex("""(?i)(?:^|[._])(?:mms|messaging|gmail|mail|email|contacts|dialer|bank\w*|wallet|alipay\w*|authenticator\w*|pay|crypto\w*|password\w*|keychain|credentials?)(?:$|[._])""")
    private val imageRole = Regex("""(?i)(?:ImageView|ImageButton|TextureView|SurfaceView|VideoView)$""")
    private val editableRole = Regex("""(?i)(?:EditText|TextInputEditText|AutoCompleteTextView)$""")
    private fun epoch():Pair<Boolean,Long> {
        GuardedMainDisplay.guardedEpoch()?.let { return true to it }
        return false to (GuardedMainDisplay.standaloneEpoch() ?: changed(CaptureDetail.DISPLAY_EPOCH_CHANGED))
    }
    private fun ensureLive(service:ScreenAccessibility,app:MikaApp,lease:()->Boolean) {
        if (service !== ScreenAccessibility.instance.value) changed(CaptureDetail.SERVICE_CHANGED)
        if (!lease()) changed(CaptureDetail.LEASE_CHANGED)
        val power = service.getSystemService(PowerManager::class.java) ?: uncertain(CaptureDetail.POWER_UNAVAILABLE)
        val keyguard = service.getSystemService(KeyguardManager::class.java) ?: uncertain(CaptureDetail.KEYGUARD_UNAVAILABLE)
        if (!power.isInteractive || keyguard.isKeyguardLocked || keyguard.isDeviceLocked) uncertain(CaptureDetail.SCREEN_LOCKED)
        if (app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive) refuse("PROTECTED_SCREEN")
    }

    fun inspect(service:ScreenAccessibility, expected:String?, window:Int?, crop:Rect?, lease:()->Boolean,
                allowOwnForVoice:Boolean=false,audit:V33DevPerception?=null,
                baseGeneration:Long?=null):Bound =
        (inspectWindow(service,expected,window,crop,lease,allowOwnForVoice,audit,baseGeneration,null)
            as Checked.Visual).bound

    // A title-only native page may lack the public pixel anchor required for a screenshot.
    // The read path proves only which journal generation was safe: it cannot yield a Bound,
    // image, coordinates, labels, cached controls or permission to execute an action.
    private sealed interface Checked {
        class Visual(val bound:Bound) : Checked
        class NativeRead(val generation:Long) : Checked
    }
    fun attestNativeRead(service:ScreenAccessibility, expected:String, window:Int, bounds:Rect,
                         lease:()->Boolean, audit:V33DevPerception?, baseGeneration:Long):Long =
        (inspectWindow(service,expected,window,null,lease,false,audit,baseGeneration,box(bounds))
            as Checked.NativeRead).generation

    private fun inspectWindow(service:ScreenAccessibility, expected:String?, window:Int?, crop:Rect?,
                              lease:()->Boolean, allowOwnForVoice:Boolean, audit:V33DevPerception?,
                              baseGeneration:Long?, nativeBounds:VisualWindowEvents.Box?):Checked {
        if (Build.VERSION.SDK_INT < 30) refuse("CAPTURE_UNAVAILABLE")
        val app = service.applicationContext as? MikaApp ?: refuse("CAPTURE_UNAVAILABLE")
        ensureLive(service,app,lease)
        val identity=app.cloud.screenIdentity()
        if(identity==null && !allowOwnForVoice) changed(CaptureDetail.IDENTITY_CHANGED)
        val connection=service.cloudConnection ?: changed(CaptureDetail.CONNECTION_CHANGED)
        val policy=app.appAccess.current()
        val startEpoch=epoch()
        val gen=ScreenAccessibility.windowGeneration()
        val windows=service.windowsOn(Display.DEFAULT_DISPLAY)
        try {
            val apps=windows.filter { it.type==AccessibilityWindowInfo.TYPE_APPLICATION }
            // No split-screen, PiP, overlapping dialogs, keyboards, notification shade or app switcher.
            val w=singleApp(apps)
            if (w.isInPictureInPictureMode || window!=null && w.id!=window) changed(CaptureDetail.TARGET_CHANGED)
            if (windows.any { it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD }) uncertain(CaptureDetail.IME_PRESENT)
            val root=w.root ?: uncertain(CaptureDetail.NO_ROOT)
            try {
                val pkg=root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: uncertain(CaptureDetail.NO_OWNER)
                if (root.windowId!=w.id || expected!=null && pkg!=expected) changed(CaptureDetail.OWNER_CHANGED)
                val safetyPolicy = SafetyPreferences.current()
                if (pkg==app.packageName && !allowOwnForVoice) refuse("STOP_PRIVATE_SURFACE")
                if (!safetyPolicy.allowAllSensitive && (privatePkg.containsMatchIn(pkg) ||
                    PlanApplications.sensitivePackage(app,pkg) || app.phone.smsLogin.isPrivate(pkg) ||
                    DevPrivacyFence.privateApp(pkg) || policy.denial(pkg)!=null)) refuse("STOP_PRIVATE_SURFACE")
                val pm=app.packageManager
                val version=pm.getPackageInfo(pkg,0).longVersionCode
                val screen=service.getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY) ?: uncertain(CaptureDetail.NO_DISPLAY)
                val displayContext=service.createDisplayContext(screen)
                val wm=displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,null)
                    .getSystemService(WindowManager::class.java) ?: uncertain(CaptureDetail.NO_WINDOW_MANAGER)
                val metrics=wm.maximumWindowMetrics
                val display=Rect(metrics.bounds)
                val insets=metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                val interior=Rect(display.left+insets.left,display.top+insets.top,
                    display.right-insets.right,display.bottom-insets.bottom)
                val win=Rect().also(w::getBoundsInScreen)
                val rootBox=Rect().also(root::getBoundsInScreen)
                val area=Rect(win)
                if (win.isEmpty) uncertain(CaptureDetail.EMPTY_APP_BOUNDS)
                if (rootBox.isEmpty) uncertain(CaptureDetail.EMPTY_ROOT_BOUNDS)
                if (!display.contains(win)) uncertain(CaptureDetail.APP_OFF_DISPLAY)
                if (!area.intersect(interior)) uncertain(CaptureDetail.INSET_EMPTY)
                if (!area.intersect(rootBox)) uncertain(CaptureDetail.ROOT_DISJOINT)
                if (crop!=null && !area.intersect(crop)) uncertain(CaptureDetail.CROP_DISJOINT)
                if (V33VisualPolicy.size(area.width(),area.height())==null) uncertain(CaptureDetail.INVALID_AREA)
                val masks=ArrayList<Rect>()
                val layerProofs=ArrayList<LayerProof>()
                val ownMasks=linkedMapOf<Int,Rect>()
                val island=OverlayExclusion.currentRect()
                val originalArea=Rect(area)
                val croppedIsland=mutableSetOf<Int>()
                val edgeBars=mutableSetOf<Int>()
                val focus=(if(w.isActive) 1 else 0) or (if(w.isFocused) 2 else 0)
                val topHeight=minOf(display.height()/8,(104*service.resources.displayMetrics.density).toInt())
                val islandBand=Rect(display.left,display.top,display.right,display.top+topHeight)
                // Only an owned, named, passive compact window entirely contained
                // in a fixed top band may move inside that band. Tall/interactive
                // cards still use exact masking and invalidate on layout changes.
                if(Build.VERSION.SDK_INT>=34 && focus==3 && !allowOwnForVoice && topHeight>0) {
                    for(other in windows) {
                        if(other.id==w.id || other.type!=AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                            other.isActive || other.isFocused || other.isInPictureInPictureMode ||
                            !other.title.contentEquals(VisualWindowEvents.ISLAND_TITLE)) continue
                        val r=Rect().also(other::getBoundsInScreen)
                        if(r.isEmpty || !islandBand.contains(r)) continue
                        val node=other.root ?: continue
                        try {
                            if(node.windowId==other.id && node.packageName?.toString()==app.packageName &&
                                !node.isFocused && !node.isEditable && !node.isPassword)
                                croppedIsland.add(other.id)
                        } finally { node.recycle() }
                    }
                    if(croppedIsland.isNotEmpty())
                        area.top=maxOf(area.top,islandBand.bottom)
                    if(area.isEmpty) uncertain(CaptureDetail.INVALID_AREA)
                }
                // Validate against the original region before applying any crop. A
                // trusted edge must not hide a second, unauthorized overlay.
                val interiorBars=Rect(display)
                val edges=mutableSetOf<Edge>()
                var border:VisualWindowEvents.Border? = null
                for (other in windows) {
                    if(other.id==w.id || other.id in croppedIsland) continue
                    // A transparent overlay may have an empty accessibility region. Never
                    // infer trust from that shape: bind the exact attached, pass-through View.
                    val paint = if(focus==3) ControlBorderWindow.proof(other) else null
                    if(paint!=null) {
                        if(border!=null) uncertain(CaptureDetail.FOREIGN_OVERLAY)
                        border=paint
                        continue
                    }
                    val bounds=Rect().also(other::getBoundsInScreen)
                    if (bounds.isEmpty) uncertain(when(other.type) {
                        AccessibilityWindowInfo.TYPE_SYSTEM -> CaptureDetail.EMPTY_SYSTEM_BOUNDS
                        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> CaptureDetail.EMPTY_OVERLAY_BOUNDS
                        else -> CaptureDetail.EMPTY_OTHER_BOUNDS
                    })
                    val clipped=Rect(bounds)
                    if (!clipped.intersect(originalArea)) {
                        if(Build.VERSION.SDK_INT>=34 && focus==3 && !allowOwnForVoice &&
                            other.type==AccessibilityWindowInfo.TYPE_SYSTEM &&
                            !other.isFocused && !other.isActive && !other.isInPictureInPictureMode) {
                            val proof=runCatching { systemOverlap(app,w,other,bounds,Rect(bounds),
                                island,false,display,metrics.windowInsets,null) }.getOrNull()
                            if(proof?.decision==Decision.CROP_STATUS || proof?.decision==Decision.CROP_GESTURE)
                                edgeBars.add(other.id)
                        }
                        // A cropped-out island can still emit window-state events. Its
                        // identity must be re-attested, never inferred from package alone.
                        if(other.type==AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                            island.contains(bounds) && !other.isActive && !other.isFocused) {
                            val chrome=other.root
                            try {
                                if(chrome!=null && chrome.windowId==other.id && chrome.packageName?.toString()==app.packageName &&
                                    !chrome.isPassword && !chrome.isEditable && !chrome.isFocused)
                                    ownMasks[other.id]=Rect(bounds)
                            } finally { chrome?.recycle() }
                        }
                        continue
                    }
                    if (other.type==AccessibilityWindowInfo.TYPE_SYSTEM) {
                        val proof=systemOverlap(app,w,other,bounds,clipped,island,allowOwnForVoice,display,
                            metrics.windowInsets,audit)
                        layerProofs.add(proof)
                        if(proof.decision==Decision.MASK_BANNER) {
                            masks.add(clipped)
                            ownMasks[other.id]=Rect(bounds)
                        }
                        continue
                    }
                    if (other.type!=AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
                        uncertain(CaptureDetail.NON_OVERLAY_OVERLAP)
                    val overlay=other.root ?: uncertain(CaptureDetail.OVERLAY_ROOT_UNKNOWN)
                    try { if(overlay.packageName?.toString()!=app.packageName) uncertain(CaptureDetail.FOREIGN_OVERLAY) }
                    finally { overlay.recycle() }
                    // A focusable overlay may own credentials or typed draft text. It must be hidden before sampling.
                    if(other.isFocused) uncertain(CaptureDetail.FOCUSED_OVERLAY)
                    if(other.isActive && !(allowOwnForVoice && w.isFocused)) uncertain(CaptureDetail.ACTIVE_OVERLAY)
                    masks.add(clipped)
                    // Only the known Mika island, not another same-package window.
                    if(island.contains(bounds)) ownMasks[other.id]=Rect(bounds)
                }
                if(layerProofs.any { it.decision==Decision.PENDING_TRIPLET }) {
                    // No individual overlap can authorize itself. Resolve only
                    // after checking every window against the ORIGINAL crop.
                    if(layerProofs.size==1) {
                        val only=layerProofs.single()
                        val result=V33SystemOverlap.singleBottom(display.width(),display.height(),
                            (app as android.content.Context).resources.displayMetrics.density,
                            layerProofs.map { it.candidate },only.role,
                            masks.any { Rect.intersects(it,only.bounds) } || Rect.intersects(island,only.bounds))
                        audit?.bottom(result)
                        if(result!=V33SystemOverlap.Bottom.CROP) uncertain(CaptureDetail.SYSTEM_OVERLAP)
                    } else {
                        val strips=layerProofs.filter { it.decision!=Decision.CROP_STATUS }.map { it.candidate }
                        val result=V33SystemOverlap.triplet(display.width(),display.height(),strips)
                        audit?.triplet(result)
                        if(result!=V33SystemOverlap.Triplet.CROP) uncertain(CaptureDetail.SYSTEM_OVERLAP)
                    }
                    for(i in layerProofs.indices) {
                        val prior=layerProofs[i]
                        if(prior.decision==Decision.PENDING_TRIPLET)
                            layerProofs[i]=prior.copy(decision=Decision.CROP_GESTURE)
                    }
                }
                for(proof in layerProofs) {
                    if(proof.decision!=Decision.CROP_STATUS && proof.decision!=Decision.CROP_GESTURE) continue
                    if(!edges.add(proof.edge)) uncertain(CaptureDetail.SYSTEM_OVERLAP)
                    when(proof.edge) {
                        Edge.TOP -> interiorBars.top=proof.barBottom ?: uncertain(CaptureDetail.SYSTEM_OVERLAP)
                        Edge.BOTTOM -> interiorBars.bottom=proof.bounds.top
                        Edge.LEFT -> interiorBars.left=proof.bounds.right
                        Edge.RIGHT -> interiorBars.right=proof.bounds.left
                        else -> uncertain(CaptureDetail.SYSTEM_OVERLAP)
                    }
                }
                // Exclude the whole bar before hardware-buffer cropping or local OCR.
                // Recheck the ORIGINAL request on every generation; reusing the reduced
                // area would skip this window on the second inspection.
                if(edges.isNotEmpty()) {
                    if(!area.intersect(interiorBars) || V33VisualPolicy.size(area.width(),area.height())==null)
                        uncertain(CaptureDetail.INVALID_AREA)
                    if(layerProofs.any { (it.decision==Decision.CROP_STATUS || it.decision==Decision.CROP_GESTURE) &&
                            Rect.intersects(it.bounds,area) }) uncertain(CaptureDetail.SYSTEM_OVERLAP)
                    masks.removeAll { !it.intersect(area) }
                }
                if(island.intersect(area) && island !in masks) masks.add(island)
                val controls=ArrayList<PublicControl>()
                var publicAnchor=false
                var nodes=0
                var stamp=1
                fun visit(n:AccessibilityNodeInfo,depth:Int) {
                    if(++nodes>900 || depth>48) uncertain(CaptureDetail.TREE_LIMIT)
                    if(n.packageName?.toString()!=pkg || n.windowId!=w.id) uncertain(CaptureDetail.FOREIGN_NODE)
                    if(!n.isVisibleToUser) return
                    val role=n.className?.toString().orEmpty()
                    val id=n.viewIdResourceName.orEmpty().substringAfterLast('/')
                    val p=n.inputType and InputType.TYPE_MASK_VARIATION
                    val fieldPassword=when(n.inputType and InputType.TYPE_MASK_CLASS) {
                        InputType.TYPE_CLASS_TEXT -> p in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
                        InputType.TYPE_CLASS_NUMBER -> p==InputType.TYPE_NUMBER_VARIATION_PASSWORD
                        else -> false
                    }
                    val safety = SafetyPreferences.current()
                    val labels=listOfNotNull(n.text,n.contentDescription,n.hintText,n.paneTitle)
                    if (labels.any { AntiBanController.isRiskControlPrompt(it.toString().trim()) }) {
                        refuse("STOP_PRIVATE_SURFACE")
                    }
                    if (!safety.allowAllSensitive) {
                        if(!safety.allowS1 && (n.isPassword || fieldPassword || Build.VERSION.SDK_INT>=34 && n.isAccessibilityDataSensitive))
                            refuse("PROTECTED_SCREEN")
                        if(DevPrivacyFence.protectedNode(n) || PlanPrivacy.hiddenId(id) || (!safety.allowS1 && unsafeSurface.containsMatchIn(id))) {
                            // protectedNode (password / private app) is always hard; a resource-id-only hit
                            // that is neither S1 nor S2 may be left with BACK.
                            val soft = !DevPrivacyFence.protectedNode(n) && PlanPrivacy.surfaceClass(id) == "OTHER"
                            refuse("STOP_PRIVATE_SURFACE", if (soft) CaptureDetail.PRIVATE_SOFT else null)
                        }
                        val privateLabels = labels.filter { V33VisualPolicy.privateText(it.toString().trim()) }
                        if(privateLabels.isNotEmpty()) {
                            val soft = privateLabels.all { PlanPrivacy.surfaceClass(it.toString().trim()) == "OTHER" }
                            refuse("STOP_PRIVATE_SURFACE", if (soft) CaptureDetail.PRIVATE_SOFT else null)
                        }
                    }
                    if(labels.any { V33VisualPolicy.publicToken(it.toString().trim()) }) publicAnchor=true
                    val rect=Rect().also(n::getBoundsInScreen)
                    stamp=31*stamp+role.hashCode(); stamp=31*stamp+rect.hashCode(); stamp=31*stamp+id.hashCode()
                    for(label in labels) stamp=31*stamp+label.toString().hashCode()
                    if(n.isEditable || editableRole.containsMatchIn(role) || imageRole.containsMatchIn(role)) {
                        val mask=Rect(rect)
                        if(mask.intersect(area)) masks.add(mask)
                    } else if(rect.width()>0 && rect.height()>0 && area.contains(rect) &&
                              (n.childCount==0 || n.isClickable) && !role.endsWith("WebView")) {
                        // Arbitrary plain text/body rows are not a public attestation for their own
                        // pixels. Prefer unambiguous UI affordances; accept values only from the
                        // closed, nonpersonal public-token grammar.
                        val simpleRole=role.substringAfterLast('.')
                        val labeledControl=simpleRole in setOf("Button","CheckBox","Switch","RadioButton","Tab")
                        labels.map { it.toString().trim() }.filter { V33VisualPolicy.eligibleLabel(it) &&
                            (V33VisualPolicy.publicToken(it) || labeledControl && it.length<=36) }
                            .forEach { controls.add(PublicControl(it,Rect(rect))) }
                    }
                    for(i in 0 until n.childCount) {
                        val child=n.getChild(i) ?: uncertain(CaptureDetail.MISSING_CHILD)
                        try { visit(child,depth+1) } finally { child.recycle() }
                    }
                }
                visit(root,0)
                if(nativeBounds == null && !publicAnchor && controls.isEmpty() && pkg !in policy.shareAllowed)
                    uncertain(CaptureDetail.NO_PUBLIC_ANCHOR)
                if(epoch()!=startEpoch) changed(CaptureDetail.DISPLAY_EPOCH_CHANGED)
                if(app.cloud.screenIdentity() !== identity) changed(CaptureDetail.IDENTITY_CHANGED)
                if(service.cloudConnection!==connection) changed(CaptureDetail.CONNECTION_CHANGED)
                if(app.appAccess.current().revision!=policy.revision) changed(CaptureDetail.POLICY_CHANGED)
                val last=ScreenAccessibility.windowGeneration()
                val verdict=ScreenAccessibility.visualWindowChange(minOf(gen,baseGeneration ?: gen),
                    last,ownMasks.keys+croppedIsland,croppedBars(layerProofs)+edgeBars,w.id,box(area),
                    diagnostic={ audit?.eventSource(it) }, border=border)
                if(verdict!=VisualWindowEvents.Check.CLEAN) audit?.eventCheck(verdict)
                if(!stableEvent(verdict)) changed(CaptureDetail.GENERATION_CHANGED)
                ensureLive(service,app,lease)
                if(nativeBounds != null) {
                    if(!V36NativeRead.matches(verdict, focus, nativeBounds, box(win), baseGeneration, last,
                            ScreenAccessibility.windowGeneration())) changed(CaptureDetail.GENERATION_CHANGED)
                    return Checked.NativeRead(last)
                }
                return Checked.Visual(Bound(service,pkg,version,w.id,display,win,area,masks,controls,last,startEpoch,stamp,identity,
                    policy.revision,connection,publicAnchor,layerProofs,crop?.let(::Rect),ownMasks,
                    croppedIsland.toSet(),edgeBars.toSet(),focus,border))
            } finally { root.recycle() }
        } finally { windows.forEach { it.recycle() } }
    }
}
