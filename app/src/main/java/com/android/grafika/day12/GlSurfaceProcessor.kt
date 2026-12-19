package com.android.grafika.day12

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.android.grafika.day11.GlSurfaceProcessor
import com.android.grafika.gles.GlUtil
import java.util.concurrent.Executor

class GlSurfaceProcessor(
    private val context: Context
) : SurfaceProcessor {

    private val glThread = HandlerThread("CameraFilterGlThread").apply {
        start()
    }
    private val glHandler = Handler(glThread.looper)
    val executor: Executor = Executor { command ->
        glHandler.post(command)
    }
    private var shuttingDown = false
    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglConfig: EGLConfig? = null
    private var eglPbufferSurface: EGLSurface? = null
    private var program = 0
    private var positionHandle = 0
    private var textureCoordinationHandle = 0
    private var textureMatrixHandle = 0
    private var textureHandle = 0
    private var filterTypeHandle = 0
    private var intensityHandle = 0

    private var inputResources = mutableSetOf<InputResources>()
    private var outputResources = mutableSetOf<OutputResources>()
    private var currentInput: InputResources? = null
    private var currentOutput: OutputResources? = null
    private var framePending = false
    private var currentFilterType = FILTER_GRAYSCALE

    private var lutTextureId = 0
    private var lutTextureHandle = 0

    private val textureBuffer = GlUtil.createFloatBuffer(
        floatArrayOf(
            0f, 0f, // 左下
            1f, 0f, // 右下
            0f, 1f, // 左上
            1f, 1f  // 右上
        )
    )

    private val vertexBuffer = GlUtil.createFloatBuffer(
        floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )
    )

    private val inputMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)

    fun setFilter(filterType: Int) {
        glHandler.post {
            if (shuttingDown) return@post
            currentFilterType = filterType
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (shuttingDown) {
            request.willNotProvideSurface()
            return
        }

        ensureGlContext()

        val textureId = createExternalTexture()
        val surfaceTexture = SurfaceTexture(textureId)
        val resolution = request.resolution
        surfaceTexture.setDefaultBufferSize(
            resolution.width, resolution.height
        )
        val surface = Surface(surfaceTexture)
        val resources = InputResources(
            textureId = textureId,
            surfaceTexture = surfaceTexture,
            surface = surface
        )
        inputResources += resources
        currentInput = resources
        surfaceTexture.setOnFrameAvailableListener({
            framePending = true
            drawFrame()
        }, glHandler)
        request.provideSurface(surface, executor) { releaseInput(resources) }
        request.addRequestCancellationListener(executor) { releaseInput(resources) }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (shuttingDown) {
            surfaceOutput.close()
            return
        }

        ensureGlContext()

        var resources: OutputResources? = null
        val surface = surfaceOutput.getSurface(executor) { event ->
            if (event.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) {
                resources?.let {
                    releaseOutput(it)
                }
            }
        }
        val eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            eglConfig,
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE) {
            "创建 EGL Window Surface 失败：${eglError()}"
        }
        resources = OutputResources(surfaceOutput = surfaceOutput, eglSurface = eglSurface)
        outputResources += resources
        currentOutput = resources

        if (framePending) {
            drawFrame()
        }
    }

    private fun drawFrame() {
        if (!framePending) {
            return
        }
        val input = currentInput ?: return
        val output = currentOutput ?: return
        if (!EGL14.eglMakeCurrent(
                eglDisplay,
                output.eglSurface,
                output.eglSurface,
                eglContext
            )
        ) {
            Log.e(
                "GlSurfaceProcessor",
                "eglMakeCurrent 失败：${eglError()}"
            )
            return
        }

        input.surfaceTexture.updateTexImage()
        input.surfaceTexture.getTransformMatrix(inputMatrix)
        output.surfaceOutput.updateTransformMatrix(outputMatrix, inputMatrix)
        GLES20.glViewport(0, 0, output.surfaceOutput.size.width, output.surfaceOutput.size.height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)
        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(
            positionHandle,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            vertexBuffer
        )
        textureBuffer.position(0)
        GLES20.glEnableVertexAttribArray(textureCoordinationHandle)
        GLES20.glVertexAttribPointer(
            textureCoordinationHandle,
            2,
            GLES20.GL_FLOAT,
            false,
            0,
            textureBuffer
        )

        GLES20.glUniformMatrix4fv(
            textureMatrixHandle,
            1,
            false,
            outputMatrix,
            0
        )
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)
        GLES20.glUniform1i(textureHandle, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTextureId)
        GLES20.glUniform1i(lutTextureHandle, 1)

        GLES20.glUniform1i(filterTypeHandle, currentFilterType)
        GLES20.glUniform1f(intensityHandle, 1.0f)


        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(textureCoordinationHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        if (!EGL14.eglSwapBuffers(eglDisplay, output.eglSurface)) {
            Log.e("GlSurfaceProcessor", "eglSwapBuffers 失败：${eglError()}")
        }
        framePending = false
    }

    private fun ensureGlContext() {
        if (eglDisplay != null && eglContext != null && eglPbufferSurface != null) {
            check(
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    eglPbufferSurface,
                    eglPbufferSurface,
                    eglContext
                )
            ) {
                "重新绑定 EGL Pbuffer 失败：${eglError()}"
            }
        } else {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) {
                "获取 EGL Display 失败：${eglError()}"
            }

            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                "初始化 EGL 失败：${eglError()}"
            }
            val configAttributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE,
                EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    eglDisplay,
                    configAttributes,
                    0,
                    configs,
                    0,
                    1,
                    configCount,
                    0
                ) && configCount[0] > 0
            ) {
                "选择 EGL Config 失败：${eglError()}"
            }
            eglConfig = requireNotNull(configs[0])
            val contextAttributes = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION,
                2,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(
                eglDisplay,
                eglConfig,
                EGL14.EGL_NO_CONTEXT,
                contextAttributes,
                0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) {
                "创建 EGL Context 失败：${eglError()}"
            }
            val pbufferAttributes = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            eglPbufferSurface = EGL14.eglCreatePbufferSurface(
                eglDisplay,
                eglConfig,
                pbufferAttributes,
                0
            )
            check(eglPbufferSurface != EGL14.EGL_NO_SURFACE) {
                "创建 EGL Pbuffer 失败：${eglError()}"
            }
            check(
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    eglPbufferSurface,
                    eglPbufferSurface,
                    eglContext
                )
            ) {
                "绑定 EGL Context 失败：${eglError()}"
            }

            lutTextureId = loadLutTexture(context, "lut/lut_sea.png")

            program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            check(program != 0) { "创建 OpenGL Program 失败" }
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            textureCoordinationHandle = GLES20.glGetAttribLocation(program, "aTextureCoordinate")
            textureMatrixHandle = GLES20.glGetUniformLocation(program, "uTextureMatrix")
            textureHandle = GLES20.glGetUniformLocation(program, "uTexture")
            filterTypeHandle = GLES20.glGetUniformLocation(program, "uFilterType")
            intensityHandle = GLES20.glGetUniformLocation(program, "uIntensity")
            lutTextureHandle = GLES20.glGetUniformLocation(program, "uLut")
            GlUtil.checkLocation(lutTextureHandle, "uLut")
            GlUtil.checkLocation(positionHandle, "aPosition")
            GlUtil.checkLocation(textureCoordinationHandle, "aTextureCoordinate")
            GlUtil.checkLocation(textureMatrixHandle, "uTextureMatrix")
            GlUtil.checkLocation(textureHandle, "uTexture")
            GlUtil.checkLocation(filterTypeHandle, "uFilterType")
            GlUtil.checkLocation(intensityHandle, "uIntensity")
        }
    }

    private fun createExternalTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        check(textures[0] != 0) {
            "创建外部纹理失败"
        }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        GLES20.glBindTexture(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            0
        )

        return textures[0]
    }

    private fun releaseInput(resources: InputResources) {
        if (resources.released) {
            return
        }

        resources.released = true
        inputResources.remove(resources)
        if (currentInput == resources) {
            currentInput = inputResources.lastOrNull()
        }
        resources.surfaceTexture.setOnFrameAvailableListener(null)
        resources.surface.release()
        resources.surfaceTexture.release()
        GLES20.glDeleteTextures(1, intArrayOf(resources.textureId), 0)
    }

    private fun releaseOutput(resources: OutputResources) {
        if (resources.released) {
            return
        }
        resources.released = true
        outputResources.remove(resources)
        if (currentOutput == resources) {
            currentOutput = outputResources.lastOrNull()
        }
        if (eglDisplay != null && eglPbufferSurface != null) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                eglPbufferSurface,
                eglPbufferSurface,
                eglContext
            )
            EGL14.eglDestroySurface(eglDisplay, resources.eglSurface)
        }
        resources.surfaceOutput.close()
    }

    private fun eglError(): String {
        return "0x${Integer.toHexString(EGL14.eglGetError())}"
    }

    fun shutdown() {
        glHandler.post {
            if (shuttingDown) {
                return@post
            }
            shuttingDown = true

            inputResources.toList().forEach {
                releaseInput(it)
            }
            outputResources.toList().forEach {
                releaseOutput(it)
            }

            if (eglDisplay != null &&
                eglContext != null &&
                eglPbufferSurface != null
            ) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    eglPbufferSurface,
                    eglPbufferSurface,
                    eglContext
                )
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (eglDisplay != null) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
            if (eglDisplay != null && eglPbufferSurface != null) {
                EGL14.eglDestroySurface(eglDisplay, eglPbufferSurface)
            }
            if (eglDisplay != null && eglContext != null) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglPbufferSurface = null
            eglContext = null
            eglDisplay = null
            eglConfig = null

            glThread.quitSafely()
        }
    }

    private fun loadLutTexture(context: Context, fileName: String): Int {
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inPremultiplied = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = context.assets.open(fileName).use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("无法读取 LUT 图片：$fileName")

        val textures = IntArray(1)

        try {
            require(bitmap.width == 512 && bitmap.height == 512) {
                "LUT 图片尺寸必须是 512×512"
            }

            GLES20.glGenTextures(1, textures, 0)
            check(textures[0] != 0) { "创建 LUT 纹理失败" }

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])

            // 红色和绿色通道通过双线性采样进行插值
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
            )

            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            GlUtil.checkGlError("上传 LUT 纹理")
            return textures[0]
        } catch (e: Exception) {
            if (textures[0] != 0) {
                GLES20.glDeleteTextures(1, textures, 0)
            }
            throw e
        } finally {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            bitmap.recycle()
        }
    }

    private class InputResources(
        val textureId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface
    ) {
        var released = false
    }

    private class OutputResources(
        val surfaceOutput: SurfaceOutput,
        val eglSurface: EGLSurface
    ) {
        var released = false
    }

    companion object {

        const val FILTER_ORIGINAL = 0
        const val FILTER_GRAYSCALE = 1
        const val FILTER_SEPIA = 2
        const val FILTER_WARM = 3
        const val FILTER_COOL = 4
        const val FILTER_INVERT = 5
        const val FILTER_BLACK_WHITE = 6
        const val FILTER_LUT = 7

        private val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTextureCoordinate;

            uniform mat4 uTextureMatrix;

            varying vec2 vTexCoord;

            void main() {
                gl_Position = aPosition;
                vTexCoord =
                    (uTextureMatrix *
                    vec4(aTextureCoordinate, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        private val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform int uFilterType;
            // uniform vec2 uTexelSize;
            
            // 滤镜参数
            uniform float uIntensity;  // 滤镜强度 0.0 - 1.0
            
            uniform sampler2D uLut;
            
            // RGB 转 HSV
            vec3 rgb2hsv(vec3 c) {
                vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
                vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
                vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
            
                float d = q.x - min(q.w, q.y);
                float e = 1.0e-10;
                return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
            }
            
            // HSV 转 RGB
            vec3 hsv2rgb(vec3 c) {
                vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
                vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
                return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
            }
            
            // 灰度滤镜
            vec4 grayscale(vec4 color) {
                float gray = dot(color.rgb, vec3(0.299, 0.587, 0.114));
                return vec4(vec3(gray), color.a);
            }
            
            // 复古滤镜
            vec4 sepia(vec4 color) {
                float r = color.r * 0.393 + color.g * 0.769 + color.b * 0.189;
                float g = color.r * 0.349 + color.g * 0.686 + color.b * 0.168;
                float b = color.r * 0.272 + color.g * 0.534 + color.b * 0.131;
                return vec4(r, g, b, color.a);
            }
            
            // 暖色调滤镜
            vec4 warm(vec4 color) {
                color.r = min(color.r + 0.1, 1.0);
                color.g = min(color.g + 0.05, 1.0);
                return color;
            }
            
            // 冷色调滤镜
            vec4 cool(vec4 color) {
                color.b = min(color.b + 0.1, 1.0);
                return color;
            }
            
            // 反色滤镜
            vec4 invert(vec4 color) {
                return vec4(1.0 - color.rgb, color.a);
            }
            
            // 黑白滤镜（高对比度）
            vec4 blackWhite(vec4 color) {
                float gray = dot(color.rgb, vec3(0.299, 0.587, 0.114));
                float bw = step(0.5, gray);  // 阈值 0.5
                return vec4(vec3(bw), color.a);
            }
            
            vec4 applyLut(vec4 color) {
                vec3 rgb = clamp(color.rgb, 0.0, 1.0);

                // 蓝色通道决定相邻的两个切片
                float blueIndex = rgb.b * 63.0;
                float slice0 = floor(blueIndex);
                float slice1 = min(slice0 + 1.0, 63.0);

                vec2 tile0 = vec2(
                    mod(slice0, 8.0),
                    floor(slice0 / 8.0)
                );
                vec2 tile1 = vec2(
                    mod(slice1, 8.0),
                    floor(slice1 / 8.0)
                );

                // 从分块的第一个像素中心采样到最后一个像素中心，
                // 避免双线性采样混入相邻分块的颜色
                vec2 offset = vec2(0.5 / 512.0)
                    + rgb.rg * (63.0 / 512.0);

                vec2 uv0 = tile0 / 8.0 + offset;
                vec2 uv1 = tile1 / 8.0 + offset;

                vec3 mapped0 = texture2D(uLut, uv0).rgb;
                vec3 mapped1 = texture2D(uLut, uv1).rgb;

                // 蓝色通道的插值由这里完成
                vec3 mapped = mix(mapped0, mapped1, fract(blueIndex));
                return vec4(mapped, color.a);
            }
            
            void main() {
                vec4 color = texture2D(uTexture, vTexCoord);
                vec4 filtered;
                
                if (uFilterType == 0) {
                    // 原图
                    filtered = color;
                } else if (uFilterType == 1) {
                    // 灰度
                    filtered = grayscale(color);
                } else if (uFilterType == 2) {
                    // 复古
                    filtered = sepia(color);
                } else if (uFilterType == 3) {
                    // 暖色调
                    filtered = warm(color);
                } else if (uFilterType == 4) {
                    // 冷色调
                    filtered = cool(color);
                } else if (uFilterType == 5) {
                    // 反色
                    filtered = invert(color);
                } else if (uFilterType == 6) {
                    // 黑白
                    filtered = blackWhite(color);
                } else if (uFilterType == 7) {
                    filtered = applyLut(color);
                } else {
                    filtered = color;
                }
                
                // 应用滤镜强度（原图和滤镜效果的混合）
                gl_FragColor = mix(color, filtered, uIntensity);
            }
        """.trimIndent()
    }
}