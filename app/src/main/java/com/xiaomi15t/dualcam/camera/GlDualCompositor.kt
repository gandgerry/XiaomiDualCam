package com.xiaomi15t.dualcam.camera

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.xiaomi15t.dualcam.model.CameraMode
import com.xiaomi15t.dualcam.model.DualLayoutMode
import com.xiaomi15t.dualcam.model.PipTransform
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * OpenGL ES 2.0 real-time compositor for Xiaomi 15T dual-camera pipelines.
 *
 * Accepts two concurrent `GL_TEXTURE_EXTERNAL_OES` camera streams (Rear + Front) via
 * [SurfaceTexture]s fed by either **CameraX ConcurrentCamera** or **Camera2 SessionConfiguration**,
 * and renders composited frames simultaneously to:
 * 1. The live display `SurfaceView` EGL surface.
 * 2. The optional hardware video encoder `MediaCodec` input `Surface` (with monotonic PTS).
 *
 * Features baked directly into GPU fragment shaders:
 * - **PiP Mode**: Fullscreen primary + draggable/resizable rounded-corner secondary (SDF AA + border).
 * - **Split Screen (50/50)**: Top/Bottom in Portrait, Left/Right in Landscape, crisp divider.
 * - **Forced Landscape Front Lock (16:9)**: Distortion-free horizontal crop biased to face/upper body.
 * - **Instant Frame Snapshot**: Thread-safe `glReadPixels` fallback for dual/single photo capture.
 */
class GlDualCompositor {

    data class RenderConfig(
        val mode: CameraMode = CameraMode.DUAL,
        val layoutMode: DualLayoutMode = DualLayoutMode.PIP,
        val singleLensFront: Boolean = false,
        val frontLandscapeLock: Boolean = true,
        val mirrorFront: Boolean = true,
        val pipTransform: PipTransform = PipTransform(),
        val isPhoneHeldLandscape: Boolean = false,
        val rearFrameAspectUpright: Float = 9f / 16f,
        val frontFrameAspectUpright: Float = 9f / 16f
    )

    data class CapturedFramePair(
        val rearBitmap: Bitmap?,
        val frontBitmap: Bitmap?,
        val compositedBitmap: Bitmap?
    )

    interface Listener {
        fun onSurfacesReady(rearSurface: Surface, frontSurface: Surface, rearTexture: SurfaceTexture, frontTexture: SurfaceTexture)
        fun onFrameEncoded(presentationTimeNs: Long)
        fun onCompositorError(error: Throwable)
    }

    private var listener: Listener? = null

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglCore: EglCore? = null
    private var displaySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var pbufferFallback: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var displayWidth = 1080
    private var displayHeight = 1920
    private var encoderWidth = 1080
    private var encoderHeight = 1920

    private var rearTexId = 0
    private var frontTexId = 0
    private var rearSurfaceTexture: SurfaceTexture? = null
    private var frontSurfaceTexture: SurfaceTexture? = null
    private var rearInputSurface: Surface? = null
    private var frontInputSurface: Surface? = null

    private val rearStMatrix = FloatArray(16)
    private val frontStMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private val rearFrameAvailable = AtomicBoolean(false)
    private val frontFrameAvailable = AtomicBoolean(false)
    private var rearHasFirstFrame = false
    private var frontHasFirstFrame = false

    private val configRef = AtomicReference(RenderConfig())
    private val isRecording = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)
    private val recordingStartNs = AtomicReference<Long?>(null)
    private var lastFramePtsNs = 0L

    // Shader handles
    private var program = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uTexMatrixLoc = 0
    private var uTextureLoc = 0
    private var uUvRectLoc = 0
    private var uMirrorXLoc = 0
    private var uQuadSizePxLoc = 0
    private var uCornerRadiusPxLoc = 0
    private var uBorderWidthPxLoc = 0
    private var uBorderColorLoc = 0

    // Solid color program for crisp split dividers / 16:9 letterbox guides
    private var colorProgram = 0
    private var cPositionLoc = 0
    private var cColorLoc = 0

    private var vertexBuffer: FloatBuffer = createFloatBuffer(QUAD_VERTICES)
    private var texCoordBuffer: FloatBuffer = createFloatBuffer(QUAD_TEX_COORDS)

    private var rearBufferSize = Size(1920, 1080)
    private var frontBufferSize = Size(1920, 1080)

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun updateConfig(config: RenderConfig) {
        configRef.set(config)
        glHandler?.post { renderIfReady(forceDraw = true) }
    }

    fun updateStreamBufferSizes(rearSize: Size, frontSize: Size) {
        rearBufferSize = rearSize
        frontBufferSize = frontSize
        glHandler?.post {
            rearSurfaceTexture?.setDefaultBufferSize(rearSize.width, rearSize.height)
            frontSurfaceTexture?.setDefaultBufferSize(frontSize.width, frontSize.height)
        }
    }

    /**
     * Initializes the GL thread, EGL14 context, OES textures, shaders, and display surface.
     * Safe to invoke from `SurfaceHolder.Callback.surfaceCreated`.
     */
    fun attachDisplaySurface(surface: Surface, width: Int, height: Int) {
        isReleased.set(false)
        ensureGlThread()
        glHandler?.post {
            try {
                displayWidth = width.coerceAtLeast(1)
                displayHeight = height.coerceAtLeast(1)

                if (eglCore == null) {
                    eglCore = EglCore(recordable = true)
                    pbufferFallback = eglCore!!.createOffscreenSurface(64, 64)
                    eglCore!!.makeCurrent(pbufferFallback)
                    initPrograms()
                    initCameraTextures()
                }

                if (displaySurface != EGL14.EGL_NO_SURFACE) {
                    eglCore?.releaseSurface(displaySurface)
                    displaySurface = EGL14.EGL_NO_SURFACE
                }
                displaySurface = eglCore!!.createWindowSurface(surface)
                eglCore!!.makeCurrent(displaySurface)

                val rs = rearInputSurface
                val fs = frontInputSurface
                val rst = rearSurfaceTexture
                val fst = frontSurfaceTexture
                if (rs != null && fs != null && rst != null && fst != null) {
                    listener?.onSurfacesReady(rs, fs, rst, fst)
                }
                renderIfReady(forceDraw = true)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to attach display surface", t)
                listener?.onCompositorError(t)
            }
        }
    }

    fun updateDisplaySize(width: Int, height: Int) {
        glHandler?.post {
            displayWidth = width.coerceAtLeast(1)
            displayHeight = height.coerceAtLeast(1)
            renderIfReady(forceDraw = true)
        }
    }

    fun detachDisplaySurface() {
        val latch = CountDownLatch(1)
        val handler = glHandler
        if (handler == null) return
        handler.post {
            try {
                if (displaySurface != EGL14.EGL_NO_SURFACE) {
                    eglCore?.makeCurrent(pbufferFallback)
                    eglCore?.releaseSurface(displaySurface)
                    displaySurface = EGL14.EGL_NO_SURFACE
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error detaching display surface", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    /**
     * Attaches the `MediaCodec.createInputSurface()` EGL surface and begins feeding
     * composited frames to the hardware video encoder.
     */
    fun startRecordingSurface(inputSurface: Surface, width: Int, height: Int, onStarted: (() -> Unit)? = null) {
        glHandler?.post {
            try {
                val core = eglCore ?: return@post
                if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                    core.releaseSurface(encoderSurface)
                    encoderSurface = EGL14.EGL_NO_SURFACE
                }
                encoderWidth = width.coerceAtLeast(2)
                encoderHeight = height.coerceAtLeast(2)
                encoderSurface = core.createWindowSurface(inputSurface)
                recordingStartNs.set(null)
                lastFramePtsNs = 0L
                isRecording.set(true)
                onStarted?.invoke()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start encoder surface", t)
                listener?.onCompositorError(t)
            }
        }
    }

    /**
     * Detaches the `MediaCodec` encoder surface cleanly without interrupting live preview.
     */
    fun stopRecordingSurface() {
        val latch = CountDownLatch(1)
        val handler = glHandler ?: return
        handler.post {
            try {
                isRecording.set(false)
                recordingStartNs.set(null)
                if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                    if (displaySurface != EGL14.EGL_NO_SURFACE) {
                        eglCore?.makeCurrent(displaySurface)
                    } else if (pbufferFallback != EGL14.EGL_NO_SURFACE) {
                        eglCore?.makeCurrent(pbufferFallback)
                    }
                    eglCore?.releaseSurface(encoderSurface)
                    encoderSurface = EGL14.EGL_NO_SURFACE
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error stopping encoder surface", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(800, TimeUnit.MILLISECONDS)
    }

    /**
     * Synchronously captures high-resolution offscreen Bitmap snapshots of the current
     * composited output directly from the GPU on the GL thread.
     *
     * Used as a zero-shutter-lag capture source and reliable fallback whenever Xiaomi/MediaTek
     * HALs disallow binding simultaneous `ImageCapture` alongside dual concurrent `Preview` streams.
     */
    fun captureCurrentCompositedBitmap(
        outputWidth: Int,
        outputHeight: Int,
        timeoutMs: Long = 1500L
    ): Bitmap? {
        val handler = glHandler ?: return null
        val resultRef = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)

        handler.post {
            var captureSurface: EGLSurface = EGL14.EGL_NO_SURFACE
            try {
                val core = eglCore ?: return@post
                // Ensure latest textures are latched
                latchLatestTextures()

                val safeW = outputWidth.coerceAtLeast(2).let { if (it % 2 == 0) it else it - 1 }
                val safeH = outputHeight.coerceAtLeast(2).let { if (it % 2 == 0) it else it - 1 }
                captureSurface = core.createOffscreenSurface(safeW, safeH)
                core.makeCurrent(captureSurface)

                drawScene(safeW, safeH, isForEncoder = true)

                val buffer = ByteBuffer.allocateDirect(safeW * safeH * 4).order(ByteOrder.nativeOrder())
                buffer.position(0)
                GLES20.glReadPixels(0, 0, safeW, safeH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)

                val rawBitmap = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                buffer.position(0)
                rawBitmap.copyPixelsFromBuffer(buffer)

                // OpenGL glReadPixels origin is bottom-left -> flip vertically to standard Android top-left
                val flipped = flipBitmapVertically(rawBitmap)
                rawBitmap.recycle()
                resultRef.set(flipped)
            } catch (t: Throwable) {
                Log.e(TAG, "captureCurrentCompositedBitmap failed", t)
            } finally {
                try {
                    if (captureSurface != EGL14.EGL_NO_SURFACE) {
                        if (displaySurface != EGL14.EGL_NO_SURFACE) {
                            eglCore?.makeCurrent(displaySurface)
                        } else if (pbufferFallback != EGL14.EGL_NO_SURFACE) {
                            eglCore?.makeCurrent(pbufferFallback)
                        }
                        eglCore?.releaseSurface(captureSurface)
                    }
                } catch (_: Throwable) {
                }
                latch.countDown()
            }
        }

        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return resultRef.get()
    }

    /**
     * Captures individual upright camera frames (Rear and/or Front) as separate bitmaps
     * so [com.xiaomi15t.dualcam.media.PhotoStitcher] can stitch them cleanly at target resolution.
     */
    fun captureSingleCameraBitmap(
        isFront: Boolean,
        outputWidth: Int,
        outputHeight: Int,
        timeoutMs: Long = 1500L
    ): Bitmap? {
        val handler = glHandler ?: return null
        val resultRef = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)

        handler.post {
            var captureSurface: EGLSurface = EGL14.EGL_NO_SURFACE
            try {
                val core = eglCore ?: return@post
                latchLatestTextures()

                val safeW = outputWidth.coerceAtLeast(2)
                val safeH = outputHeight.coerceAtLeast(2)
                captureSurface = core.createOffscreenSurface(safeW, safeH)
                core.makeCurrent(captureSurface)

                GLES20.glViewport(0, 0, safeW, safeH)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                val cfg = configRef.get()
                val texId = if (isFront) frontTexId else rearTexId
                val stMatrix = if (isFront) frontStMatrix else rearStMatrix
                val srcAspect = if (isFront) cfg.frontFrameAspectUpright else cfg.rearFrameAspectUpright
                val destAspect = safeW.toFloat() / safeH.toFloat()
                val uvBounds = LandscapeCropProcessor.computeGlCropUvBounds(
                    sourceAspect = srcAspect,
                    destAspect = destAspect,
                    useFaceBias = isFront && cfg.frontLandscapeLock
                )

                drawTexturedQuad(
                    texId = texId,
                    stMatrix = stMatrix,
                    leftNdc = -1f,
                    bottomNdc = -1f,
                    rightNdc = 1f,
                    topNdc = 1f,
                    uvBounds = uvBounds,
                    mirrorX = isFront && cfg.mirrorFront,
                    quadWidthPx = safeW.toFloat(),
                    quadHeightPx = safeH.toFloat(),
                    cornerRadiusPx = 0f,
                    borderWidthPx = 0f
                )

                val buffer = ByteBuffer.allocateDirect(safeW * safeH * 4).order(ByteOrder.nativeOrder())
                GLES20.glReadPixels(0, 0, safeW, safeH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
                val raw = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                buffer.position(0)
                raw.copyPixelsFromBuffer(buffer)
                val flipped = flipBitmapVertically(raw)
                raw.recycle()
                resultRef.set(flipped)
            } catch (t: Throwable) {
                Log.e(TAG, "captureSingleCameraBitmap(front=$isFront) failed", t)
            } finally {
                try {
                    if (captureSurface != EGL14.EGL_NO_SURFACE) {
                        if (displaySurface != EGL14.EGL_NO_SURFACE) {
                            eglCore?.makeCurrent(displaySurface)
                        } else if (pbufferFallback != EGL14.EGL_NO_SURFACE) {
                            eglCore?.makeCurrent(pbufferFallback)
                        }
                        eglCore?.releaseSurface(captureSurface)
                    }
                } catch (_: Throwable) {
                }
                latch.countDown()
            }
        }

        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return resultRef.get()
    }

    /**
     * Releases all OpenGL textures, programs, surfaces, EGL context, and the background thread.
     * Safe to call multiple times (e.g., `onPause` and `onDestroy`).
     */
    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        val thread = glThread
        val handler = glHandler
        if (handler != null) {
            val latch = CountDownLatch(1)
            handler.post {
                try {
                    isRecording.set(false)
                    rearSurfaceTexture?.setOnFrameAvailableListener(null)
                    frontSurfaceTexture?.setOnFrameAvailableListener(null)
                    rearInputSurface?.release()
                    frontInputSurface?.release()
                    rearSurfaceTexture?.release()
                    frontSurfaceTexture?.release()
                    rearInputSurface = null
                    frontInputSurface = null
                    rearSurfaceTexture = null
                    frontSurfaceTexture = null

                    if (program != 0) {
                        GLES20.glDeleteProgram(program)
                        program = 0
                    }
                    if (colorProgram != 0) {
                        GLES20.glDeleteProgram(colorProgram)
                        colorProgram = 0
                    }
                    val texIds = intArrayOf(rearTexId, frontTexId).filter { it != 0 }.toIntArray()
                    if (texIds.isNotEmpty()) {
                        GLES20.glDeleteTextures(texIds.size, texIds, 0)
                    }
                    rearTexId = 0
                    frontTexId = 0

                    eglCore?.releaseSurface(encoderSurface)
                    eglCore?.releaseSurface(displaySurface)
                    eglCore?.releaseSurface(pbufferFallback)
                    encoderSurface = EGL14.EGL_NO_SURFACE
                    displaySurface = EGL14.EGL_NO_SURFACE
                    pbufferFallback = EGL14.EGL_NO_SURFACE
                    eglCore?.release()
                    eglCore = null
                } catch (t: Throwable) {
                    Log.w(TAG, "Error during GL release", t)
                } finally {
                    latch.countDown()
                }
            }
            latch.await(1200, TimeUnit.MILLISECONDS)
        }
        thread?.quitSafely()
        glThread = null
        glHandler = null
        rearHasFirstFrame = false
        frontHasFirstFrame = false
    }

    private fun ensureGlThread() {
        if (glThread == null || glThread?.isAlive == false) {
            glThread = HandlerThread("DualCam-GLCompositor").apply { start() }
            glHandler = Handler(glThread!!.looper)
        }
    }

    private fun initCameraTextures() {
        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        rearTexId = textures[0]
        frontTexId = textures[1]

        listOf(rearTexId, frontTexId).forEach { id ->
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        Matrix.setIdentityM(rearStMatrix, 0)
        Matrix.setIdentityM(frontStMatrix, 0)

        rearSurfaceTexture = SurfaceTexture(rearTexId).apply {
            setDefaultBufferSize(rearBufferSize.width, rearBufferSize.height)
            setOnFrameAvailableListener({
                rearFrameAvailable.set(true)
                rearHasFirstFrame = true
                glHandler?.post { renderIfReady(forceDraw = false) }
            }, glHandler)
        }

        frontSurfaceTexture = SurfaceTexture(frontTexId).apply {
            setDefaultBufferSize(frontBufferSize.width, frontBufferSize.height)
            setOnFrameAvailableListener({
                frontFrameAvailable.set(true)
                frontHasFirstFrame = true
                glHandler?.post { renderIfReady(forceDraw = false) }
            }, glHandler)
        }

        rearInputSurface = Surface(rearSurfaceTexture)
        frontInputSurface = Surface(frontSurfaceTexture)
    }

    private fun initPrograms() {
        program = EglCore.createProgram(VERTEX_SHADER, FRAGMENT_SHADER_OES)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTextureLoc = GLES20.glGetUniformLocation(program, "sTexture")
        uUvRectLoc = GLES20.glGetUniformLocation(program, "uUvRect")
        uMirrorXLoc = GLES20.glGetUniformLocation(program, "uMirrorX")
        uQuadSizePxLoc = GLES20.glGetUniformLocation(program, "uQuadSizePx")
        uCornerRadiusPxLoc = GLES20.glGetUniformLocation(program, "uCornerRadiusPx")
        uBorderWidthPxLoc = GLES20.glGetUniformLocation(program, "uBorderWidthPx")
        uBorderColorLoc = GLES20.glGetUniformLocation(program, "uBorderColor")

        colorProgram = EglCore.createProgram(SOLID_VERTEX_SHADER, SOLID_FRAGMENT_SHADER)
        cPositionLoc = GLES20.glGetAttribLocation(colorProgram, "aPosition")
        cColorLoc = GLES20.glGetUniformLocation(colorProgram, "uColor")
    }

    private fun latchLatestTextures() {
        if (rearFrameAvailable.compareAndSet(true, false)) {
            rearSurfaceTexture?.updateTexImage()
            rearSurfaceTexture?.getTransformMatrix(rearStMatrix)
        }
        if (frontFrameAvailable.compareAndSet(true, false)) {
            frontSurfaceTexture?.updateTexImage()
            frontSurfaceTexture?.getTransformMatrix(frontStMatrix)
        }
    }

    private fun renderIfReady(forceDraw: Boolean) {
        if (isReleased.get()) return
        val core = eglCore ?: return

        val hadRear = rearFrameAvailable.get()
        val hadFront = frontFrameAvailable.get()
        if (!forceDraw && !hadRear && !hadFront) return

        latchLatestTextures()

        // 1. Render to Display Surface
        if (displaySurface != EGL14.EGL_NO_SURFACE) {
            core.makeCurrent(displaySurface)
            drawScene(displayWidth, displayHeight, isForEncoder = false)
            core.swapBuffers(displaySurface)
        }

        // 2. Render to Hardware Video Encoder Surface (when recording)
        if (isRecording.get() && encoderSurface != EGL14.EGL_NO_SURFACE) {
            val nowNs = System.nanoTime()
            val startNs = recordingStartNs.get() ?: nowNs.also { recordingStartNs.set(it) }
            val ptsNs = (nowNs - startNs).coerceAtLeast(lastFramePtsNs + 1_000_000L)
            lastFramePtsNs = ptsNs

            core.makeCurrent(encoderSurface)
            drawScene(encoderWidth, encoderHeight, isForEncoder = true)
            core.setPresentationTime(encoderSurface, ptsNs)
            core.swapBuffers(encoderSurface)
            listener?.onFrameEncoded(ptsNs)
        }
    }

    private fun drawScene(width: Int, height: Int, isForEncoder: Boolean) {
        val cfg = configRef.get()
        val viewportAspect = width.toFloat() / height.toFloat()

        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        when {
            cfg.mode != CameraMode.DUAL -> drawSingleCamera(cfg, width, height, viewportAspect, isForEncoder)
            cfg.layoutMode == DualLayoutMode.PIP -> drawDualPip(cfg, width, height, viewportAspect)
            else -> drawDualSplit(cfg, width, height, viewportAspect)
        }

        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawSingleCamera(
        cfg: RenderConfig,
        width: Int,
        height: Int,
        viewportAspect: Float,
        isForEncoder: Boolean
    ) {
        val isFront = cfg.singleLensFront
        val texId = if (isFront) frontTexId else rearTexId
        val stMatrix = if (isFront) frontStMatrix else rearStMatrix
        val hasFrame = if (isFront) frontHasFirstFrame else rearHasFirstFrame
        if (!hasFrame) return

        val srcAspect = if (isFront) cfg.frontFrameAspectUpright else cfg.rearFrameAspectUpright

        // Forced Landscape 16:9 mode on Front Camera while holding phone in Portrait
        if (isFront && cfg.frontLandscapeLock && !isForEncoder && !cfg.isPhoneHeldLandscape) {
            val targetAspect = LandscapeCropProcessor.LANDSCAPE_16_9_ASPECT
            val boxHeightFraction = (viewportAspect / targetAspect).coerceIn(0.15f, 1f)
            val topNdc = boxHeightFraction
            val bottomNdc = -boxHeightFraction

            val uvBounds = LandscapeCropProcessor.computeGlCropUvBounds(
                sourceAspect = srcAspect,
                destAspect = targetAspect,
                useFaceBias = true
            )
            drawTexturedQuad(
                texId = texId,
                stMatrix = stMatrix,
                leftNdc = -1f,
                bottomNdc = bottomNdc,
                rightNdc = 1f,
                topNdc = topNdc,
                uvBounds = uvBounds,
                mirrorX = cfg.mirrorFront,
                quadWidthPx = width.toFloat(),
                quadHeightPx = height * boxHeightFraction,
                cornerRadiusPx = 0f,
                borderWidthPx = 2f
            )
            return
        }

        // Normal full-frame aspect-fill render (also matches true 16:9 landscape encoder output!)
        val uvBounds = LandscapeCropProcessor.computeGlCropUvBounds(
            sourceAspect = srcAspect,
            destAspect = viewportAspect,
            useFaceBias = isFront && cfg.frontLandscapeLock
        )
        drawTexturedQuad(
            texId = texId,
            stMatrix = stMatrix,
            leftNdc = -1f,
            bottomNdc = -1f,
            rightNdc = 1f,
            topNdc = 1f,
            uvBounds = uvBounds,
            mirrorX = isFront && cfg.mirrorFront,
            quadWidthPx = width.toFloat(),
            quadHeightPx = height.toFloat(),
            cornerRadiusPx = 0f,
            borderWidthPx = 0f
        )
    }

    private fun drawDualPip(
        cfg: RenderConfig,
        width: Int,
        height: Int,
        viewportAspect: Float
    ) {
        val frontInPip = cfg.pipTransform.frontInPip

        // Layer 1: Fullscreen background stream
        val bgIsFront = !frontInPip
        val bgHasFrame = if (bgIsFront) frontHasFirstFrame else rearHasFirstFrame
        if (bgHasFrame) {
            val bgTex = if (bgIsFront) frontTexId else rearTexId
            val bgMat = if (bgIsFront) frontStMatrix else rearStMatrix
            val bgSrcAspect = if (bgIsFront) cfg.frontFrameAspectUpright else cfg.rearFrameAspectUpright
            val bgUv = LandscapeCropProcessor.computeGlCropUvBounds(
                sourceAspect = bgSrcAspect,
                destAspect = viewportAspect,
                useFaceBias = bgIsFront && cfg.frontLandscapeLock
            )
            drawTexturedQuad(
                texId = bgTex,
                stMatrix = bgMat,
                leftNdc = -1f,
                bottomNdc = -1f,
                rightNdc = 1f,
                topNdc = 1f,
                uvBounds = bgUv,
                mirrorX = bgIsFront && cfg.mirrorFront,
                quadWidthPx = width.toFloat(),
                quadHeightPx = height.toFloat(),
                cornerRadiusPx = 0f,
                borderWidthPx = 0f
            )
        }

        // Layer 2: Draggable, resizable rounded-corner PiP overlay
        val fgIsFront = frontInPip
        val fgHasFrame = if (fgIsFront) frontHasFirstFrame else rearHasFirstFrame
        if (fgHasFrame) {
            val pipContentAspect = if (fgIsFront) {
                LandscapeCropProcessor.frontContentAspect(
                    frontLandscapeLock = cfg.frontLandscapeLock,
                    isPhoneHeldLandscape = cfg.isPhoneHeldLandscape,
                    defaultPortraitAspect = 3f / 4f
                )
            } else {
                if (cfg.isPhoneHeldLandscape) 16f / 9f else 3f / 4f
            }

            val pip = cfg.pipTransform.clampedForAspect(viewportAspect, pipContentAspect)
            val pipHeightFrac = pip.heightFractionFor(viewportAspect, pipContentAspect)

            // Convert top-left normalized [0..1] to OpenGL NDC [-1..1]
            val leftNdc = pip.x * 2f - 1f
            val rightNdc = (pip.x + pip.widthFraction) * 2f - 1f
            val topNdc = 1f - pip.y * 2f
            val bottomNdc = 1f - (pip.y + pipHeightFrac) * 2f

            val fgPxW = pip.widthFraction * width
            val fgPxH = pipHeightFrac * height
            val cornerPx = min(fgPxW, fgPxH) * pip.cornerRadiusFraction

            val fgTex = if (fgIsFront) frontTexId else rearTexId
            val fgMat = if (fgIsFront) frontStMatrix else rearStMatrix
            val fgSrcAspect = if (fgIsFront) cfg.frontFrameAspectUpright else cfg.rearFrameAspectUpright
            val fgUv = LandscapeCropProcessor.computeGlCropUvBounds(
                sourceAspect = fgSrcAspect,
                destAspect = pipContentAspect,
                useFaceBias = fgIsFront && cfg.frontLandscapeLock
            )

            drawTexturedQuad(
                texId = fgTex,
                stMatrix = fgMat,
                leftNdc = leftNdc,
                bottomNdc = bottomNdc,
                rightNdc = rightNdc,
                topNdc = topNdc,
                uvBounds = fgUv,
                mirrorX = fgIsFront && cfg.mirrorFront,
                quadWidthPx = fgPxW,
                quadHeightPx = fgPxH,
                cornerRadiusPx = cornerPx,
                borderWidthPx = (min(width, height) * 0.0028f).coerceIn(2f, 5f)
            )
        }
    }

    private fun drawDualSplit(
        cfg: RenderConfig,
        width: Int,
        height: Int,
        viewportAspect: Float
    ) {
        val horizontalSplit = cfg.isPhoneHeldLandscape || viewportAspect > 1.05f
        val primaryIsRear = cfg.pipTransform.frontInPip

        val firstIsFront = !primaryIsRear
        val secondIsFront = primaryIsRear

        if (horizontalSplit) {
            // Left / Right 50/50 split for Landscape
            val paneAspect = (width * 0.5f) / height
            drawPane(firstIsFront, cfg, -1f, -1f, 0f, 1f, width * 0.5f, height.toFloat(), paneAspect)
            drawPane(secondIsFront, cfg, 0f, -1f, 1f, 1f, width * 0.5f, height.toFloat(), paneAspect)
            val halfLine = 2f / width
            drawSolidRect(-halfLine, -1f, halfLine, 1f, 0.05f, 0.05f, 0.05f, 1f)
        } else {
            // Top / Bottom 50/50 split for Portrait
            val paneAspect = width / (height * 0.5f)
            drawPane(firstIsFront, cfg, -1f, 0f, 1f, 1f, width.toFloat(), height * 0.5f, paneAspect)
            drawPane(secondIsFront, cfg, -1f, -1f, 1f, 0f, width.toFloat(), height * 0.5f, paneAspect)
            val halfLine = 2f / height
            drawSolidRect(-1f, -halfLine, 1f, halfLine, 0.05f, 0.05f, 0.05f, 1f)
        }
    }

    private fun drawPane(
        isFront: Boolean,
        cfg: RenderConfig,
        leftNdc: Float,
        bottomNdc: Float,
        rightNdc: Float,
        topNdc: Float,
        paneWidthPx: Float,
        paneHeightPx: Float,
        paneAspect: Float
    ) {
        val hasFrame = if (isFront) frontHasFirstFrame else rearHasFirstFrame
        if (!hasFrame) return

        val texId = if (isFront) frontTexId else rearTexId
        val stMatrix = if (isFront) frontStMatrix else rearStMatrix
        val srcAspect = if (isFront) cfg.frontFrameAspectUpright else cfg.rearFrameAspectUpright

        // If Front Landscape Lock (16:9) is active inside a portrait split pane, preserve true 16:9 framing
        val useFaceBias = isFront && cfg.frontLandscapeLock
        val uvBounds = LandscapeCropProcessor.computeGlCropUvBounds(
            sourceAspect = srcAspect,
            destAspect = paneAspect,
            useFaceBias = useFaceBias
        )

        drawTexturedQuad(
            texId = texId,
            stMatrix = stMatrix,
            leftNdc = leftNdc,
            bottomNdc = bottomNdc,
            rightNdc = rightNdc,
            topNdc = topNdc,
            uvBounds = uvBounds,
            mirrorX = isFront && cfg.mirrorFront,
            quadWidthPx = paneWidthPx,
            quadHeightPx = paneHeightPx,
            cornerRadiusPx = 0f,
            borderWidthPx = 0f
        )
    }

    private fun drawTexturedQuad(
        texId: Int,
        stMatrix: FloatArray,
        leftNdc: Float,
        bottomNdc: Float,
        rightNdc: Float,
        topNdc: Float,
        uvBounds: FloatArray,
        mirrorX: Boolean,
        quadWidthPx: Float,
        quadHeightPx: Float,
        cornerRadiusPx: Float,
        borderWidthPx: Float
    ) {
        val vertices = floatArrayOf(
            leftNdc, bottomNdc,
            rightNdc, bottomNdc,
            leftNdc, topNdc,
            rightNdc, topNdc
        )
        vertexBuffer.position(0)
        vertexBuffer.put(vertices)
        vertexBuffer.position(0)

        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uTextureLoc, 0)

        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform4f(uUvRectLoc, uvBounds[0], uvBounds[1], uvBounds[2], uvBounds[3])
        GLES20.glUniform1f(uMirrorXLoc, if (mirrorX) 1f else 0f)
        GLES20.glUniform2f(uQuadSizePxLoc, quadWidthPx.coerceAtLeast(1f), quadHeightPx.coerceAtLeast(1f))
        GLES20.glUniform1f(uCornerRadiusPxLoc, cornerRadiusPx.coerceAtLeast(0f))
        GLES20.glUniform1f(uBorderWidthPxLoc, borderWidthPx.coerceAtLeast(0f))
        GLES20.glUniform4f(uBorderColorLoc, 1f, 1f, 1f, 0.85f)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        texCoordBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    private fun drawSolidRect(
        leftNdc: Float,
        bottomNdc: Float,
        rightNdc: Float,
        topNdc: Float,
        r: Float,
        g: Float,
        b: Float,
        a: Float
    ) {
        val vertices = floatArrayOf(
            leftNdc, bottomNdc,
            rightNdc, bottomNdc,
            leftNdc, topNdc,
            rightNdc, topNdc
        )
        vertexBuffer.position(0)
        vertexBuffer.put(vertices)
        vertexBuffer.position(0)

        GLES20.glUseProgram(colorProgram)
        GLES20.glUniform4f(cColorLoc, r, g, b, a)
        GLES20.glEnableVertexAttribArray(cPositionLoc)
        GLES20.glVertexAttribPointer(cPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(cPositionLoc)
    }

    private fun flipBitmapVertically(src: Bitmap): Bitmap {
        val m = android.graphics.Matrix().apply { preScale(1f, -1f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    companion object {
        private const val TAG = "GlDualCompositor"

        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        // (0,0) = bottom-left, (1,1) = top-right
        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vQuadCoord;
            void main() {
                gl_Position = aPosition;
                vQuadCoord = aTexCoord;
            }
        """

        // Renders OES camera texture with:
        // - Upright UV sub-rect crop (uUvRect = [uMin, vMinTop, uMax, vMaxBottom])
        // - Optional horizontal mirror for front selfie preview/output
        // - SurfaceTexture hardware transform matrix (uTexMatrix)
        // - Anti-aliased SDF rounded corners & crisp hairline border for PiP overlays
        private const val FRAGMENT_SHADER_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;

            uniform samplerExternalOES sTexture;
            uniform mat4 uTexMatrix;
            uniform vec4 uUvRect;
            uniform float uMirrorX;
            uniform vec2 uQuadSizePx;
            uniform float uCornerRadiusPx;
            uniform float uBorderWidthPx;
            uniform vec4 uBorderColor;

            varying vec2 vQuadCoord;

            float roundedBoxSdf(vec2 p, vec2 halfSize, float radius) {
                vec2 q = abs(p) - halfSize + vec2(radius);
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
            }

            void main() {
                // Compute mirrored horizontal quad coordinate if requested
                float qx = mix(vQuadCoord.x, 1.0 - vQuadCoord.x, uMirrorX);
                // Convert quad Y (0=bottom, 1=top) into top-down crop coordinate (0=top, 1=bottom)
                float qyTopDown = 1.0 - vQuadCoord.y;

                // Map into cropped upright UV window
                float u = mix(uUvRect.x, uUvRect.z, qx);
                float vTopDown = mix(uUvRect.y, uUvRect.w, qyTopDown);
                // Convert back to OpenGL bottom-up texture coordinate for SurfaceTexture matrix
                vec2 glUv = vec2(u, 1.0 - vTopDown);

                vec2 finalUv = (uTexMatrix * vec4(glUv, 0.0, 1.0)).xy;
                vec4 camColor = texture2D(sTexture, finalUv);

                if (uCornerRadiusPx <= 0.5 && uBorderWidthPx <= 0.5) {
                    gl_FragColor = vec4(camColor.rgb, 1.0);
                    return;
                }

                // Signed distance field in pixel space for crisp, uniform rounded corners
                vec2 pPx = (vQuadCoord - 0.5) * uQuadSizePx;
                vec2 halfSize = uQuadSizePx * 0.5;
                float dist = roundedBoxSdf(pPx, halfSize, uCornerRadiusPx);

                // Anti-aliased outer alpha mask
                float alpha = 1.0 - smoothstep(-1.0, 1.0, dist);
                if (alpha <= 0.001) {
                    discard;
                }

                // Inner hairline Leica-style border
                float borderMix = 0.0;
                if (uBorderWidthPx > 0.5) {
                    borderMix = smoothstep(-uBorderWidthPx - 1.0, -uBorderWidthPx + 0.5, dist);
                }

                vec3 rgb = mix(camColor.rgb, uBorderColor.rgb, borderMix * uBorderColor.a);
                gl_FragColor = vec4(rgb, alpha);
            }
        """

        private const val SOLID_VERTEX_SHADER = """
            attribute vec4 aPosition;
            void main() {
                gl_Position = aPosition;
            }
        """

        private const val SOLID_FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 uColor;
            void main() {
                gl_FragColor = uColor;
            }
        """
    }
}
