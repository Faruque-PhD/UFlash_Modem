package com.uflash.probe

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Camera2's constrained high-speed sessions (>30 fps) reject YUV ImageReader surfaces. They only
 * accept preview surfaces (SurfaceView / SurfaceTexture) or encoder surfaces. This class wraps a
 * SurfaceTexture in an offscreen GL context, renders each camera frame into an RGBA framebuffer,
 * and reads the pixels back so the existing rolling-shutter analyser can be reused.
 */
class GlFrameReader(
    val width: Int,
    val height: Int,
    private val handler: Handler,
    private val onFrame: (ByteBuffer, Long) -> Unit,
    private val previewOnly: Boolean = false
) {
    private lateinit var display: EGLDisplay
    private lateinit var context: EGLContext
    private lateinit var dummySurface: EGLSurface
    private var externalTex = 0
    private var fboTex = 0
    private var fbo = 0
    private var program = 0
    private var quadBuf = 0
    private var positionLoc = 0
    private var texLoc = 0
    private val pixels = ByteBuffer.allocateDirect(width * height * 4)

    val surfaceTexture: SurfaceTexture
    val surface: Surface

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val nConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, nConfigs, 0) && nConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val config = configs[0]!!
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        dummySurface = EGL14.eglCreatePbufferSurface(
            display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent()

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        externalTex = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glGenTextures(1, tex, 0)
        fboTex = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        fbo = fbos[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0
        )
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
            "FBO incomplete"
        }

        program = buildProgram()
        positionLoc = GLES20.glGetAttribLocation(program, "aPos")
        texLoc = GLES20.glGetUniformLocation(program, "uTex")
        val buffers = IntArray(1)
        GLES20.glGenBuffers(1, buffers, 0)
        quadBuf = buffers[0]
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            QUAD.size * 4,
            ByteBuffer.allocateDirect(QUAD.size * 4).asFloatBuffer().put(QUAD).apply { position(0) },
            GLES20.GL_STATIC_DRAW
        )

        surfaceTexture = SurfaceTexture(externalTex)
        surfaceTexture.setDefaultBufferSize(width, height)
        surface = Surface(surfaceTexture)
        if (!previewOnly) {
            surfaceTexture.setOnFrameAvailableListener({ st ->
                makeCurrent()
                st.updateTexImage()
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glViewport(0, 0, width, height)
                GLES20.glUseProgram(program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTex)
                GLES20.glUniform1i(texLoc, 0)
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf)
                GLES20.glEnableVertexAttribArray(positionLoc)
                GLES20.glVertexAttribPointer(positionLoc, 2, GLES20.GL_FLOAT, false, 0, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                pixels.clear()
                GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                onFrame(pixels, st.timestamp)
            }, handler)
        }
        // The context is created on the caller thread. Release it there so the listener thread
        // can make it current; EGL allows a context to be current on only one thread at a time.
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    }

    private fun makeCurrent() {
        EGL14.eglMakeCurrent(display, dummySurface, dummySurface, context)
    }

    fun release() {
        try { surfaceTexture.setOnFrameAvailableListener(null) } catch (_: Exception) {}
        try { surface.release() } catch (_: Exception) {}
        try { surfaceTexture.release() } catch (_: Exception) {}
        makeCurrent()
        if (quadBuf != 0) GLES20.glDeleteBuffers(1, intArrayOf(quadBuf), 0)
        if (program != 0) GLES20.glDeleteProgram(program)
        if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (externalTex != 0) GLES20.glDeleteTextures(1, intArrayOf(externalTex), 0)
        if (fboTex != 0) GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, dummySurface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }

    companion object {
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

        private fun buildProgram(): Int {
            val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER)
            GLES20.glShaderSource(vs, """
                attribute vec2 aPos;
                varying vec2 vTex;
                void main() {
                    vTex = (aPos + 1.0) * 0.5;
                    gl_Position = vec4(aPos, 0.0, 1.0);
                }
            """.trimIndent())
            GLES20.glCompileShader(vs)
            val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER)
            GLES20.glShaderSource(fs, """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTex;
                varying vec2 vTex;
                void main() { gl_FragColor = texture2D(uTex, vTex); }
            """.trimIndent())
            GLES20.glCompileShader(fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, vs)
            GLES20.glAttachShader(p, fs)
            GLES20.glLinkProgram(p)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return p
        }
    }
}
