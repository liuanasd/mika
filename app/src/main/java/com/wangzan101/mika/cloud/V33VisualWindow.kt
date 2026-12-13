package com.wangzan101.mika.cloud

import android.app.KeyguardManager
import android.graphics.Rect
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
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.cap.phone.a11y.OverlayExclusion
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility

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
}

/** Metadata only. Never traverses other applications or stores the text of a private node. */
@Suppress("DEPRECATION")
internal object V33VisualWindow {
    class Refusal(val code:String, val detail:CaptureDetail?=null) : Exception(code)
    class PublicControl(val label:String,val rect:Rect)
    class Bound(
        val service:ScreenAccessibility, val pkg:String, val version:Long, val id:Int,
        val display:Rect, val win:Rect, val area:Rect, val masks:List<Rect>,
        val controls:List<PublicControl>, val generation:Long, val epoch:Pair<Boolean,Long>,
        val stamp:Int, val identity:Any?, val policyRevision:Long, val connection:Any, val knownPublicPage:Boolean,
    ) {
        fun same(other:Bound,checkGeneration:Boolean=true) =
            service === other.service && pkg == other.pkg && version == other.version && id == other.id &&
            display == other.display && win == other.win && area == other.area &&
            masks == other.masks && epoch == other.epoch && stamp == other.stamp &&
            identity === other.identity && connection===other.connection && policyRevision==other.policyRevision &&
            knownPublicPage==other.knownPublicPage &&
            (!checkGeneration || generation == other.generation)
    }
    private fun refuse(s:String):Nothing = throw Refusal(s)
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
    private val unsafeSurface = Regex("""(?i)(?:chat_body|message_(?:preview|text|body)|conversation_body|sender_name|account_name|email_address|mail_body|private[_-]?key|auth[_-]?code|pay[_-]?code|contact_name|address_book)""")
    private val privatePkg = Regex("""(?i)(?:^|[._])(?:mms|messaging|gmail|mail|email|contacts|dialer|bank\w*|wallet|alipay\w*|authenticator\w*|pay|crypto\w*|password\w*|keychain|credentials?)(?:$|[._])""")
    private val imageRole = Regex("""(?i)(?:ImageView|ImageButton|TextureView|SurfaceView|VideoView)$""")
    private val editableRole = Regex("""(?i)(?:EditText|TextInputEditText|AutoCompleteTextView)$""")
    private fun epoch():Pair<Boolean,Long> {
        GuardedMainDisplay.guardedEpoch()?.let { return true to it }
        return false to (GuardedMainDisplay.standaloneEpoch() ?: refuse("WINDOW_CHANGED"))
    }
    private fun ensureLive(service:ScreenAccessibility,app:MikaApp,lease:()->Boolean) {
        if (service !== ScreenAccessibility.instance.value || !lease()) refuse("WINDOW_CHANGED")
        val power = service.getSystemService(PowerManager::class.java) ?: uncertain(CaptureDetail.POWER_UNAVAILABLE)
        val keyguard = service.getSystemService(KeyguardManager::class.java) ?: uncertain(CaptureDetail.KEYGUARD_UNAVAILABLE)
        if (!power.isInteractive || keyguard.isKeyguardLocked || keyguard.isDeviceLocked) uncertain(CaptureDetail.SCREEN_LOCKED)
        if (app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive) refuse("PROTECTED_SCREEN")
    }

    fun inspect(service:ScreenAccessibility, expected:String?, window:Int?, crop:Rect?, lease:()->Boolean,
                allowOwnForVoice:Boolean=false):Bound {
        if (Build.VERSION.SDK_INT < 30) refuse("CAPTURE_UNAVAILABLE")
        val app = service.applicationContext as? MikaApp ?: refuse("CAPTURE_UNAVAILABLE")
        ensureLive(service,app,lease)
        val identity=app.cloud.screenIdentity()
        if(identity==null && !allowOwnForVoice) refuse("WINDOW_CHANGED")
        val connection=service.cloudConnection ?: refuse("WINDOW_CHANGED")
        val policy=app.appAccess.current()
        val startEpoch=epoch()
        val gen=ScreenAccessibility.windowGeneration()
        val windows=service.windowsOn(Display.DEFAULT_DISPLAY)
        try {
            val apps=windows.filter { it.type==AccessibilityWindowInfo.TYPE_APPLICATION }
            // No split-screen, PiP, overlapping dialogs, keyboards, notification shade or app switcher.
            val w=singleApp(apps)
            if (w.isInPictureInPictureMode || window!=null && w.id!=window) refuse("WINDOW_CHANGED")
            if (windows.any { it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD }) uncertain(CaptureDetail.IME_PRESENT)
            val root=w.root ?: uncertain(CaptureDetail.NO_ROOT)
            try {
                val pkg=root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: uncertain(CaptureDetail.NO_OWNER)
                if (root.windowId!=w.id || expected!=null && pkg!=expected) refuse("WINDOW_CHANGED")
                if (pkg==app.packageName && !allowOwnForVoice || privatePkg.containsMatchIn(pkg) ||
                    PlanApplications.sensitivePackage(app,pkg) || app.phone.smsLogin.isPrivate(pkg) ||
                    DevPrivacyFence.privateApp(pkg) || policy.denial(pkg)!=null) refuse("STOP_PRIVATE_SURFACE")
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
                for (other in windows) {
                    if(other.id==w.id) continue
                    val bounds=Rect().also(other::getBoundsInScreen)
                    if (bounds.isEmpty) uncertain(when(other.type) {
                        AccessibilityWindowInfo.TYPE_SYSTEM -> CaptureDetail.EMPTY_SYSTEM_BOUNDS
                        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> CaptureDetail.EMPTY_OVERLAY_BOUNDS
                        else -> CaptureDetail.EMPTY_OTHER_BOUNDS
                    })
                    if (!bounds.intersect(area)) continue
                    if (other.type!=AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
                        uncertain(if(other.type==AccessibilityWindowInfo.TYPE_SYSTEM) CaptureDetail.SYSTEM_OVERLAP
                            else CaptureDetail.NON_OVERLAY_OVERLAP)
                    val overlay=other.root ?: uncertain(CaptureDetail.OVERLAY_ROOT_UNKNOWN)
                    try { if(overlay.packageName?.toString()!=app.packageName) uncertain(CaptureDetail.FOREIGN_OVERLAY) }
                    finally { overlay.recycle() }
                    // A focusable overlay may own credentials or typed draft text. It must be hidden before sampling.
                    if(other.isFocused) uncertain(CaptureDetail.FOCUSED_OVERLAY)
                    if(other.isActive && !(allowOwnForVoice && w.isFocused)) uncertain(CaptureDetail.ACTIVE_OVERLAY)
                    masks.add(bounds)
                }
                val island=OverlayExclusion.currentRect()
                if(island.intersect(area)) masks.add(island)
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
                    if(n.isPassword || fieldPassword || Build.VERSION.SDK_INT>=34 && n.isAccessibilityDataSensitive)
                        refuse("PROTECTED_SCREEN")
                    if(DevPrivacyFence.protectedNode(n) || PlanPrivacy.hiddenId(id) || unsafeSurface.containsMatchIn(id))
                        refuse("STOP_PRIVATE_SURFACE")
                    val labels=listOfNotNull(n.text,n.contentDescription,n.hintText,n.paneTitle)
                    if(labels.any { it.length>2048 || V33VisualPolicy.privateText(it.toString().trim()) })
                        refuse("STOP_PRIVATE_SURFACE")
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
                if(!publicAnchor && controls.isEmpty() && pkg !in policy.shareAllowed) uncertain(CaptureDetail.NO_PUBLIC_ANCHOR)
                if(gen!=ScreenAccessibility.windowGeneration() || epoch()!=startEpoch) refuse("WINDOW_CHANGED")
                if(app.cloud.screenIdentity() !== identity || service.cloudConnection!==connection ||
                    app.appAccess.current().revision!=policy.revision)
                    refuse("WINDOW_CHANGED")
                ensureLive(service,app,lease)
                return Bound(service,pkg,version,w.id,display,win,area,masks,controls,gen,startEpoch,stamp,identity,
                    policy.revision,connection,publicAnchor)
            } finally { root.recycle() }
        } finally { windows.forEach { it.recycle() } }
    }
}
