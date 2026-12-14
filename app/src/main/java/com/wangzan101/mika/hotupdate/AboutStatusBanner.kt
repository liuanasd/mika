package com.wangzan101.mika.hotupdate

import android.os.SystemClock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** The About page is the only consumer. This build has neither a pin policy nor a time
 * authority: exit before accessing storage, the network, or the UI in that case. */
@Composable
internal fun AboutStatusBanner(versionCode: Int) {
    val context = LocalContext.current.applicationContext
    val verifier = remember(context, versionCode) {
        runCatching { ApprovedBannerBuild.verifierFor(context.packageName, versionCode) }.getOrNull()
    } ?: return
    val runtime = remember(verifier) {
        BannerPage(File(context.noBackupFilesDir, "resource-status-v2"), verifier, SystemClock::elapsedRealtime)
    }
    var shown by remember(runtime) { mutableStateOf<BannerPage.Frame?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    DisposableEffect(runtime, lifecycle, scope) {
        val unbind = runtime.bind(lifecycle, scope) { shown = it }
        onDispose { unbind() }
    }
    shown?.let { frame ->
        // Plain text, no links, markdown, semantics commands or callbacks into the agent.
        Text(frame.display.banner.text, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.drawWithContent {
                if (!runtime.mayDraw(frame)) return@drawWithContent
                drawContent()
                if (size.width > 0 && size.height > 0) frame.drawn.complete(Unit)
            })
    }
}

internal class BannerPage(
    root: File,
    private val verifier: StatusBannerV2,
    elapsedMs: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val fetch: () -> ByteArray = BannerTransport::fetch,
) {
    private val store = BannerJournal(root, verifier, elapsedMs)
    class Frame(val display: BannerJournal.Display) {
        val drawn = CompletableDeferred<Unit>()
    }

    // A suspended UI thread can wake after the coroutine deadline, before its timer fires.
    fun mayDraw(frame: Frame): Boolean = runCatching {
        verifier.displayLease(frame.display.banner, frame.display.trial) != null
    }.getOrDefault(false)

    // Re-check on an authority transition, without polling or extending the signed lifetime.
    private suspend fun watch(display: BannerJournal.Display, initial: BannerReading) {
        var lease = initial
        while (true) {
            val change = lease.changed ?: return delay(lease.holdMs)
            withTimeoutOrNull(lease.holdMs) { change.await() } ?: return
            lease = verifier.displayLease(display.banner, display.trial) ?: return
        }
    }

    // Resume revalidates the local slot, never a second network attempt or interrupted trial.
    private var attempted = false
    private var presentation: Job? = null
    fun bind(lifecycle: Lifecycle, scope: CoroutineScope, show: (Frame?) -> Unit): () -> Unit {
        var job: Job? = null
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val previous = presentation
                job = scope.launch {
                    previous?.join()
                    val allowFetch = !attempted
                    attempted = true
                    present(allowFetch, show)
                }.also { presentation = it }
            } else if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP ||
                event == Lifecycle.Event.ON_DESTROY) {
                job?.cancel()
                show(null)
            }
        }
        lifecycle.addObserver(observer)
        return {
            lifecycle.removeObserver(observer)
            job?.cancel()
        }
    }

    suspend fun onAbout(show: (Frame?) -> Unit) = present(true, show)

    /** One presentation globally. The last verified display is independent of the network wait. */
    private suspend fun present(allowFetch: Boolean, show: (Frame?) -> Unit): Unit = coroutineScope {
        if (!busy.compareAndSet(false, true)) return@coroutineScope
        var owner: BannerJournal.Display? = null
        var visible: Frame? = null
        var watchdog: Job? = null

        fun clear() {
            if (visible != null) {
                visible = null
                show(null)
            }
        }

        fun display(next: BannerJournal.Display?): Frame? {
            val proof = next?.let { verifier.displayLease(it.banner, it.trial) }
            if (next == null || proof == null) {
                if (next?.trial != true) {
                    watchdog?.cancel()
                    clear()
                }
                return null
            }
            watchdog?.cancel()
            val frame = Frame(next)
            visible = frame
            show(frame)
            watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                watch(next, proof)
                if (visible === frame) clear()
            }
            return frame
        }

        try {
            if (!verifier.hasLease(confirmed = true)) return@coroutineScope
            val local = withContext(io) { store.stable() }
            display(local)
            if (allowFetch && verifier.hasLease(confirmed = false)) {
                withContext(io) {
                    currentCoroutineContext().ensureActive()
                    if (verifier.hasLease(confirmed = false)) {
                        val data = runCatching { runInterruptible { fetch() } }.getOrNull()
                        currentCoroutineContext().ensureActive()
                        if (data != null && verifier.hasLease(confirmed = false)) runCatching { store.stage(data) }
                    }
                    currentCoroutineContext().ensureActive()
                    owner = if (verifier.hasLease(confirmed = false)) store.begin() else store.stable()
                }
                val candidate = owner
                if (candidate?.trial == true) {
                    val frame = display(candidate)
                    val guard = watchdog
                    val drawn = frame != null && guard != null && withTimeoutOrNull(10_000L) {
                        select { frame.drawn.onAwait { true }; guard.onJoin { false } }
                    } == true
                    if (drawn) {
                        store.rendered(candidate)
                        withTimeoutOrNull(BannerJournal.TRIAL_MS) { guard?.join() }
                    }
                    val stable = withContext(io) {
                        store.finish(candidate, drawn && guard?.isActive == true)
                        store.stable()
                    }
                    owner = null
                    display(stable) // replace directly, never blink through a null frame
                } else if (candidate?.banner != local?.banner) {
                    display(candidate)
                }
            }
            watchdog?.join()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Isolated optional resource: ordinary APK content must stay available.
        } finally {
            watchdog?.cancel()
            try {
                clear()
                owner?.takeIf { it.trial }?.let { trial ->
                    withContext(NonCancellable + io) { runCatching { store.finish(trial, false) } }
                }
            } finally {
                busy.set(false)
            }
        }
    }

    private companion object { val busy = AtomicBoolean() }
}
