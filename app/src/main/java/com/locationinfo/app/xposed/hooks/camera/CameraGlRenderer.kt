package com.locationinfo.app.xposed.hooks.camera

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.locationinfo.app.xposed.util.XLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 把「视频解码器 / 位图」的画面搬进目标应用自己的 `Surface`。
 *
 * 为什么需要它：Camera1 的 `setPreviewTexture(appTexture)` / Camera2 的 `addTarget(appSurface)` 都被我们改成了
 * 一个**只进不出**的假目标，真正给应用看的画面必须由我们主动喂进它原来的 Surface。 而这个 Surface 一般不接受直接写入（Camera 的 HAL 才是它的生产者），
 * 唯一通用的办法是自己建一个 EGL 上下文，把画面画到以它为目标窗口的 GL 表面上。
 *
 * 线程模型：所有 EGL/GL 调用都在本类自己的 GL 线程上；外部（hook 回调、MediaPlayer 回调）只 post 任务。 GL 上下文**只**在这一条线程上
 * current，所以不需要互相加锁。
 */
internal class CameraGlRenderer(private val outputSurface: Surface, private val tag: String) {

  @Volatile private var ready = false
  @Volatile private var released = false
  @Volatile private var rotation = 0
  @Volatile private var mirror = false
  private var frames = 0L

  /** 输出窗口表面当前几何，用来发现 SurfaceView 的尺寸变化。 */
  private var windowWidth = 0
  private var windowHeight = 0

  private var thread: HandlerThread? = null
  private var handler: Handler? = null

  private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
  private var context: EGLContext = EGL14.EGL_NO_CONTEXT
  private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var config: EGLConfig? = null

  /** 视频侧：解码器把画面写进这个 Surface（`SurfaceTexture` + `GL_TEXTURE_EXTERNAL_OES`）。 */
  var inputSurface: Surface? = null
    private set

  private var inputTexture = 0
  private var inputSurfaceTexture: SurfaceTexture? = null

  private var oesProgram = 0
  private var bitmapProgram = 0
  private var bitmapTexture = 0

  private var oesPosition = 0
  private var oesTexCoord = 0
  private var oesMvp = 0
  private var oesSt = 0

  private var bmpPosition = 0
  private var bmpTexCoord = 0
  private var bmpMvp = 0
  private var bmpSampler = 0

  private val mvp = FloatArray(16)
  private val stMatrix = FloatArray(16)
  private var vertices: FloatBuffer? = null
  private var texCoords: FloatBuffer? = null

  /** 被「借来吸帧」的 HAL 目标纹理（见 [attachDrain]），按 GL 线程持有。 */
  private val drains = ArrayList<SurfaceTexture>()

  fun isReady(): Boolean = ready && !released

  /** 打开 GL 线程并建好上下文；失败返回 false（调用方要能退回真实相机，不能崩目标应用）。 */
  fun start(): Boolean {
    if (ready) return true
    if (released) return false
    if (!outputSurface.isValid) return false
    // 线程名要中性：目标应用能通过 /proc/self/task/*/comm 与 Thread 枚举看到它，
    // 带 "CameraGL-xxx" 这种前缀等于自报家门（本模块的隐身面靠的就是不留非应用痕迹）
    val t = HandlerThread("CameraThread")
    runCatching { t.start() }
        .onFailure {
          return false
        }
    thread = t
    val h = Handler(t.looper)
    handler = h
    val latch = java.util.concurrent.CountDownLatch(1)
    h.post {
      try {
        initEgl()
        initGl()
        ready = true
      } catch (t: Throwable) {
        XLog.w(TAG, "[$tag] GL 初始化失败", t)
        ready = false
      } finally {
        latch.countDown()
      }
    }
    runCatching { latch.await(3, java.util.concurrent.TimeUnit.SECONDS) }
    if (!ready) {
      release()
      return false
    }
    return true
  }

  fun setTransform(rotationDegrees: Int, mirrored: Boolean) {
    rotation = rotationDegrees
    mirror = mirrored
    post { updateMvp() }
  }

  /**
   * 让「本来要给 HAL 的 SurfaceTexture」被我们持续消费掉。
   *
   * 我们把 `setPreviewTexture` / `addTarget` 的目标换成了自己造的 SurfaceTexture：如果没人读， BufferQueue 很快填满，相机 HAL
   * 会在 dequeueBuffer 上阻塞，表现为预览卡死甚至取不到任何帧。所以这里把它挂到 GL 线程上，每来一帧就 `updateTexImage()` 丢掉 —— 既释放
   * buffer，又不产生任何像素到应用界面。
   */
  fun attachDrain(surfaceTexture: SurfaceTexture) {
    post {
      runCatching {
            val texture = newExternalTexture()
            surfaceTexture.attachToGLContext(texture)
            surfaceTexture.setOnFrameAvailableListener(
                { drained ->
                  runCatching { drained.updateTexImage() }
                      .onFailure { XLog.w(TAG, "[$tag] drain updateTexImage 失败", it) }
                },
                handler,
            )
            drains += surfaceTexture
            XLog.d(TAG, "[$tag] 已接管 HAL 目标帧（丢帧保活）")
          }
          .onFailure { XLog.w(TAG, "[$tag] attachDrain 失败", it) }
    }
  }

  /** 图片素材：把位图上传成纹理并直接画一帧（静止画面不需要每帧都画）。 */
  fun drawBitmap(bitmap: Bitmap) {
    post {
      if (!ready) return@post
      runCatching {
            ensureWindowSurface()
            makeCurrent()
            val texture = uploadBitmap(bitmap)
            drawQuad(bitmapProgram, bmpPosition, bmpTexCoord, bmpMvp, bitmapTexture)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            if (!EGL14.eglSwapBuffers(display, windowSurface)) {
              rebuildWindowSurface("swap failed (bitmap)")
            }
          }
          .onFailure { XLog.w(TAG, "[$tag] drawBitmap 失败", it) }
    }
  }

  fun release() {
    if (released) return
    released = true
    ready = false
    runCatching { handler?.post { releaseInternal() } }
    runCatching { thread?.quitSafely() }
    runCatching { thread?.join(1000) }
    thread = null
    handler = null
  }

  // -------------------------------------------------------------------------
  // GL 线程内部
  // -------------------------------------------------------------------------

  private fun post(block: () -> Unit) {
    val h = handler ?: return
    if (released) return
    h.post { if (!released) block() }
  }

  private fun initEgl() {
    display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (display == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
    val version = IntArray(2)
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) error("eglInitialize failed")
    val attribs =
        intArrayOf(
            EGL14.EGL_RED_SIZE,
            8,
            EGL14.EGL_GREEN_SIZE,
            8,
            EGL14.EGL_BLUE_SIZE,
            8,
            EGL14.EGL_ALPHA_SIZE,
            8,
            EGL14.EGL_RENDERABLE_TYPE,
            EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE,
            EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
    val configs = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) || count[0] <= 0) {
      error("eglChooseConfig failed")
    }
    config = configs[0]
    context =
        EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
    if (context == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")
    windowSurface =
        EGL14.eglCreateWindowSurface(
            display,
            config,
            outputSurface,
            intArrayOf(EGL14.EGL_NONE),
            0,
        )
    if (windowSurface == EGL14.EGL_NO_SURFACE) {
      // 应用给自己的 Surface 设置缓冲区尺寸（setDefaultBufferSize / SurfaceHolder#setFixedSize）之前，
      // 这里会因为宽高为 0 而失败。把 EGL 错误码带出来，排查时能一眼区分「Surface 还没准备好」和「真不支持」。
      error(
          "eglCreateWindowSurface failed (eglError=0x${Integer.toHexString(EGL14.eglGetError())})"
      )
    }
    // 目标表面尺寸是「画了但看不见」最常见的原因：0×0 时 eglSwapBuffers 不会产生任何画面
    val sizeQuery = IntArray(1)
    EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_WIDTH, sizeQuery, 0)
    windowWidth = sizeQuery[0]
    EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_HEIGHT, sizeQuery, 0)
    windowHeight = sizeQuery[0]
    XLog.d(TAG, "[$tag] EGL 目标表面就绪：${windowWidth}x$windowHeight")
    makeCurrent()
  }

  private fun makeCurrent() {
    if (!EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
      error("eglMakeCurrent failed")
    }
  }

  /**
   * 每帧画之前确认「输出窗口表面」还对得上应用 Surface 的当前几何。
   *
   * 为什么需要：`SurfaceView` 的 `setFixedSize` / 布局变化会**在相机已经起来之后**改缓冲区尺寸， 我们早先建的 EGL 窗口表面就绑在旧几何上 ——
   * `eglSwapBuffers` 不报错，但帧进不了屏幕， 表现就是「日志说渲染了、界面全黑」。真机上 SurfaceView 预览走的就是这条路。
   */
  private fun ensureWindowSurface() {
    if (display == EGL14.EGL_NO_DISPLAY) return
    if (!outputSurface.isValid) {
      // Surface 被应用换掉了：留着旧窗口表面只会画到死队列里
      rebuildWindowSurface("output surface invalid")
      return
    }
    if (windowSurface == EGL14.EGL_NO_SURFACE) {
      rebuildWindowSurface("no window surface")
      return
    }
    val size = IntArray(1)
    EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_WIDTH, size, 0)
    val width = size[0]
    EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_HEIGHT, size, 0)
    val height = size[0]
    if (width != windowWidth || height != windowHeight) {
      rebuildWindowSurface("geometry ${windowWidth}x$windowHeight -> ${width}x$height")
    }
  }

  private fun rebuildWindowSurface(reason: String) {
    if (display == EGL14.EGL_NO_DISPLAY) return
    if (windowSurface != EGL14.EGL_NO_SURFACE) {
      runCatching {
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
      }
      runCatching { EGL14.eglDestroySurface(display, windowSurface) }
      windowSurface = EGL14.EGL_NO_SURFACE
    }
    val chosen = config ?: return
    val created =
        EGL14.eglCreateWindowSurface(display, chosen, outputSurface, intArrayOf(EGL14.EGL_NONE), 0)
    if (created == EGL14.EGL_NO_SURFACE) {
      XLog.w(
          TAG,
          "[$tag] 重建窗口表面失败（$reason, eglError=0x${Integer.toHexString(EGL14.eglGetError())}）",
      )
      return
    }
    windowSurface = created
    runCatching { makeCurrent() }
    val size = IntArray(1)
    EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_WIDTH, size, 0)
    windowWidth = size[0]
    EGL14.eglQuerySurface(display, windowSurface, EGL14.EGL_HEIGHT, size, 0)
    windowHeight = size[0]
    XLog.d(TAG, "[$tag] 重建窗口表面：$reason -> ${windowWidth}x$windowHeight")
  }

  private fun initGl() {
    oesProgram =
        buildProgram(FRAGMENT_OES).also {
          oesPosition = GLES20.glGetAttribLocation(it, "aPosition")
          oesTexCoord = GLES20.glGetAttribLocation(it, "aTexCoord")
          oesMvp = GLES20.glGetUniformLocation(it, "uMvp")
          oesSt = GLES20.glGetUniformLocation(it, "uSTMatrix")
        }
    bitmapProgram =
        buildProgram(FRAGMENT_BITMAP).also {
          bmpPosition = GLES20.glGetAttribLocation(it, "aPosition")
          bmpTexCoord = GLES20.glGetAttribLocation(it, "aTexCoord")
          bmpMvp = GLES20.glGetUniformLocation(it, "uMvp")
          bmpSampler = GLES20.glGetUniformLocation(it, "sTexture")
        }
    vertices = floatBuffer(VERTICES)
    texCoords = floatBuffer(TEX_COORDS)

    inputTexture = newExternalTexture()
    val texture = SurfaceTexture(inputTexture)
    texture.setOnFrameAvailableListener({ drawOesFrame() }, handler)
    inputSurfaceTexture = texture
    inputSurface = Surface(texture)
    Matrix.setIdentityM(stMatrix, 0)
    updateMvp()
  }

  private fun newExternalTexture(): Int {
    val textures = IntArray(1)
    GLES20.glGenTextures(1, textures, 0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_MIN_FILTER,
        GLES20.GL_LINEAR,
    )
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_MAG_FILTER,
        GLES20.GL_LINEAR,
    )
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_WRAP_S,
        GLES20.GL_CLAMP_TO_EDGE,
    )
    GLES20.glTexParameteri(
        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
        GLES20.GL_TEXTURE_WRAP_T,
        GLES20.GL_CLAMP_TO_EDGE,
    )
    return textures[0]
  }

  private fun drawOesFrame() {
    if (!ready || released) return
    runCatching {
          ensureWindowSurface()
          makeCurrent()
          val texture = inputSurfaceTexture ?: return
          texture.updateTexImage()
          texture.getTransformMatrix(stMatrix)
          GLES20.glClearColor(0f, 0f, 0f, 1f)
          GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
          GLES20.glUseProgram(oesProgram)
          GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
          GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTexture)
          GLES20.glUniformMatrix4fv(oesSt, 1, false, stMatrix, 0)
          GLES20.glUniformMatrix4fv(oesMvp, 1, false, mvp, 0)
          bindQuad(oesPosition, oesTexCoord)
          GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
          if (!EGL14.eglSwapBuffers(display, windowSurface)) {
            // 交换失败基本等于「窗口表面失效」（应用换了 Surface / 改了尺寸）：重建一次再画
            XLog.w(
                TAG,
                "[$tag] eglSwapBuffers 失败(0x${Integer.toHexString(EGL14.eglGetError())})，重建窗口表面",
            )
            rebuildWindowSurface("swap failed")
            return
          }
          // 帧计数：排查「画了但应用看不到」时先确认帧到底有没有进来
          frames++
          if (frames == 1L || frames % 120L == 0L) {
            XLog.d(TAG, "[$tag] 已渲染 $frames 帧")
          }
        }
        .onFailure { XLog.w(TAG, "[$tag] 渲染视频帧失败", it) }
  }

  private fun uploadBitmap(bitmap: Bitmap): Int {
    if (bitmapTexture == 0) {
      val textures = IntArray(1)
      GLES20.glGenTextures(1, textures, 0)
      bitmapTexture = textures[0]
    }
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bitmapTexture)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
    return bitmapTexture
  }

  private fun drawQuad(program: Int, position: Int, texCoord: Int, mvpUniform: Int, texture: Int) {
    GLES20.glClearColor(0f, 0f, 0f, 1f)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    GLES20.glUseProgram(program)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
    GLES20.glUniform1i(bmpSampler, 0)
    GLES20.glUniformMatrix4fv(mvpUniform, 1, false, mvp, 0)
    bindQuad(position, texCoord)
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
  }

  private fun bindQuad(position: Int, texCoord: Int) {
    val v = vertices ?: return
    val t = texCoords ?: return
    v.position(0)
    GLES20.glEnableVertexAttribArray(position)
    GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, v)
    t.position(0)
    GLES20.glEnableVertexAttribArray(texCoord)
    GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 0, t)
  }

  /** 旋转 + 镜像都落在顶点矩阵里：不动输入纹理，画质不损失，改角度也不用重开播放器。 */
  private fun updateMvp() {
    val transform = FloatArray(16)
    val result = FloatArray(16)
    Matrix.setIdentityM(result, 0)
    val degrees = ((rotation % 360) + 360) % 360
    if (degrees != 0) {
      Matrix.setRotateM(transform, 0, -degrees.toFloat(), 0f, 0f, 1f)
      Matrix.multiplyMM(result, 0, result, 0, transform, 0)
    }
    if (mirror) {
      Matrix.setIdentityM(transform, 0)
      Matrix.scaleM(transform, 0, -1f, 1f, 1f)
      Matrix.multiplyMM(result, 0, result, 0, transform, 0)
    }
    System.arraycopy(result, 0, mvp, 0, 16)
  }

  private fun buildProgram(fragmentSource: String): Int {
    val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
    val fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
    val program = GLES20.glCreateProgram()
    GLES20.glAttachShader(program, vertex)
    GLES20.glAttachShader(program, fragment)
    GLES20.glLinkProgram(program)
    val status = IntArray(1)
    GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
    if (status[0] != GLES20.GL_TRUE) {
      val log = GLES20.glGetProgramInfoLog(program)
      GLES20.glDeleteProgram(program)
      error("program link failed: $log")
    }
    return program
  }

  private fun compile(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] != GLES20.GL_TRUE) {
      val log = GLES20.glGetShaderInfoLog(shader)
      GLES20.glDeleteShader(shader)
      error("shader compile failed: $log")
    }
    return shader
  }

  private fun releaseInternal() {
    runCatching { inputSurfaceTexture?.setOnFrameAvailableListener(null) }
    runCatching { inputSurface?.release() }
    runCatching { inputSurfaceTexture?.release() }
    for (drain in drains) {
      runCatching { drain.setOnFrameAvailableListener(null) }
      runCatching { drain.release() }
    }
    drains.clear()
    if (display != EGL14.EGL_NO_DISPLAY) {
      runCatching {
        EGL14.eglMakeCurrent(
            display,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
      }
      if (windowSurface != EGL14.EGL_NO_SURFACE) {
        runCatching { EGL14.eglDestroySurface(display, windowSurface) }
        windowSurface = EGL14.EGL_NO_SURFACE
      }
      if (context != EGL14.EGL_NO_CONTEXT) {
        runCatching { EGL14.eglDestroyContext(display, context) }
        context = EGL14.EGL_NO_CONTEXT
      }
      runCatching { EGL14.eglTerminate(display) }
      display = EGL14.EGL_NO_DISPLAY
    }
  }

  private fun floatBuffer(data: FloatArray): FloatBuffer {
    val buffer =
        ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    buffer.put(data).position(0)
    return buffer
  }

  companion object {
    private const val TAG = "CamGL"

    private const val VERTEX_SHADER =
        "uniform mat4 uMvp;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "  gl_Position = uMvp * aPosition;\n" +
            "  vTexCoord = aTexCoord.xy;\n" +
            "}\n"

    private const val FRAGMENT_OES =
        "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "uniform mat4 uSTMatrix;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTexture, (uSTMatrix * vec4(vTexCoord, 0.0, 1.0)).xy);\n" +
            "}\n"

    private const val FRAGMENT_BITMAP =
        "precision mediump float;\n" +
            "uniform sampler2D sTexture;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
            "}\n"

    private val VERTICES = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)

    private val TEX_COORDS = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
  }
}
