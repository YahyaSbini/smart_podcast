package com.podcastcam.app.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import com.podcastcam.app.model.NormalizedBounds
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import kotlin.math.roundToInt

internal class GlCropRenderer(
    private val animator: CropAnimator,
    private val onError: (Throwable) -> Unit,
    private val onPreviewCrop: (NormalizedBounds) -> Unit,
) {
    private val thread = HandlerThread("PodcastCam-GL").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { command -> handler.post(command) }
    private var released = false
    private var setupMode = true

    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var parkingSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null
    private var program = 0
    private var position = 0
    private var cropUniform = 0
    private var textureMatrixUniform = 0

    private val inputs = mutableSetOf<Input>()
    private var activeInput: Input? = null
    private var preview = EGL14.EGL_NO_SURFACE
    private var previewCrop: NormalizedBounds? = null
    private var encoder: EncoderOutput? = null
    private val dimension = IntArray(1)
    private val cameraTransform = FloatArray(16)
    private val samplingTransform = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(8 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).apply { position(0) }

    fun provideCameraSurface(request: SurfaceRequest, sensorOrientation: Int, frontFacing: Boolean) {
        if (!handler.post {
                if (released) {
                    request.willNotProvideSurface()
                    return@post
                }
                var input: Input? = null
                try {
                    initialize()
                    val newInput = createInput(request.resolution)
                    input = newInput
                    inputs.add(newInput)
                    activeInput = newInput
                    request.setTransformationInfoListener(executor) {
                        setInputTransform(newInput, it, sensorOrientation, frontFacing)
                    }
                    request.provideSurface(newInput.surface, executor) {
                        request.clearTransformationInfoListener()
                        closeInput(newInput)
                    }
                } catch (error: RuntimeException) {
                    request.clearTransformationInfoListener()
                    input?.let(::closeInput)
                    request.willNotProvideSurface()
                    onError(error)
                }
            }
        ) request.willNotProvideSurface()
    }

    fun setPreviewSurface(surface: Surface?) {
        if (surface == null) {
            // SurfaceHolder may destroy the native window as soon as its callback returns.
            val detached = CountDownLatch(1)
            if (handler.post {
                    try {
                        destroyPreview()
                    } finally {
                        detached.countDown()
                    }
                }
            ) {
                var interrupted = false
                while (true) {
                    try {
                        detached.await()
                        break
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
            return
        }
        handler.post {
            if (released) return@post
            destroyPreview()
            try {
                preview = createWindowSurface(surface)
            } catch (error: RuntimeException) {
                onError(error)
            }
        }
    }

    fun setSetupMode(enabled: Boolean) {
        handler.post { setupMode = enabled }
    }

    fun attachEncoder(surface: Surface, startNanos: Long, onFailure: (Throwable) -> Unit) {
        if (!handler.post {
                try {
                    check(!released && encoder == null) { "Renderer cannot attach an encoder" }
                    encoder = EncoderOutput(createWindowSurface(surface), startNanos, onFailure)
                } catch (error: RuntimeException) {
                    onFailure(error)
                }
            }
        ) onFailure(IllegalStateException("Renderer is closed"))
    }

    fun detachEncoder(onDetached: () -> Unit) {
        if (!handler.post {
                try {
                    destroyEncoder()
                } finally {
                    onDetached()
                }
            }
        ) onDetached()
    }

    fun release() {
        handler.post {
            released = true
            destroyPreview()
            destroyEncoder()
            if (inputs.isEmpty()) finishRelease()
        }
    }

    private fun createInput(size: Size): Input {
        makeCurrent(parkingSurface)
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        val name = names[0]
        check(name != 0) { "Cannot allocate camera texture" }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name)
        for (parameter in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) {
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, parameter, GLES20.GL_LINEAR)
        }
        for (parameter in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) {
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, parameter, GLES20.GL_CLAMP_TO_EDGE)
        }
        var texture: SurfaceTexture? = null
        var surface: Surface? = null
        try {
            val cameraTexture = SurfaceTexture(name)
            texture = cameraTexture
            cameraTexture.setDefaultBufferSize(size.width, size.height)
            val cameraSurface = Surface(cameraTexture)
            surface = cameraSurface
            val input = Input(size, name, cameraTexture, cameraSurface)
            cameraTexture.setOnFrameAvailableListener({ renderFrame(input) }, handler)
            return input
        } catch (error: RuntimeException) {
            surface?.release()
            texture?.release()
            GLES20.glDeleteTextures(1, names, 0)
            throw error
        }
    }

    private fun closeInput(input: Input) {
        if (!inputs.remove(input)) return
        if (activeInput === input) activeInput = null
        input.texture.setOnFrameAvailableListener(null)
        input.surface.release()
        input.texture.release()
        GLES20.glDeleteTextures(1, intArrayOf(input.textureId), 0)
        if (released && inputs.isEmpty()) finishRelease()
    }

    private fun setInputTransform(
        input: Input,
        info: SurfaceRequest.TransformationInfo,
        sensorOrientation: Int,
        frontFacing: Boolean,
    ) {
        val rect = info.cropRect
        if (rect.isEmpty) return
        val rotation = info.rotationDegrees
        val swapped = rotation % 180 != 0
        val orientedWidth = if (swapped) rect.height() else rect.width()
        val orientedHeight = if (swapped) rect.width() else rect.height()
        val inputAspect = orientedWidth.toFloat() / orientedHeight
        val fitWidth = minOf(1f, ASPECT / inputAspect)
        val fitHeight = minOf(1f, inputAspect / ASPECT)

        // Cancel producer orientation but retain its actual buffer inset and sampling transform.
        val producer = FloatArray(16)
        Matrix.setIdentityM(producer, 0)
        Matrix.translateM(producer, 0, 0f, 1f, 0f)
        Matrix.scaleM(producer, 0, 1f, -1f, 1f)
        if (info.hasCameraTransform()) {
            rotateCentered(producer, sensorOrientation)
            if (frontFacing) mirrorX(producer)
        }
        val inverse = FloatArray(16)
        check(Matrix.invertM(inverse, 0, producer, 0))

        val desired = FloatArray(16)
        Matrix.setIdentityM(desired, 0)
        Matrix.translateM(desired, 0, 0f, 1f, 0f)
        Matrix.scaleM(desired, 0, 1f, -1f, 1f)
        Matrix.translateM(
            desired, 0, rect.left.toFloat() / input.size.width,
            (input.size.height - rect.bottom).toFloat() / input.size.height, 0f,
        )
        Matrix.scaleM(
            desired, 0, rect.width().toFloat() / input.size.width,
            rect.height().toFloat() / input.size.height, 1f,
        )
        rotateCentered(desired, rotation)
        if (info.isMirroring) mirrorX(desired)
        Matrix.translateM(desired, 0, (1f - fitWidth) / 2f, (1f - fitHeight) / 2f, 0f)
        Matrix.scaleM(desired, 0, fitWidth, fitHeight, 1f)
        input.transform = FloatArray(16).also { Matrix.multiplyMM(it, 0, inverse, 0, desired, 0) }
    }

    private fun renderFrame(input: Input) {
        if (released || input !in inputs) return
        try {
            makeCurrent(parkingSurface)
            input.texture.updateTexImage()
            val transform = input.transform ?: return
            if (activeInput !== input) return
            input.texture.getTransformMatrix(cameraTransform)
            Matrix.multiplyMM(samplingTransform, 0, cameraTransform, 0, transform, 0)
            val now = System.nanoTime()
            val bounds = animator.cropAt(now).toNormalizedBounds()
            if (preview != EGL14.EGL_NO_SURFACE) {
                try {
                    val displayedCrop = if (setupMode) WIDE else bounds
                    draw(input, preview, displayedCrop, null)
                    if (previewCrop != displayedCrop) {
                        previewCrop = displayedCrop
                        onPreviewCrop(displayedCrop)
                    }
                } catch (error: RuntimeException) {
                    destroyPreview()
                    onError(error)
                }
            }
            encoder?.let { output ->
                val elapsed = output.presentationTime(input, input.texture.timestamp, now)
                // Ignore faster preview frames while allowing small 30 fps delivery jitter.
                if (elapsed >= 0 && elapsed - output.lastFrameNanos >= 30_000_000L) {
                    try {
                        draw(input, output.surface, bounds, elapsed)
                        output.lastFrameNanos = elapsed
                    } catch (error: RuntimeException) {
                        destroyEncoder()
                        output.onFailure(error)
                    }
                }
            }
        } catch (error: RuntimeException) {
            activeInput = null
            input.texture.setOnFrameAvailableListener(null)
            val output = encoder
            destroyEncoder()
            if (output == null) onError(error) else output.onFailure(error)
        }
    }

    private fun draw(input: Input, output: EGLSurface, bounds: NormalizedBounds, timestamp: Long?) {
        makeCurrent(output)
        val width = if (timestamp != null) PodcastRecorder.WIDTH else query(output, EGL14.EGL_WIDTH)
        val height = if (timestamp != null) PodcastRecorder.HEIGHT else query(output, EGL14.EGL_HEIGHT)
        val videoWidth = minOf(width, (height * ASPECT).roundToInt())
        val videoHeight = minOf(height, (width / ASPECT).roundToInt())
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport((width - videoWidth) / 2, (height - videoHeight) / 2, videoWidth, videoHeight)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glUniform4f(cropUniform, bounds.left, bounds.top, bounds.right, bounds.bottom)
        GLES20.glUniformMatrix4fv(textureMatrixUniform, 1, false, samplingTransform, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (timestamp != null) {
            eglCheck(EGLExt.eglPresentationTimeANDROID(display, output, timestamp), "set presentation time")
        }
        eglCheck(EGL14.eglSwapBuffers(display, output), "swap buffers")
    }

    private fun initialize() {
        if (program != 0) return
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            eglCheck(display != EGL14.EGL_NO_DISPLAY, "get display")
            eglCheck(EGL14.eglInitialize(display, null, 0, null, 0), "initialize")
            val choices = arrayOfNulls<EGLConfig>(1)
            eglCheck(EGL14.eglChooseConfig(
                display, intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                    EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
                ), 0, choices, 0, choices.size, dimension, 0,
            ) && dimension[0] > 0, "choose recordable config")
            config = choices[0]
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            eglCheck(context != EGL14.EGL_NO_CONTEXT, "create context")
            parkingSurface = EGL14.eglCreatePbufferSurface(
                display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            eglCheck(parkingSurface != EGL14.EGL_NO_SURFACE, "create pbuffer")
            makeCurrent(parkingSurface)
            program = createProgram()
            position = GLES20.glGetAttribLocation(program, "aPosition")
            cropUniform = GLES20.glGetUniformLocation(program, "uCrop")
            textureMatrixUniform = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        } catch (error: RuntimeException) {
            destroyEgl()
            throw error
        }
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        initialize()
        val window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        eglCheck(window != EGL14.EGL_NO_SURFACE, "create window surface")
        return window
    }

    private fun makeCurrent(surface: EGLSurface) {
        eglCheck(EGL14.eglMakeCurrent(display, surface, surface, context), "make context current")
    }

    private fun query(surface: EGLSurface, attribute: Int): Int {
        eglCheck(EGL14.eglQuerySurface(display, surface, attribute, dimension, 0), "query surface")
        return dimension[0]
    }

    private fun destroyPreview() {
        destroyWindow(preview)
        preview = EGL14.EGL_NO_SURFACE
        previewCrop = null
    }

    private fun destroyEncoder() {
        encoder?.let { destroyWindow(it.surface) }
        encoder = null
    }

    private fun destroyWindow(surface: EGLSurface) {
        if (surface == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(display, parkingSurface, parkingSurface, context)
        EGL14.eglDestroySurface(display, surface)
    }

    private fun finishRelease() {
        destroyEgl()
        thread.quitSafely()
    }

    private fun destroyEgl() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (program != 0) GLES20.glDeleteProgram(program)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (parkingSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, parkingSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        parkingSurface = EGL14.EGL_NO_SURFACE
        config = null
        program = 0
    }

    private fun createProgram(): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        try {
            val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
            try {
                val linked = GLES20.glCreateProgram()
                GLES20.glAttachShader(linked, vertex)
                GLES20.glAttachShader(linked, fragment)
                GLES20.glLinkProgram(linked)
                GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, dimension, 0)
                if (dimension[0] == 0) {
                    val error = GLES20.glGetProgramInfoLog(linked)
                    GLES20.glDeleteProgram(linked)
                    error("Cannot link crop program: $error")
                }
                return linked
            } finally {
                GLES20.glDeleteShader(fragment)
            }
        } finally {
            GLES20.glDeleteShader(vertex)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, dimension, 0)
        if (dimension[0] == 0) {
            val error = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Cannot compile crop shader: $error")
        }
        return shader
    }

    private fun eglCheck(result: Boolean, operation: String) {
        check(result) { "EGL could not $operation (0x${EGL14.eglGetError().toString(16)})" }
    }

    private fun rotateCentered(matrix: FloatArray, degrees: Int) {
        Matrix.translateM(matrix, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(matrix, 0, degrees.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(matrix, 0, -0.5f, -0.5f, 0f)
    }

    private fun mirrorX(matrix: FloatArray) {
        Matrix.translateM(matrix, 0, 1f, 0f, 0f)
        Matrix.scaleM(matrix, 0, -1f, 1f, 1f)
    }

    private class Input(val size: Size, val textureId: Int, val texture: SurfaceTexture, val surface: Surface) {
        var transform: FloatArray? = null
    }

    private class EncoderOutput(val surface: EGLSurface, val startNanos: Long, val onFailure: (Throwable) -> Unit) {
        var lastFrameNanos = -30_000_000L
        private var cameraInput: Input? = null
        private var cameraEpoch = 0L
        private var recordingOffset = 0L

        fun presentationTime(input: Input, cameraTime: Long, now: Long): Long {
            if (cameraTime <= 0) return now - startNanos
            if (cameraInput !== input || cameraTime < cameraEpoch) {
                cameraInput = input
                cameraEpoch = cameraTime
                recordingOffset = now - startNanos
            }
            return recordingOffset + cameraTime - cameraEpoch
        }
    }

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val ASPECT = 16f / 9f
        val WIDE = NormalizedBounds(0f, 0f, 1f, 1f)
        const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            uniform vec4 uCrop;
            uniform mat4 uTextureMatrix;
            varying mediump vec2 vUv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vec2 image = vec2(aPosition.x + 1.0, 1.0 - aPosition.y) * 0.5;
                vec2 crop = mix(uCrop.xy, uCrop.zw, image);
                vUv = (uTextureMatrix * vec4(crop.x, 1.0 - crop.y, 0.0, 1.0)).xy;
            }
        """
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying mediump vec2 vUv;
            void main() { gl_FragColor = texture2D(uTexture, vUv); }
        """
    }
}
