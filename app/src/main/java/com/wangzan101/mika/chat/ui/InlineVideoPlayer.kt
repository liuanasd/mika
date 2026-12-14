package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.ui.components.PaceMikaDialog
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.sandbox.Attachments
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.chat.WorkspaceResolver
import com.wangzan101.mika.media.VideoExporter
import com.wangzan101.mika.media.VideoProbe
import com.wangzan101.mika.ui.components.cardSurface
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaRadius
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import com.wangzan101.mika.ui.viewer.FileViewer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

internal sealed interface InlineVideoSource {
    val stableKey: String
    val displayName: String
    val sizeHint: String

    data class Workspace(
        val conversationId: String,
        val path: String,
        override val displayName: String = path.substringAfterLast('/'),
        override val sizeHint: String = "",
        val durationHintMs: Long? = null,
        val widthHint: Int = 0,
        val heightHint: Int = 0,
        val titleHint: String? = null,
    ) : InlineVideoSource {
        override val stableKey: String get() = "ws:$conversationId:$path"
    }

    data class Content(
        val uri: Uri,
        override val displayName: String,
        override val sizeHint: String = "",
    ) : InlineVideoSource {
        override val stableKey: String get() = "uri:$uri"
    }
}

internal data class InlineVideoMeta(
    val poster: Bitmap?,
    val durationMs: Long?,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
)

internal object InlineVideoFormat {
    fun formatDuration(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        return "%d:%02d".format(total / 60L, total % 60L)
    }

    fun mimeTypeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "3gp" -> "video/3gpp"
        "m4v" -> "video/x-m4v"
        else -> "video/mp4"
    }

    fun aspectRatio(width: Int, height: Int): Float =
        if (width > 0 && height > 0) (width.toFloat() / height.toFloat()).coerceIn(9f / 16f, 2.2f)
        else 16f / 9f
}

private data class PreparedVideoUris(
    val playUri: Uri,
    val shareUri: Uri,
)

private suspend fun loadInlineVideoMeta(context: Context, source: InlineVideoSource): InlineVideoMeta =
    withContext(Dispatchers.IO) {
        when (source) {
            is InlineVideoSource.Workspace -> {
                val rel = AttachFiles.relative(source.path)
                    ?: return@withContext InlineVideoMeta(null, source.durationHintMs, source.widthHint, source.heightHint, 0L)
                runCatching {
                    val dirs = SandboxDirs(context)
                    val ws = dirs.workspace(WorkspaceResolver.resolveFor(context, source.conversationId))
                    dirs.tree.shared {
                        dirs.gate.openRead(ws, rel).use { g ->
                            VideoProbe.open(g) { r ->
                                val m = VideoProbe.meta(r)
                                val poster = runCatching { VideoProbe.frameBitmap(r, 0, 720) }.getOrNull()
                                InlineVideoMeta(
                                    poster = poster,
                                    durationMs = m.durationMs ?: source.durationHintMs,
                                    width = if (m.width > 0) m.width else source.widthHint,
                                    height = if (m.height > 0) m.height else source.heightHint,
                                    sizeBytes = g.size,
                                )
                            }
                        }
                    }
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    InlineVideoMeta(null, source.durationHintMs, source.widthHint, source.heightHint, 0L)
                }
            }
            is InlineVideoSource.Content -> {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, source.uri)
                        val m = VideoProbe.meta(retriever)
                        val poster = runCatching { VideoProbe.frameBitmap(retriever, 0, 720) }.getOrNull()
                        InlineVideoMeta(poster, m.durationMs, m.width, m.height, 0L)
                    } finally {
                        runCatching { retriever.release() }
                    }
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    InlineVideoMeta(null, null, 0, 0, 0L)
                }
            }
        }
    }

private suspend fun stageInlineVideo(context: Context, source: InlineVideoSource): PreparedVideoUris? =
    withContext(Dispatchers.IO) {
        when (source) {
            is InlineVideoSource.Content -> PreparedVideoUris(source.uri, source.uri)
            is InlineVideoSource.Workspace -> {
                val rel = AttachFiles.relative(source.path) ?: return@withContext null
                val safe = Attachments.safeName(source.displayName.ifBlank { source.path.substringAfterLast('/') })
                val keyHash = sha1Hex(source.stableKey).take(12)
                val parent = File(context.cacheDir, "videoplay/inline_$keyHash").apply { mkdirs() }
                val target = File(parent, safe)
                val dirs = SandboxDirs(context)
                val ws = dirs.workspace(WorkspaceResolver.resolveFor(context, source.conversationId))
                runCatching {
                    dirs.tree.shared {
                        dirs.gate.openRead(ws, rel).use { g ->
                            if (!target.exists() || target.length() != g.size) {
                                val tmp = File(parent, "$safe.tmp")
                                tmp.outputStream().use { out -> g.input().copyTo(out) }
                                if (!tmp.renameTo(target)) {
                                    target.delete()
                                    tmp.copyTo(target, overwrite = true)
                                    tmp.delete()
                                }
                            }
                        }
                    }
                    val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.videoplay", target)
                    PreparedVideoUris(Uri.fromFile(target), shareUri)
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    null
                }
            }
        }
    }

private suspend fun saveInlineVideoToAlbum(context: Context, source: InlineVideoSource): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            val mime = InlineVideoFormat.mimeTypeFor(source.displayName)
            val exporter = VideoExporter(context)
            when (source) {
                is InlineVideoSource.Workspace -> {
                    val rel = AttachFiles.relative(source.path) ?: error("Invalid workspace video path")
                    val dirs = SandboxDirs(context)
                    val ws = dirs.workspace(WorkspaceResolver.resolveFor(context, source.conversationId))
                    val saved = dirs.tree.shared {
                        dirs.gate.openRead(ws, rel).use { g ->
                            exporter.save(g.input(), mime, source.displayName)
                        }
                    }
                    saved.savedAs
                }
                is InlineVideoSource.Content -> {
                    val saved = context.contentResolver.openInputStream(source.uri)?.use { input ->
                        exporter.save(input, mime, source.displayName)
                    } ?: error("Cannot read video stream")
                    saved.savedAs
                }
            }
        }
    }

private fun sha1Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/**
 * 聊天消息内嵌视频播放卡片（`.mp4` / `.webm` / `.mov` 等）：
 * - 懒加载首帧封面与时长（未点播放时不分配 ExoPlayer）；
 * - 支持卡片内直接播放/暂停、静音、进度拖动、点击全屏，以及保存到相册/系统分享；
 * - 滑出视口、切换会话或页面退到后台时自动暂停/释放 ExoPlayer，避免解码器与内存泄漏。
 */
@Composable
internal fun InlineVideoCard(
    source: InlineVideoSource,
    maxWidth: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val c = MikaTheme.colors

    val meta by produceState<InlineVideoMeta?>(null, source.stableKey) {
        value = loadInlineVideoMeta(context.applicationContext, source)
    }

    var player by remember(source.stableKey) { mutableStateOf<ExoPlayer?>(null) }
    var preparedShareUri by remember(source.stableKey) { mutableStateOf<Uri?>(null) }
    var loadingPlay by remember(source.stableKey) { mutableStateOf(false) }
    var isPlaying by remember(source.stableKey) { mutableStateOf(false) }
    var muted by remember(source.stableKey) { mutableStateOf(false) }
    var positionMs by remember(source.stableKey) { mutableLongStateOf(0L) }
    var durationMs by remember(source.stableKey) { mutableLongStateOf(0L) }
    var seeking by remember(source.stableKey) { mutableStateOf(false) }
    var seekFraction by remember(source.stableKey) { mutableFloatStateOf(0f) }
    var controlsVisible by remember(source.stableKey) { mutableStateOf(true) }
    var fullscreenOpen by remember(source.stableKey) { mutableStateOf(false) }
    var savingAlbum by remember(source.stableKey) { mutableStateOf(false) }

    fun releasePlayer() {
        player?.let { p ->
            runCatching {
                p.stop()
                p.release()
            }
        }
        player = null
        isPlaying = false
        fullscreenOpen = false
    }

    DisposableEffect(source.stableKey, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                player?.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            releasePlayer()
        }
    }

    val currentExo = player
    DisposableEffect(currentExo) {
        if (currentExo == null) return@DisposableEffect onDispose {}
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val d = currentExo.duration
                if (d > 0L) durationMs = d
                if (playbackState == Player.STATE_ENDED) {
                    isPlaying = false
                    controlsVisible = true
                }
            }
        }
        currentExo.addListener(listener)
        onDispose { currentExo.removeListener(listener) }
    }

    LaunchedEffect(currentExo, isPlaying, seeking) {
        if (currentExo == null) return@LaunchedEffect
        while (true) {
            if (!seeking) {
                val pos = currentExo.currentPosition.coerceAtLeast(0L)
                val dur = currentExo.duration.takeIf { it > 0L } ?: meta?.durationMs ?: 0L
                positionMs = pos
                if (dur > 0L) durationMs = dur
            }
            delay(if (isPlaying) 250L else 600L)
        }
    }

    fun startOrTogglePlayback(openFullscreenAfterPrepare: Boolean = false) {
        val existing = player
        if (existing != null) {
            if (openFullscreenAfterPrepare) {
                fullscreenOpen = true
                if (!existing.isPlaying) existing.play()
                return
            }
            if (existing.playbackState == Player.STATE_ENDED) {
                existing.seekTo(0L)
                existing.play()
            } else if (existing.isPlaying) {
                existing.pause()
            } else {
                existing.play()
            }
            return
        }
        if (loadingPlay) return
        loadingPlay = true
        scope.launch {
            val uris = stageInlineVideo(context.applicationContext, source)
            loadingPlay = false
            if (uris == null) {
                Toast.makeText(context, AttachCopy.GONE, Toast.LENGTH_SHORT).show()
                return@launch
            }
            preparedShareUri = uris.shareUri
            val exo = ExoPlayer.Builder(context.applicationContext).build().apply {
                setMediaItem(MediaItem.fromUri(uris.playUri))
                volume = if (muted) 0f else 1f
                prepare()
                playWhenReady = true
            }
            player = exo
            controlsVisible = true
            if (openFullscreenAfterPrepare) fullscreenOpen = true
        }
    }

    fun toggleMute() {
        muted = !muted
        player?.volume = if (muted) 0f else 1f
    }

    fun handleShare() {
        scope.launch {
            val shareUri = preparedShareUri ?: stageInlineVideo(context.applicationContext, source)?.shareUri
            if (shareUri == null) {
                Toast.makeText(context, AttachCopy.GONE, Toast.LENGTH_SHORT).show()
            } else {
                preparedShareUri = shareUri
                FileViewer.share(context, shareUri, source.displayName)
            }
        }
    }

    fun handleSaveToAlbum() {
        if (savingAlbum) return
        savingAlbum = true
        scope.launch {
            val res = saveInlineVideoToAlbum(context.applicationContext, source)
            savingAlbum = false
            res.onSuccess { savedPath ->
                Toast.makeText(context, "已保存到相册：$savedPath", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(context, "保存视频失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val effectiveDurationMs = durationMs.takeIf { it > 0L } ?: meta?.durationMs ?: 0L
    val ratio = InlineVideoFormat.aspectRatio(meta?.width ?: 0, meta?.height ?: 0)
    val cardWidth = minOf(320.dp, maxWidth)
    val titleText = (source as? InlineVideoSource.Workspace)?.titleHint?.takeIf { it.isNotBlank() }
        ?: source.displayName
    val subtitleText = listOfNotNull(
        effectiveDurationMs.takeIf { it > 0L }?.let(InlineVideoFormat::formatDuration),
        meta?.let { m -> if (m.width > 0 && m.height > 0) "${m.width}×${m.height}" else null },
        source.sizeHint.takeIf { it.isNotBlank() }
            ?: meta?.sizeBytes?.takeIf { it > 0L }?.let { ChatViewModel.sizeLabel(it) },
    ).joinToString(" · ")

    Column(
        modifier
            .widthIn(min = minOf(240.dp, cardWidth), max = cardWidth)
            .cardSurface(c, RoundedCornerShape(MikaRadius.Card))
            .clip(RoundedCornerShape(MikaRadius.Card))
            .testTag("inline-video-card"),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(ratio)
                .background(Color(0xFF0E1117))
                .clickable(role = Role.Button) {
                    if (player == null) startOrTogglePlayback(false)
                    else controlsVisible = !controlsVisible
                },
            contentAlignment = Alignment.Center,
        ) {
            val exo = player
            if (exo != null && !fullscreenOpen) {
                ExoPlayerSurface(
                    exoPlayer = exo,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val frame = meta?.poster
                if (frame != null) {
                    Image(
                        bitmap = frame.asImageBitmap(),
                        contentDescription = titleText,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Icon(MikaIcons.Camera, null, Modifier.size(32.dp), tint = Color.White.copy(alpha = 0.65f))
                }
            }

            if (exo == null || fullscreenOpen) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loadingPlay) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
                    } else {
                        Icon(MikaIcons.Play, stringResourceCompatPlay(), Modifier.size(22.dp), tint = Color.White)
                    }
                }
                if (effectiveDurationMs > 0L) {
                    Text(
                        InlineVideoFormat.formatDuration(effectiveDurationMs),
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.58f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        style = MikaType.Micro.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                }
            }

            if (exo != null && !fullscreenOpen) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = controlsVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.matchParentSize(),
                ) {
                    VideoControlsOverlay(
                        isPlaying = isPlaying,
                        muted = muted,
                        positionMs = positionMs,
                        durationMs = effectiveDurationMs,
                        seeking = seeking,
                        seekFraction = seekFraction,
                        fullscreen = false,
                        onTogglePlay = { startOrTogglePlayback(false) },
                        onToggleMute = ::toggleMute,
                        onToggleFullscreen = { fullscreenOpen = true },
                        onSeekStart = { frac ->
                            seeking = true
                            seekFraction = frac
                        },
                        onSeekFinish = { frac ->
                            val targetMs = (frac * effectiveDurationMs.coerceAtLeast(1L)).toLong()
                            exo.seekTo(targetMs)
                            positionMs = targetMs
                            seeking = false
                        },
                    )
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    titleText,
                    style = MikaType.Hint.copy(fontWeight = FontWeight.Medium),
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitleText.isNotEmpty()) {
                    Text(
                        subtitleText,
                        style = MikaType.Micro,
                        color = c.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            SmallMediaActionButton(
                label = if (savingAlbum) "保存中" else "相册",
                onClick = ::handleSaveToAlbum,
            ) {
                Icon(MikaIcons.Download, null, Modifier.size(14.dp), tint = c.ink2)
            }
            SmallMediaActionButton(
                label = "分享",
                onClick = ::handleShare,
            ) {
                Icon(MikaIcons.Share, null, Modifier.size(14.dp), tint = c.ink2)
            }
            SmallMediaActionButton(
                label = "全屏",
                onClick = { startOrTogglePlayback(openFullscreenAfterPrepare = true) },
            ) {
                FullscreenVectorIcon(tint = c.ink2, exit = false, modifier = Modifier.size(14.dp))
            }
        }
    }

    val activeExo = player
    if (fullscreenOpen && activeExo != null) {
        Dialog(
            onDismissRequest = { fullscreenOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        ) {
            PaceMikaDialog()
            BackHandler { fullscreenOpen = false }
            var fsControls by remember { mutableStateOf(true) }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable(role = Role.Button) { fsControls = !fsControls },
            ) {
                ExoPlayerSurface(
                    exoPlayer = activeExo,
                    modifier = Modifier.fillMaxSize(),
                )
                AnimatedVisibility(
                    visible = fsControls,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                titleText,
                                Modifier.weight(1f).padding(end = 12.dp),
                                style = MikaType.Body.copy(fontWeight = FontWeight.Medium),
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.55f))
                                        .clickable(role = Role.Button) { handleSaveToAlbum() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(MikaIcons.Download, null, Modifier.size(17.dp), tint = Color.White)
                                }
                                Box(
                                    Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.55f))
                                        .clickable(role = Role.Button) { handleShare() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(MikaIcons.Share, null, Modifier.size(17.dp), tint = Color.White)
                                }
                                Box(
                                    Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.55f))
                                        .clickable(role = Role.Button) { fullscreenOpen = false },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(MikaIcons.Close, null, Modifier.size(17.dp), tint = Color.White)
                                }
                            }
                        }

                        VideoControlsOverlay(
                            isPlaying = isPlaying,
                            muted = muted,
                            positionMs = positionMs,
                            durationMs = effectiveDurationMs,
                            seeking = seeking,
                            seekFraction = seekFraction,
                            fullscreen = true,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding(),
                            onTogglePlay = { startOrTogglePlayback(false) },
                            onToggleMute = ::toggleMute,
                            onToggleFullscreen = { fullscreenOpen = false },
                            onSeekStart = { frac ->
                                seeking = true
                                seekFraction = frac
                            },
                            onSeekFinish = { frac ->
                                val targetMs = (frac * effectiveDurationMs.coerceAtLeast(1L)).toLong()
                                activeExo.seekTo(targetMs)
                                positionMs = targetMs
                                seeking = false
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun stringResourceCompatPlay(): String = "播放"

@OptIn(UnstableApi::class)
@Composable
private fun ExoPlayerSurface(
    exoPlayer: ExoPlayer,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                player = exoPlayer
            }
        },
        update = { view ->
            if (view.player !== exoPlayer) {
                view.player = exoPlayer
            }
        },
        onRelease = { view ->
            view.player = null
        },
        modifier = modifier,
    )
}

@Composable
private fun VideoControlsOverlay(
    isPlaying: Boolean,
    muted: Boolean,
    positionMs: Long,
    durationMs: Long,
    seeking: Boolean,
    seekFraction: Float,
    fullscreen: Boolean,
    onTogglePlay: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onSeekStart: (Float) -> Unit,
    onSeekFinish: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeDur = durationMs.coerceAtLeast(1L)
    val sliderVal = if (seeking) seekFraction else (positionMs.toFloat() / safeDur).coerceIn(0f, 1f)
    val displayPosMs = if (seeking) (seekFraction * safeDur).toLong() else positionMs

    Box(modifier.fillMaxSize()) {
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.45f to Color.Black.copy(alpha = 0.55f),
                        1f to Color.Black.copy(alpha = 0.82f),
                    ),
                )
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Slider(
                    value = sliderVal,
                    onValueChange = onSeekStart,
                    onValueChangeFinished = { onSeekFinish(sliderVal) },
                    modifier = Modifier.fillMaxWidth().height(22.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.30f),
                    ),
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .clickable(role = Role.Button, onClick = onTogglePlay),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isPlaying) {
                            PauseVectorIcon(tint = Color.White, modifier = Modifier.size(14.dp))
                        } else {
                            Icon(MikaIcons.Play, "播放", Modifier.size(14.dp), tint = Color.White)
                        }
                    }
                    Text(
                        "${InlineVideoFormat.formatDuration(displayPosMs)} / ${InlineVideoFormat.formatDuration(durationMs)}",
                        style = MikaType.Micro,
                        color = Color.White.copy(alpha = 0.9f),
                    )
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onToggleMute),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (muted) MikaIcons.Mute else MikaIcons.Sound,
                            if (muted) "取消静音" else "静音",
                            Modifier.size(16.dp),
                            tint = Color.White,
                        )
                    }
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onToggleFullscreen),
                        contentAlignment = Alignment.Center,
                    ) {
                        FullscreenVectorIcon(
                            tint = Color.White,
                            exit = fullscreen,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallMediaActionButton(
    label: String,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    val c = MikaTheme.colors
    Row(
        Modifier
            .clip(MikaShapes.Pill)
            .background(c.neutralSoft)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        icon()
        Text(label, style = MikaType.Micro.copy(fontWeight = FontWeight.Medium), color = c.ink2, maxLines = 1)
    }
}

@Composable
private fun PauseVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val barW = size.width * 0.24f
        val barH = size.height * 0.72f
        val top = (size.height - barH) * 0.5f
        val r = CornerRadius(barW * 0.4f, barW * 0.4f)
        drawRoundRect(tint, topLeft = Offset(size.width * 0.20f, top), size = Size(barW, barH), cornerRadius = r)
        drawRoundRect(tint, topLeft = Offset(size.width * 0.56f, top), size = Size(barW, barH), cornerRadius = r)
    }
}

@Composable
private fun FullscreenVectorIcon(tint: Color, exit: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = (size.minDimension * 0.12f).coerceAtLeast(1.4f)
        val a = size.minDimension * 0.16f
        val b = size.minDimension * 0.40f
        val w = size.width
        val h = size.height
        val p = Path().apply {
            if (!exit) {
                moveTo(a, b); lineTo(a, a); lineTo(b, a)
                moveTo(w - b, a); lineTo(w - a, a); lineTo(w - a, b)
                moveTo(w - a, h - b); lineTo(w - a, h - a); lineTo(w - b, h - a)
                moveTo(b, h - a); lineTo(a, h - a); lineTo(a, h - b)
            } else {
                moveTo(b, a); lineTo(b, b); lineTo(a, b)
                moveTo(w - b, a); lineTo(w - b, b); lineTo(w - a, b)
                moveTo(w - b, h - a); lineTo(w - b, h - b); lineTo(w - a, h - b)
                moveTo(b, h - a); lineTo(b, h - b); lineTo(a, h - b)
            }
        }
        drawPath(p, color = tint, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
