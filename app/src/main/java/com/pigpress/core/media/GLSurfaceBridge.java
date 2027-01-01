package com.pigpress.core.media;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * OpenGL 中间层 — 解决解码器与编码器 Surface 直连不兼容问题
 *
 * 数据流: 解码器 → SurfaceTexture → GL 渲染 → 编码器 InputSurface
 *
 * 原理:
 * 1. 解码器输出到 SurfaceTexture (由 GL 外部纹理支撑)
 * 2. updateTexImage() 将解码帧拉入 GL 纹理
 * 3. GL 着色器将纹理绘制到编码器的输入 Surface (通过 EGL 窗口)
 * 4. eglSwapBuffers() 提交帧给编码器, 同时设置 PTS
 *
 * 这绕过了解码器→编码器的直接 Surface 连接，兼容所有解码器/编码器组合。
 * 例如 OPPO 的 AVC 解码器 → AV1 编码器直连会丢帧，通过 GL 中间层可正常工作。
 */
public class GLSurfaceBridge {

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int glProgram = 0;
    private int textureId = 0;
    private SurfaceTexture surfaceTexture = null;
    private Surface decoderSurface = null;

    private final int width;
    private final int height;

    // Shader attribute/uniform locations
    private int aPositionLoc;
    private int aTexCoordLoc;
    private int uSTMatrixLoc;
    private int sTexLoc;

    // Vertex data
    private final FloatBuffer vertexBuffer;
    private final FloatBuffer texBuffer;

    // SurfaceTexture transform matrix (per-frame)
    private final float[] stMatrix = new float[16];

    // Frame synchronization
    private final Object frameLock = new Object();
    private boolean frameAvailable = false;

    // Full-screen triangle strip: 4 vertices, 2 components (x,y)
    private static final float[] VERTEX_DATA = {
        -1.0f, -1.0f,   // bottom-left
         1.0f, -1.0f,   // bottom-right
        -1.0f,  1.0f,   // top-left
         1.0f,  1.0f,   // top-right
    };

    // Identity texture coords — SurfaceTexture transform handles orientation/flip
    private static final float[] TEX_DATA = {
        0.0f, 0.0f,
        1.0f, 0.0f,
        0.0f, 1.0f,
        1.0f, 1.0f,
    };

    // Vertex shader: apply SurfaceTexture transform matrix to texture coordinates
    private static final String VERTEX_SHADER =
        "attribute vec4 aPosition;\n" +
        "attribute vec4 aTexCoord;\n" +
        "varying vec2 vTexCoord;\n" +
        "uniform mat4 uSTMatrix;\n" +
        "void main() {\n" +
        "    vTexCoord = (uSTMatrix * aTexCoord).xy;\n" +
        "    gl_Position = aPosition;\n" +
        "}\n";

    // Fragment shader: sample OES external texture (from SurfaceTexture)
    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vTexCoord;\n" +
        "uniform samplerExternalOES sTex;\n" +
        "void main() {\n" +
        "    gl_FragColor = texture2D(sTex, vTexCoord);\n" +
        "}\n";

    @SuppressWarnings("deprecation")
    public GLSurfaceBridge(Surface encoderInputSurface, int width, int height) {
        this.width = width;
        this.height = height;

        vertexBuffer = ByteBuffer.allocateDirect(VERTEX_DATA.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        vertexBuffer.put(VERTEX_DATA).position(0);

        texBuffer = ByteBuffer.allocateDirect(TEX_DATA.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        texBuffer.put(TEX_DATA).position(0);

        initEGL(encoderInputSurface);
        initGL();
    }

    private void initEGL(Surface encoderSurface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("eglGetDisplay failed");
        }

        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new RuntimeException("eglInitialize failed");
        }

        // EGL config — EGL_RECORDABLE_ANDROID is needed for encoder input Surface
        int[] configAttribs = {
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE,   8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE,  8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGLExt.EGL_RECORDABLE_ANDROID, EGL14.EGL_TRUE,
            EGL14.EGL_NONE
        };

        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0);
        if (numConfigs[0] == 0) {
            // Fallback: some devices don't support EGL_RECORDABLE_ANDROID
            int[] fallbackAttribs = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE,   8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE,  8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            };
            EGL14.eglChooseConfig(eglDisplay, fallbackAttribs, 0, configs, 0, 1, numConfigs, 0);
            if (numConfigs[0] == 0) {
                throw new RuntimeException("Unable to find suitable EGL config");
            }
        }
        EGLConfig eglConfig = configs[0];

        // GLES 2.0 context
        int[] contextAttribs = {
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig,
                EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed: 0x" +
                    Integer.toHexString(EGL14.eglGetError()));
        }

        // EGL window surface backed by the encoder's input Surface
        int[] surfaceAttribs = { EGL14.EGL_NONE };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig,
                encoderSurface, surfaceAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new RuntimeException("eglCreateWindowSurface failed: 0x" +
                    Integer.toHexString(EGL14.eglGetError()));
        }

        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
    }

    private void initGL() {
        // --- Create GL texture for SurfaceTexture (external OES) ---
        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        textureId = textures[0];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        // --- Create SurfaceTexture backed by the GL texture ---
        surfaceTexture = new SurfaceTexture(textureId);
        surfaceTexture.setDefaultBufferSize(width, height);
        surfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                frameAvailable = true;
                frameLock.notifyAll();
            }
        });

        // Decoder writes to this Surface; SurfaceTexture receives the frames
        decoderSurface = new Surface(surfaceTexture);

        // --- Compile shaders and link program ---
        int vs = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);

        glProgram = GLES20.glCreateProgram();
        GLES20.glAttachShader(glProgram, vs);
        GLES20.glAttachShader(glProgram, fs);
        GLES20.glLinkProgram(glProgram);

        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(glProgram, GLES20.GL_LINK_STATUS, linkStatus, 0);
        if (linkStatus[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(glProgram);
            GLES20.glDeleteProgram(glProgram);
            throw new RuntimeException("Could not link GL program: " + log);
        }

        aPositionLoc = GLES20.glGetAttribLocation(glProgram, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(glProgram, "aTexCoord");
        uSTMatrixLoc = GLES20.glGetUniformLocation(glProgram, "uSTMatrix");
        sTexLoc = GLES20.glGetUniformLocation(glProgram, "sTex");
    }

    private int loadShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Could not compile " +
                    (type == GLES20.GL_VERTEX_SHADER ? "vertex" : "fragment") +
                    " shader: " + log);
        }
        return shader;
    }

    /** Returns the Surface that the decoder should output to. */
    public Surface getDecoderSurface() {
        return decoderSurface;
    }

    /**
     * Wait for a frame from the decoder, render it to the encoder's Surface.
     * Called after decoder.releaseOutputBuffer(index, true).
     *
     * @param ptsUs presentation timestamp in microseconds (from decoder BufferInfo)
     * @return true if frame was rendered successfully, false on timeout
     */
    public boolean awaitAndRender(long ptsUs) {
        // --- Wait for onFrameAvailable callback ---
        synchronized (frameLock) {
            long deadline = System.currentTimeMillis() + 2000; // 2s timeout
            while (!frameAvailable) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return false;
                try {
                    frameLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            frameAvailable = false;
        }

        // --- Pull the decoded frame into the GL texture ---
        surfaceTexture.updateTexImage();
        surfaceTexture.getTransformMatrix(stMatrix);

        // --- Set presentation timestamp (μs → ns) for the encoder ---
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L);

        // --- Render ---
        GLES20.glUseProgram(glProgram);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        // SurfaceTexture.updateTexImage() has already bound the texture to
        // GL_TEXTURE_EXTERNAL_OES on the active texture unit
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniform1i(sTexLoc, 0);

        // Apply SurfaceTexture transform (handles rotation/flip from decoder)
        GLES20.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0);

        // Vertex positions (full-screen quad)
        GLES20.glEnableVertexAttribArray(aPositionLoc);
        vertexBuffer.position(0);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer);

        // Texture coordinates
        GLES20.glEnableVertexAttribArray(aTexCoordLoc);
        texBuffer.position(0);
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texBuffer);

        // Draw triangle strip (4 vertices = 2 triangles = full screen)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        GLES20.glDisableVertexAttribArray(aTexCoordLoc);

        // --- Submit the frame to the encoder's input Surface ---
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);

        return true;
    }

    /**
     * Release all GL/EGL resources.
     * Does NOT release the encoder input Surface (caller's responsibility).
     */
    public void release() {
        if (decoderSurface != null) {
            try { decoderSurface.release(); } catch (Throwable ignored) {}
            decoderSurface = null;
        }
        if (surfaceTexture != null) {
            try { surfaceTexture.release(); } catch (Throwable ignored) {}
            surfaceTexture = null;
        }
        if (glProgram != 0) {
            GLES20.glDeleteProgram(glProgram);
            glProgram = 0;
        }
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
            textureId = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }
}
