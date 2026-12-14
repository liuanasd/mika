package com.wangzan101.mika.cap.computesandbox

import com.wangzan101.mika.ui.components.PaceMikaDialog
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrCodeScannerDialog(
    onDecoded: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val c = MikaTheme.colors
    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var scanError by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPerm = granted
        if (!granted) {
            scanError = "未授予相机权限，可使用下方「从相册识别二维码」或返回粘贴配对串"
        }
    }
    val pickImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            val text = decodeQrFromUri(context, uri)
            if (!text.isNullOrBlank()) {
                onDecoded(text)
            } else {
                scanError = "未能在所选图片中识别到二维码"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        PaceMikaDialog()
        Column(
            Modifier
                .fillMaxWidth(0.92f)
                .clip(RoundedCornerShape(22.dp))
                .background(c.surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("扫描 VPS 配对二维码", style = MikaType.Title, color = c.ink)
            Text(
                "请对准 VPS 安装完成后终端输出的二维码（也可直接粘贴 aura-sandbox:// 配对串）",
                style = MikaType.Caption,
                color = c.ink3,
            )

            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                if (hasCameraPerm) {
                    Camera2QrPreview(
                        onDecoded = onDecoded,
                        onError = { scanError = it },
                    )
                    Box(
                        Modifier
                            .fillMaxSize(0.7f)
                            .border(2.dp, c.accent.copy(alpha = 0.85f), RoundedCornerShape(14.dp)),
                    )
                } else {
                    Text(
                        "需要相机权限以实时扫码",
                        style = MikaType.Body,
                        color = Color.White.copy(alpha = 0.8f),
                    )
                }
            }

            if (!scanError.isNullOrBlank()) {
                Text(scanError!!, style = MikaType.Caption, color = c.bad)
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MikaButton(
                    text = "从相册选图",
                    onClick = { pickImageLauncher.launch("image/*") },
                    modifier = Modifier.weight(1f),
                    kind = ButtonKind.Secondary,
                    size = ButtonSize.Medium,
                )
                MikaButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    kind = ButtonKind.Tonal,
                    size = ButtonSize.Medium,
                )
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}

@Composable
@SuppressLint("MissingPermission")
private fun Camera2QrPreview(
    onDecoded: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val done = remember { AtomicBoolean(false) }

    val holder = remember {
        object {
            var thread: HandlerThread? = null
            var camera: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var reader: ImageReader? = null

            fun release() {
                runCatching { session?.close() }
                runCatching { camera?.close() }
                runCatching { reader?.close() }
                runCatching { thread?.quitSafely() }
                session = null
                camera = null
                reader = null
                thread = null
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { holder.release() }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        openBackCamera(ctx, st, holder, done, mainHandler, onDecoded, onError)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        holder.release()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

@SuppressLint("MissingPermission")
private fun openBackCamera(
    context: Context,
    surfaceTexture: SurfaceTexture,
    holder: Any,
    done: AtomicBoolean,
    mainHandler: Handler,
    onDecoded: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val camManager = context.getSystemService(CameraManager::class.java) ?: return
    val camId = camManager.cameraIdList.firstOrNull { id ->
        camManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    } ?: camManager.cameraIdList.firstOrNull()
    if (camId == null) {
        onError("未检测到可用摄像头")
        return
    }

    val thread = HandlerThread("aura-qr-scanner").apply { start() }
    val bgHandler = Handler(thread.looper)
    val reader = ImageReader.newInstance(960, 720, ImageFormat.YUV_420_888, 2)
    val zxing = newQrReader()

    // Use reflection-free fields via closure cleanup
    var activeDevice: CameraDevice? = null
    var activeSession: CameraCaptureSession? = null

    fun cleanupLocal() {
        runCatching { activeSession?.close() }
        runCatching { activeDevice?.close() }
        runCatching { reader.close() }
        runCatching { thread.quitSafely() }
    }

    // Store handles back on holder via dynamic helper
    runCatching {
        holder.javaClass.getField("thread").set(holder, thread)
        holder.javaClass.getField("reader").set(holder, reader)
    }

    reader.setOnImageAvailableListener({ r ->
        val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
        try {
            if (done.get()) return@setOnImageAvailableListener
            val plane = img.planes[0]
            val buf = plane.buffer
            val data = ByteArray(buf.remaining())
            buf.get(data)
            val src = PlanarYUVLuminanceSource(
                data,
                plane.rowStride,
                img.height,
                0,
                0,
                img.width,
                img.height,
                false,
            )
            val decoded = runCatching { zxing.decodeWithState(BinaryBitmap(HybridBinarizer(src)))?.text }.getOrNull()
            if (!decoded.isNullOrBlank() && done.compareAndSet(false, true)) {
                mainHandler.post {
                    cleanupLocal()
                    onDecoded(decoded)
                }
            }
        } finally {
            img.close()
        }
    }, bgHandler)

    surfaceTexture.setDefaultBufferSize(960, 720)
    val previewSurface = Surface(surfaceTexture)
    val readerSurface = reader.surface

    runCatching {
        camManager.openCamera(
            camId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    activeDevice = camera
                    runCatching { holder.javaClass.getField("camera").set(holder, camera) }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(
                        listOf(previewSurface, readerSurface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                activeSession = session
                                runCatching { holder.javaClass.getField("session").set(holder, session) }
                                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(previewSurface)
                                    addTarget(readerSurface)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                }.build()
                                runCatching { session.setRepeatingRequest(req, null, bgHandler) }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                mainHandler.post { onError("相机预览配置失败") }
                            }
                        },
                        bgHandler,
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    cleanupLocal()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    cleanupLocal()
                    mainHandler.post { onError("无法打开摄像头 (code=$error)") }
                }
            },
            bgHandler,
        )
    }.onFailure { t ->
        cleanupLocal()
        mainHandler.post { onError("启动扫码失败：${t.message}") }
    }
}

internal fun decodeQrFromUri(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { stream ->
        val bmp = BitmapFactory.decodeStream(stream) ?: return null
        decodeQrFromBitmap(bmp)
    }
}.getOrNull()

internal fun decodeQrFromBitmap(bmp: Bitmap): String? = runCatching {
    val scaled = if (bmp.width > 1200 || bmp.height > 1200) {
        val ratio = minOf(1200f / bmp.width, 1200f / bmp.height)
        Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
    } else {
        bmp
    }
    val w = scaled.width
    val h = scaled.height
    val pixels = IntArray(w * h)
    scaled.getPixels(pixels, 0, w, 0, 0, w, h)
    val source = RGBLuminanceSource(w, h, pixels)
    newQrReader().decodeWithState(BinaryBitmap(HybridBinarizer(source)))?.text
}.getOrNull()

private fun newQrReader(): MultiFormatReader = MultiFormatReader().apply {
    setHints(
        mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        ),
    )
}
