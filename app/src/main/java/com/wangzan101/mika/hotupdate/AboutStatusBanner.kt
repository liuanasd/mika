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
import kotlinx.coroutines.CoroutineScope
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
                drawContent()
                if (size.width > 0 && size.height > 0) frame.drawn.complete(Unit)
            })
    }
}

internal class BannerPage(
    root: File,
    private val verifier: StatusBannerV2,
    elapsedMs: () -> Long,
    private val fetch: () -> ByteArray = BannerTransport::fetch,
) {
    private val store = BannerJournal(root, verifier, elapsedMs)
    class Frame(val display: BannerJournal.Display) {
        val drawn = CompletableDeferred<Unit>()
    }

    private fun remaining(frame: Frame): Long {
        val latest = verifier.trustedSeconds()?.last ?: return 0L
        return (frame.display.banner.expiresAt - latest - 1).coerceAtLeast(0L) * 1000
    }

    // Composition can survive an activity pause. Never count time in the background or
    // re-fetch the same resource on a quick pause/resume (including a new lifecycle owner).
    private var attempted = false
    fun bind(lifecycle: Lifecycle, scope: CoroutineScope, show: (Frame?) -> Unit): () -> Unit {
        var job: Job? = null
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !attempted) {
                attempted = true
                job = scope.launch { onAbout(show) }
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

    /** One presentation globally. Recomposition never polls; trials cannot outlive their page session. */
    suspend fun onAbout(show: (Frame?) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        var owner: BannerJournal.Display? = null
        try {
            if (verifier.trustedSeconds() == null) return
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                runCatching { store.stage(fetch()) }
                currentCoroutineContext().ensureActive()
                owner = store.begin()
            }
            val frame = Frame(owner ?: return)
            val ttl = remaining(frame)
            if (ttl <= 0) return
            show(frame)
            if (frame.display.trial) {
                val drawn = withTimeoutOrNull(minOf(ttl, 10_000L)) { frame.drawn.await() } != null
                if (drawn) {
                    store.rendered(frame.display)
                    delay(minOf(BannerJournal.TRIAL_MS, remaining(frame)))
                }
                val stable = withContext(Dispatchers.IO) {
                    store.finish(frame.display, drawn)
                    store.stable()
                }
                owner = null
                show(null)
                val verified = Frame(stable ?: return)
                val left = remaining(verified)
                if (left > 0) {
                    show(verified)
                    delay(left)
                }
            } else delay(ttl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Isolated optional resource: ordinary APK content must stay available.
        } finally {
            show(null)
            try {
                owner?.takeIf { it.trial }?.let { trial ->
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { store.finish(trial, false) } }
                }
            } finally {
                busy.set(false)
            }
        }
    }

    private companion object { val busy = AtomicBoolean() }
}
