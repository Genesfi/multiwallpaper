package gustian.multiwallpaper.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Dedicated OpenGL ES 2.0 renderer for Video Live Wallpaper.
 * Runs entirely on a background HandlerThread to ensure the Main UI Thread is 100% free,
 * eliminating "too many frames / skipped frames" warnings.
 *
 * Features:
 * - Decoupled sensor updates (sensor updates coordinates, rendering paces with video frames)
 * - Motion / Tilt Parallax with zoom slack so edges never expose black borders
 * - Instant poster bitmap support to completely eliminate black screens during startup/preview
 */
class VideoParallaxRenderer(
    private val onSurfaceReadyListener: (Surface) -> Unit
) {

    private val tag = "VideoParallaxRenderer"

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    // EGL objects
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null

    // Textures & Surface
    private var videoTextureId = 0
    private var posterTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var outputSurface: Surface? = null
    private var surfaceHolder: SurfaceHolder? = null

    // GL Program & attributes
    private var oesProgram = 0
    private var posterProgram = 0
    private var aPositionHandle = 0
    private var aTexCoordHandle = 0
    private var uMVPMatrixHandle = 0
    private var uSTMatrixHandle = 0
    private var uSamplerHandle = 0

    private var posterPositionHandle = 0
    private var posterTexCoordHandle = 0
    private var posterMVPMatrixHandle = 0
    private var posterSamplerHandle = 0

    // Dimensions
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var videoWidth = 0
    private var videoHeight = 0

    // Tilt & Parallax state (accessed across threads via volatile)
    @Volatile private var currentRoll = 0f
    @Volatile private var currentPitch = 0f
    @Volatile private var parallaxStrength = 0.5f

    // Frame state
    @Volatile private var hasReceivedVideoFrame = false
    @Volatile private var isNewFrameAvailable = false
    @Volatile private var isPaused = false
    private var pendingPosterBitmap: Bitmap? = null

    // Matrices & Buffers
    private val mvpMatrix = FloatArray(16)
    private val stMatrix = FloatArray(16)
    private val vertexBuffer: FloatBuffer
    private val texCoordBuffer: FloatBuffer
    private val posterTexBuffer: FloatBuffer

    companion object {
        // Full screen quad (-1 to 1)
        private val VERTICES = floatArrayOf(
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
        )

        // Texture coordinates (0 to 1)
        private val TEX_COORDS = floatArrayOf(
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
        )

        // Poster texture coords (flipped vertically for standard 2D bitmaps)
        private val POSTER_TEX_COORDS = floatArrayOf(
            0.0f, 1.0f,
            1.0f, 1.0f,
            0.0f, 0.0f,
            1.0f, 0.0f
        )

        private const val VERTEX_SHADER_OES = """
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """

        private const val VERTEX_SHADER_POSTER = """
            uniform mat4 uMVPMatrix;
            attribute vec4 aPosition;
            attribute vec2 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = aTextureCoord;
            }
        """

        private const val FRAGMENT_SHADER_POSTER = """
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """
    }

    init {
        Matrix.setIdentityM(stMatrix, 0)
        Matrix.setIdentityM(mvpMatrix, 0)

        vertexBuffer = ByteBuffer.allocateDirect(VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(VERTICES)
        vertexBuffer.position(0)

        texCoordBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(TEX_COORDS)
        texCoordBuffer.position(0)

        posterTexBuffer = ByteBuffer.allocateDirect(POSTER_TEX_COORDS.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(POSTER_TEX_COORDS)
        posterTexBuffer.position(0)
    }

    /**
     * Start the renderer on a background thread.
     */
    fun start(
        holder: SurfaceHolder, 
        width: Int, 
        height: Int, 
        poster: Bitmap? = null,
        initialVideoWidth: Int = 0,
        initialVideoHeight: Int = 0
    ) {
        this.surfaceHolder = holder
        this.surfaceWidth = width
        this.surfaceHeight = height
        this.pendingPosterBitmap = poster
        this.videoWidth = initialVideoWidth
        this.videoHeight = initialVideoHeight
        this.hasReceivedVideoFrame = false
        this.isNewFrameAvailable = false

        if (renderThread == null) {
            val thread = HandlerThread("VideoParallaxGLThread").apply { start() }
            renderThread = thread
            renderHandler = Handler(thread.looper)
        }

        renderHandler?.post {
            initGL(holder)
        }
    }

    /**
     * Update surface dimensions when orientation or size changes.
     */
    fun updateSurface(holder: SurfaceHolder, width: Int, height: Int) {
        this.surfaceHolder = holder
        this.surfaceWidth = width
        this.surfaceHeight = height

        renderHandler?.post {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && holder.surface.isValid) {
                destroyEGLSurface()
                createEGLSurface(holder)
                GLES20.glViewport(0, 0, width, height)
                drawFrame()
            }
        }
    }

    /**
     * Prepare renderer for a new video without destroying the OpenGL context or Surface.
     * If a poster is provided, it is shown immediately until the first video frame arrives.
     * If no poster is provided, the current video frame remains visible until the new video starts.
     */
    fun resetForNewVideo(poster: Bitmap? = null, initialWidth: Int = 0, initialHeight: Int = 0) {
        if (initialWidth > 0 && initialHeight > 0) {
            this.videoWidth = initialWidth
            this.videoHeight = initialHeight
        }
        if (poster != null && !poster.isRecycled) {
            this.pendingPosterBitmap = poster
            this.hasReceivedVideoFrame = false
            renderHandler?.post {
                uploadPosterBitmap(poster)
                drawFrame()
            }
        }
    }

    /**
     * Set a poster bitmap for instant display before first video frame decodes.
     */
    fun setPosterBitmap(bitmap: Bitmap?) {
        resetForNewVideo(bitmap, 0, 0)
    }

    /**
     * Update video dimensions to calculate correct aspect ratio and prevent squishing (gepeng).
     */
    fun setVideoDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (this.videoWidth == width && this.videoHeight == height) return
        this.videoWidth = width
        this.videoHeight = height
        renderHandler?.post {
            drawFrame()
        }
    }

    /**
     * Lightweight sensor updates (does not force an immediate render if video is playing,
     * so it never chokes the system or drops frames).
     */
    fun updateOffsets(roll: Float, pitch: Float, strength: Float) {
        currentRoll = roll
        currentPitch = pitch
        parallaxStrength = strength

        // If video is paused or waiting for first frame, redraw poster with new tilt
        if (isPaused || !hasReceivedVideoFrame) {
            renderHandler?.post {
                drawFrame()
            }
        }
    }

    fun pause() {
        isPaused = true
    }

    fun resume() {
        isPaused = false
        renderHandler?.post {
            checkAndRecoverEGLSurface(forceRecreate = true)
            val st = surfaceTexture
            if (st != null) {
                try {
                    st.updateTexImage()
                    st.getTransformMatrix(stMatrix)
                    hasReceivedVideoFrame = true
                    isNewFrameAvailable = false
                } catch (_: Exception) {}
            }
            drawFrame()
        }
    }

    private fun checkAndRecoverEGLSurface(forceRecreate: Boolean = false) {
        val holder = surfaceHolder ?: return
        if (!holder.surface.isValid || eglDisplay == EGL14.EGL_NO_DISPLAY) return

        if (forceRecreate || eglSurface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            Log.d(tag, "Recreating EGL surface on resume/recovery (force=$forceRecreate)")
            destroyEGLSurface()
            createEGLSurface(holder)
        }
    }

    /**
     * Release all GL and EGL resources.
     */
    fun release() {
        val handler = renderHandler
        val thread = renderThread
        renderHandler = null
        renderThread = null

        handler?.post {
            destroyGL()
            thread?.quitSafely()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Private GL & EGL Methods (executed on renderHandler)
    // ---------------------------------------------------------------------------------------------

    private fun initGL(holder: SurfaceHolder) {
        if (!holder.surface.isValid) {
            Log.w(tag, "initGL: SurfaceHolder.surface is not valid")
            return
        }

        // 1. Initialize EGL Display
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            Log.e(tag, "eglGetDisplay failed")
            return
        }

        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            Log.e(tag, "eglInitialize failed")
            return
        }

        // 2. Choose Config
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] == 0) {
            Log.e(tag, "eglChooseConfig failed")
            return
        }
        eglConfig = configs[0]

        // 3. Create Context
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            Log.e(tag, "eglCreateContext failed")
            return
        }

        // 4. Create Window Surface
        if (!createEGLSurface(holder)) {
            return
        }

        // 5. Compile Shaders
        oesProgram = createProgram(VERTEX_SHADER_OES, FRAGMENT_SHADER_OES)
        aPositionHandle = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        aTexCoordHandle = GLES20.glGetAttribLocation(oesProgram, "aTextureCoord")
        uMVPMatrixHandle = GLES20.glGetUniformLocation(oesProgram, "uMVPMatrix")
        uSTMatrixHandle = GLES20.glGetUniformLocation(oesProgram, "uSTMatrix")
        uSamplerHandle = GLES20.glGetUniformLocation(oesProgram, "sTexture")

        posterProgram = createProgram(VERTEX_SHADER_POSTER, FRAGMENT_SHADER_POSTER)
        posterPositionHandle = GLES20.glGetAttribLocation(posterProgram, "aPosition")
        posterTexCoordHandle = GLES20.glGetAttribLocation(posterProgram, "aTextureCoord")
        posterMVPMatrixHandle = GLES20.glGetUniformLocation(posterProgram, "uMVPMatrix")
        posterSamplerHandle = GLES20.glGetUniformLocation(posterProgram, "sTexture")

        // 6. Generate Video Texture (OES)
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        videoTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // 7. Create SurfaceTexture and Output Surface
        val st = SurfaceTexture(videoTextureId)
        st.setOnFrameAvailableListener({
            renderHandler?.post {
                val sTex = surfaceTexture ?: return@post
                hasReceivedVideoFrame = true
                if (!isPaused) {
                    isNewFrameAvailable = true
                    drawFrame()
                } else {
                    try {
                        sTex.updateTexImage()
                        sTex.getTransformMatrix(stMatrix)
                        isNewFrameAvailable = false
                    } catch (_: Exception) {}
                }
            }
        }, renderHandler)
        surfaceTexture = st

        val surface = Surface(st)
        outputSurface = surface

        // 8. Upload initial poster bitmap if available
        uploadPosterBitmap(pendingPosterBitmap)
        if (posterTextureId != 0) {
            drawFrame()
        }

        // Notify caller that surface is ready for ExoPlayer
        onSurfaceReadyListener(surface)
    }

    private fun createEGLSurface(holder: SurfaceHolder): Boolean {
        if (!holder.surface.isValid) return false
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, holder.surface, surfaceAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(tag, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
            return false
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            Log.e(tag, "eglMakeCurrent failed: ${EGL14.eglGetError()}")
            return false
        }
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        return true
    }

    private fun destroyEGLSurface() {
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun uploadPosterBitmap(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        try {
            if (posterTextureId == 0) {
                val textures = IntArray(1)
                GLES20.glGenTextures(1, textures, 0)
                posterTextureId = textures[0]
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, posterTextureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

            if (videoWidth <= 0 || videoHeight <= 0) {
                videoWidth = bitmap.width
                videoHeight = bitmap.height
            }
        } catch (e: Exception) {
            Log.e(tag, "uploadPosterBitmap error", e)
        }
    }

    private fun computeMatrices(outMatrix: FloatArray) {
        val sW = if (surfaceWidth > 0) surfaceWidth.toFloat() else 1080f
        val sH = if (surfaceHeight > 0) surfaceHeight.toFloat() else 2400f
        val vW = if (videoWidth > 0) videoWidth.toFloat() else sW
        val vH = if (videoHeight > 0) videoHeight.toFloat() else sH

        val screenAspect = sW / sH
        val videoAspect = vW / vH

        var scaleX = 1.0f
        var scaleY = 1.0f

        // Center crop scaling
        if (videoAspect > screenAspect) {
            scaleX = videoAspect / screenAspect
        } else {
            scaleY = screenAspect / videoAspect
        }

        // Parallax zoom slack: 6% to 20% extra scale (+20% more range)
        // ensures no black borders when shifting
        val strength = parallaxStrength.coerceIn(0f, 1f)
        val zoomSlack = 1.06f + (strength * 0.15f)
        scaleX *= zoomSlack
        scaleY *= zoomSlack

        // Extra room available for movement (in NDC)
        val slackX = (scaleX - 1.0f).coerceAtLeast(0.02f)
        val slackY = (scaleY - 1.0f).coerceAtLeast(0.02f)

        // Translation based on sensor roll & pitch (+20% boost, much more responsive at 50% slider)
        val sensitivityBoost = 1.20f
        val rollFactor = (currentRoll / 7.5f).coerceIn(-1.5f, 1.5f)
        val pitchFactor = (currentPitch / 7.5f).coerceIn(-1.5f, 1.5f)

        val rawShiftX = rollFactor * slackX * strength * sensitivityBoost
        val rawShiftY = -pitchFactor * slackY * strength * sensitivityBoost

        val shiftX = rawShiftX.coerceIn(-slackX, slackX)
        val shiftY = rawShiftY.coerceIn(-slackY, slackY)

        Matrix.setIdentityM(outMatrix, 0)
        Matrix.translateM(outMatrix, 0, shiftX, shiftY, 0f)
        Matrix.scaleM(outMatrix, 0, scaleX, scaleY, 1f)
    }

    private fun drawFrame() {
        if (isPaused) return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) {
            checkAndRecoverEGLSurface(forceRecreate = true)
            if (eglSurface == EGL14.EGL_NO_SURFACE) return
        }

        try {
            if (hasReceivedVideoFrame) {
                // Render live video texture from ExoPlayer
                val st = surfaceTexture ?: return
                if (isNewFrameAvailable) {
                    isNewFrameAvailable = false
                    try {
                        st.updateTexImage()
                        st.getTransformMatrix(stMatrix)
                    } catch (e: Exception) {
                        Log.w(tag, "st.updateTexImage exception: ${e.message}")
                    }
                }

                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(oesProgram)

                computeMatrices(mvpMatrix)
                GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, mvpMatrix, 0)
                GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId)
                GLES20.glUniform1i(uSamplerHandle, 0)

                vertexBuffer.position(0)
                GLES20.glEnableVertexAttribArray(aPositionHandle)
                GLES20.glVertexAttribPointer(aPositionHandle, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer)

                texCoordBuffer.position(0)
                GLES20.glEnableVertexAttribArray(aTexCoordHandle)
                GLES20.glVertexAttribPointer(aTexCoordHandle, 2, GLES20.GL_FLOAT, false, 8, texCoordBuffer)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                GLES20.glDisableVertexAttribArray(aPositionHandle)
                GLES20.glDisableVertexAttribArray(aTexCoordHandle)

                // Once live video frames have taken over, poster texture can be cleaned up
                if (posterTextureId != 0) {
                    val tex = intArrayOf(posterTextureId)
                    GLES20.glDeleteTextures(1, tex, 0)
                    posterTextureId = 0
                    pendingPosterBitmap = null
                }
            } else if (posterTextureId != 0) {
                // Render poster placeholder while video is loading (Zero Black Screen)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(posterProgram)

                computeMatrices(mvpMatrix)
                GLES20.glUniformMatrix4fv(posterMVPMatrixHandle, 1, false, mvpMatrix, 0)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, posterTextureId)
                GLES20.glUniform1i(posterSamplerHandle, 0)

                vertexBuffer.position(0)
                GLES20.glEnableVertexAttribArray(posterPositionHandle)
                GLES20.glVertexAttribPointer(posterPositionHandle, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer)

                posterTexBuffer.position(0)
                GLES20.glEnableVertexAttribArray(posterTexCoordHandle)
                GLES20.glVertexAttribPointer(posterTexCoordHandle, 2, GLES20.GL_FLOAT, false, 8, posterTexBuffer)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                GLES20.glDisableVertexAttribArray(posterPositionHandle)
                GLES20.glDisableVertexAttribArray(posterTexCoordHandle)
            }

            val swapped = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            if (!swapped) {
                val error = EGL14.eglGetError()
                Log.w(tag, "eglSwapBuffers failed: 0x${Integer.toHexString(error)}")
                checkAndRecoverEGLSurface(forceRecreate = true)
            }
        } catch (e: Exception) {
            Log.e(tag, "drawFrame error", e)
        }
    }

    private fun destroyGL() {
        if (videoTextureId != 0) {
            val tex = intArrayOf(videoTextureId)
            GLES20.glDeleteTextures(1, tex, 0)
            videoTextureId = 0
        }
        if (posterTextureId != 0) {
            val tex = intArrayOf(posterTextureId)
            GLES20.glDeleteTextures(1, tex, 0)
            posterTextureId = 0
        }
        if (oesProgram != 0) {
            GLES20.glDeleteProgram(oesProgram)
            oesProgram = 0
        }
        if (posterProgram != 0) {
            GLES20.glDeleteProgram(posterProgram)
            posterProgram = 0
        }

        destroyEGLSurface()

        surfaceTexture?.release()
        surfaceTexture = null
        outputSurface?.release()
        outputSurface = null

        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            Log.e(tag, "Could not link program: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, shaderCode)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            Log.e(tag, "Could not compile shader $type: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
