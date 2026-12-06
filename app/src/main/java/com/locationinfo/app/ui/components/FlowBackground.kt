package com.locationinfo.app.ui.components

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.material.RuntimeShader
import top.yukonga.miuix.kmp.material.asBrush
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 流彩背景：页面上缓慢流动的彩色底纹。
 *
 * 用 miuix-material 的 shader 基础设施（`RuntimeShader` + `asBrush`）自绘：AGSL 片元着色器 （4 个色点 + Perlin
 * 噪声去饱和/提亮 + 颜色阶段插值）实时绘制；uniform 名称以 `lf` 开头， 与本项目其它信号（不使用外部的着色器变量命名）。
 * - Android 13+（`isRuntimeShaderSupported()`）走 shader 版本，颜色随浅色/深色预设切换；
 * - 低版本退化成两色线性渐变（同一套颜色，避免整块死板）。
 */
@Composable
fun FlowBackground(
    modifier: Modifier = Modifier,
    animated: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
  val surface = MiuixTheme.colorScheme.surface
  val isDark = surface.luminance() < 0.5f
  val deviceType = if (shouldUsePadPreset()) FlowDeviceType.Pad else FlowDeviceType.Phone

  val shaderSupported =
      isRuntimeShaderSupported() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
  if (!shaderSupported) {
    val preset = FlowPresets.get(deviceType, isDark)
    val top = preset.color(0)
    val bottom = preset.color(3)
    Box(
        modifier =
            modifier.fillMaxSize().background(Brush.verticalGradient(listOf(top, bottom, top))),
        content = content,
    )
    return
  }

  val preset = remember(deviceType, isDark) { FlowPresets.get(deviceType, isDark) }
  val painter = remember { FlowShaderPainter() }
  // 颜色阶段：每隔半个周期在 colors1 / colors2 / colors3 之间平滑过渡
  val colorStage = remember { Animatable(0f) }
  LaunchedEffect(animated, preset) {
    if (!animated) return@LaunchedEffect
    var target = floor(colorStage.value) + 1f
    while (isActive) {
      kotlinx.coroutines.delay((preset.colorInterpPeriod * 500).toLong().coerceAtLeast(200L))
      colorStage.animateTo(
          targetValue = target,
          animationSpec = spring(dampingRatio = 0.9f, stiffness = 35f),
      )
      target += 1f
    }
  }

  Box(modifier = modifier.fillMaxSize().background(surface)) {
    Spacer(
        Modifier.fillMaxSize()
            .flowShader(painter, preset, deviceType, isDark, surface, animated, colorStage.value)
    )
    content()
  }
}

/** 平板/宽屏用另一套颜色（和参考项目一致：宽屏布局色块更淡）。 */
@Composable
private fun shouldUsePadPreset(): Boolean {
  val windowInfo = LocalWindowInfo.current
  val density = LocalDensity.current
  return with(density) {
    val widthDp = windowInfo.containerSize.width.toDp()
    val heightDp = windowInfo.containerSize.height.toDp()
    val ratio = heightDp / widthDp
    widthDp >= 840.dp || (widthDp >= 600.dp && ratio < 1.2f)
  }
}

// ---------------------------------------------------------------------------
// 绘制管线
// ---------------------------------------------------------------------------

private fun Modifier.flowShader(
    painter: FlowShaderPainter,
    preset: FlowPreset,
    deviceType: FlowDeviceType,
    isDark: Boolean,
    surface: Color,
    animated: Boolean,
    colorStage: Float,
): Modifier =
    this then FlowShaderElement(painter, preset, deviceType, isDark, surface, animated, colorStage)

private data class FlowShaderElement(
    val painter: FlowShaderPainter,
    val preset: FlowPreset,
    val deviceType: FlowDeviceType,
    val isDark: Boolean,
    val surface: Color,
    val animated: Boolean,
    val colorStage: Float,
) : ModifierNodeElement<FlowShaderNode>() {
  override fun create(): FlowShaderNode =
      FlowShaderNode(painter, preset, deviceType, isDark, surface, animated, colorStage)

  override fun update(node: FlowShaderNode) {
    node.update(painter, preset, deviceType, isDark, surface, animated, colorStage)
  }
}

private class FlowShaderNode(
    private var painter: FlowShaderPainter,
    private var preset: FlowPreset,
    private var deviceType: FlowDeviceType,
    private var isDark: Boolean,
    private var surface: Color,
    private var animated: Boolean,
    private var colorStage: Float,
) : Modifier.Node(), DrawModifierNode {
  private var animationJob: Job? = null
  private var animTime = 0f
  private var startOffset = 0f

  override fun onAttach() {
    if (animated) startAnimation()
  }

  override fun onDetach() {
    animationJob?.cancel()
    animationJob = null
  }

  fun update(
      painter: FlowShaderPainter,
      preset: FlowPreset,
      deviceType: FlowDeviceType,
      isDark: Boolean,
      surface: Color,
      animated: Boolean,
      colorStage: Float,
  ) {
    this.painter = painter
    this.preset = preset
    this.deviceType = deviceType
    this.isDark = isDark
    this.surface = surface
    this.colorStage = colorStage
    if (this.animated != animated) {
      this.animated = animated
      if (animated) startAnimation() else animationJob?.cancel()
    }
    invalidateDraw()
  }

  private fun startAnimation() {
    animationJob?.cancel()
    startOffset = animTime
    animationJob =
        coroutineScope.launch {
          val minDeltaNanos = 1_000_000_000L / 60L
          val origin = withFrameNanos { it }
          var lastEmit = origin
          while (isActive) {
            val now = withFrameNanos { it }
            if (now - lastEmit < minDeltaNanos) continue
            lastEmit = now
            animTime = startOffset + (now - origin) / 1_000_000_000f
            invalidateDraw()
          }
        }
  }

  override fun ContentDrawScope.draw() {
    drawRect(surface)
    painter.updateResolution(size.width, size.height)
    painter.updateBound(size.height * 0.8f, size.height, size.width)
    painter.updatePreset(preset, deviceType, isDark)
    painter.updateColors(preset, colorStage)
    painter.updateAnimTime(animTime)
    painter.updatePoints(animTime, preset)
    drawRect(painter.brush)
    drawContent()
  }
}

/** AGSL：4 个色点按时间漂移，Perlin 噪声做去饱和/提亮，最后叠一层抖动噪声消 banding。 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class FlowShaderPainter {
  private val shader =
      RuntimeShader(FLOW_AGSL).also { shader ->
        shader.setFloatUniform("uTranslateY", 0f)
        shader.setFloatUniform("uNoiseScale", 1.5f)
        shader.setFloatUniform("uPointRadiusMulti", 1f)
        shader.setFloatUniform("uAlphaMulti", 1f)
      }

  val brush: Brush
    get() = shader.asBrush()

  private val resolution = FloatArray(2)
  private val bound = FloatArray(4)
  private val colorsBuffer = FloatArray(16)
  private val pointsBuffer = FloatArray(8)

  private var animTime = Float.NaN
  private var isDarkCached: Boolean? = null
  private var deviceCached: FlowDeviceType? = null
  private var colorsStageCached = Float.NaN
  private var colorsPresetCached: FlowPreset? = null
  private var pointsTimeCached = Float.NaN
  private var pointsPresetCached: FlowPreset? = null
  private var boundCached = false

  fun updateResolution(width: Float, height: Float) {
    if (resolution[0] == width && resolution[1] == height) return
    resolution[0] = width
    resolution[1] = height
    shader.setFloatUniform("uResolution", resolution)
  }

  fun updateAnimTime(time: Float) {
    if (animTime == time) return
    animTime = time
    shader.setFloatUniform("uAnimTime", time)
  }

  fun updatePoints(time: Float, preset: FlowPreset) {
    if (pointsTimeCached == time && pointsPresetCached === preset) return
    val offset = preset.pointOffset
    for (i in 0 until 4) {
      val srcX = preset.points[i * 3]
      val srcY = preset.points[i * 3 + 1]
      val animX = srcX + sin(time + srcY) * offset
      val animY = srcY + cos(time + animX) * offset
      pointsBuffer[i * 2] = animX
      pointsBuffer[i * 2 + 1] = animY
    }
    shader.setFloatUniform("uPointsAnim", pointsBuffer)
    pointsTimeCached = time
    pointsPresetCached = preset
  }

  fun updateColors(preset: FlowPreset, stage: Float) {
    if (colorsPresetCached === preset && colorsStageCached == stage) return
    val base = stage.toInt()
    val fraction = stage - base
    val start = preset.cycleColors(base)
    val end = preset.cycleColors(base + 1)
    for (i in 0 until 16) {
      colorsBuffer[i] = start[i] + (end[i] - start[i]) * fraction
    }
    shader.setFloatUniform("uColors", colorsBuffer)
    colorsPresetCached = preset
    colorsStageCached = stage
  }

  fun updateBound(effectHeight: Float, totalHeight: Float, totalWidth: Float) {
    if (boundCached) return
    val heightRatio = effectHeight / totalHeight
    if (totalWidth <= totalHeight) {
      bound[0] = 0f
      bound[1] = 1f - heightRatio
      bound[2] = 1f
      bound[3] = heightRatio
    } else {
      val aspectRatio = totalWidth / totalHeight
      val contentCenterY = 1f - heightRatio / 2f
      bound[0] = 0f
      bound[1] = contentCenterY - aspectRatio / 2f
      bound[2] = 1f
      bound[3] = aspectRatio
    }
    shader.setFloatUniform("uBound", bound)
    boundCached = true
  }

  fun updatePreset(preset: FlowPreset, deviceType: FlowDeviceType, isDark: Boolean) {
    if (isDarkCached == isDark && deviceCached == deviceType) return
    shader.setFloatUniform("uPoints", preset.points)
    shader.setFloatUniform("uLightOffset", preset.lightOffset)
    shader.setFloatUniform("uSaturateOffset", preset.saturateOffset)
    isDarkCached = isDark
    deviceCached = deviceType
  }
}

// ---------------------------------------------------------------------------
// 预设颜色（取自参考项目 srx_core 的 OS3 流彩配色）
// ---------------------------------------------------------------------------

internal enum class FlowDeviceType {
  Phone,
  Pad,
}

internal class FlowPreset(
    val points: FloatArray,
    val colors1: FloatArray,
    val colors2: FloatArray,
    val colors3: FloatArray,
    val colorInterpPeriod: Float,
    val lightOffset: Float,
    val saturateOffset: Float,
    val pointOffset: Float,
) {
  fun cycleColors(index: Int): FloatArray =
      when (index.mod(4)) {
        1 -> colors1
        3 -> colors3
        else -> colors2
      }

  fun color(index: Int): Color {
    val i = index * 4
    val a = colors1.getOrElse(i + 3) { 1f }
    return Color(colors1[i], colors1[i + 1], colors1[i + 2], a)
  }
}

internal object FlowPresets {

  private val PhoneLight =
      FlowPreset(
          points =
              floatArrayOf(0.8f, 0.2f, 1.0f, 0.8f, 0.9f, 1.0f, 0.2f, 0.9f, 1.0f, 0.2f, 0.2f, 1.0f),
          colors1 =
              floatArrayOf(
                  1.0f,
                  0.9f,
                  0.94f,
                  1.0f,
                  1.0f,
                  0.84f,
                  0.89f,
                  1.0f,
                  0.97f,
                  0.73f,
                  0.82f,
                  1.0f,
                  0.64f,
                  0.65f,
                  0.98f,
                  1.0f,
              ),
          colors2 =
              floatArrayOf(
                  0.58f,
                  0.74f,
                  1.0f,
                  1.0f,
                  1.0f,
                  0.9f,
                  0.93f,
                  1.0f,
                  0.74f,
                  0.76f,
                  1.0f,
                  1.0f,
                  0.97f,
                  0.77f,
                  0.84f,
                  1.0f,
              ),
          colors3 =
              floatArrayOf(
                  0.98f,
                  0.86f,
                  0.9f,
                  1.0f,
                  0.6f,
                  0.73f,
                  0.98f,
                  1.0f,
                  0.92f,
                  0.93f,
                  1.0f,
                  1.0f,
                  0.56f,
                  0.69f,
                  1.0f,
                  1.0f,
              ),
          colorInterpPeriod = 5.0f,
          lightOffset = 0.1f,
          saturateOffset = 0.2f,
          pointOffset = 0.2f,
      )

  private val PhoneDark =
      FlowPreset(
          points =
              floatArrayOf(0.8f, 0.2f, 1.0f, 0.8f, 0.9f, 1.0f, 0.2f, 0.9f, 1.0f, 0.2f, 0.2f, 1.0f),
          colors1 =
              floatArrayOf(
                  0.2f,
                  0.06f,
                  0.88f,
                  0.4f,
                  0.3f,
                  0.14f,
                  0.55f,
                  0.5f,
                  0.0f,
                  0.64f,
                  0.96f,
                  0.5f,
                  0.11f,
                  0.16f,
                  0.83f,
                  0.4f,
              ),
          colors2 =
              floatArrayOf(
                  0.07f,
                  0.15f,
                  0.79f,
                  0.5f,
                  0.62f,
                  0.21f,
                  0.67f,
                  0.5f,
                  0.06f,
                  0.25f,
                  0.84f,
                  0.5f,
                  0.0f,
                  0.2f,
                  0.78f,
                  0.5f,
              ),
          colors3 =
              floatArrayOf(
                  0.58f,
                  0.3f,
                  0.74f,
                  0.4f,
                  0.27f,
                  0.18f,
                  0.6f,
                  0.5f,
                  0.66f,
                  0.26f,
                  0.62f,
                  0.5f,
                  0.12f,
                  0.16f,
                  0.7f,
                  0.6f,
              ),
          colorInterpPeriod = 8.0f,
          lightOffset = 0.0f,
          saturateOffset = 0.17f,
          pointOffset = 0.4f,
      )

  fun get(deviceType: FlowDeviceType, isDark: Boolean): FlowPreset =
      if (isDark) PhoneDark else PhoneLight
}

// ---------------------------------------------------------------------------
// AGSL
// ---------------------------------------------------------------------------

private const val FLOW_AGSL =
    """
    uniform vec2 uResolution;
    uniform float uAnimTime;
    uniform vec4 uBound;
    uniform float uTranslateY;
    uniform vec3 uPoints[4];
    uniform vec2 uPointsAnim[4];
    uniform vec4 uColors[4];
    uniform float uAlphaMulti;
    uniform float uNoiseScale;
    uniform float uPointRadiusMulti;
    uniform float uSaturateOffset;
    uniform float uLightOffset;

    vec3 rgb2hsv(vec3 c) {
        vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
        vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
        vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
        float d = q.x - min(q.w, q.y);
        float e = 1.0e-10;
        return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
    }

    vec3 hsv2rgb(vec3 c) {
        vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
        vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
        return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
    }

    float hash(vec2 p) {
        vec3 p3 = fract(vec3(p.xyx) * 0.13);
        p3 += dot(p3, p3.yzx + 3.333);
        return fract((p3.x + p3.y) * p3.z);
    }

    float perlin(vec2 x) {
        vec2 i = floor(x); vec2 f = fract(x);
        float a = hash(i); float b = hash(i + vec2(1.0, 0.0));
        float c = hash(i + vec2(0.0, 1.0)); float d = hash(i + vec2(1.0, 1.0));
        vec2 u = f * f * (3.0 - 2.0 * f);
        return mix(a, b, u.x) + (c - a) * u.y * (1.0 - u.x) + (d - b) * u.x * u.y;
    }

    float gradientNoise(in vec2 uv) {
        return fract(52.9829189 * fract(dot(uv, vec2(0.06711056, 0.00583715))));
    }

    vec4 main(vec2 fragCoord) {
        vec2 vUv = fragCoord / uResolution;
        vUv.y = 1.0 - vUv.y;
        vec2 uv = vUv;
        uv -= vec2(0., uTranslateY);
        uv.xy -= uBound.xy;
        uv.xy /= uBound.zw;

        vec4 color = vec4(0.0);
        // 与 OS3 一致：噪声随 uAnimTime 平移；速度取 0.5（OS3 是 1.0），
        // 保留明显的流动感，又不至于快得像整块背景在往上滑。
        vec2 noiseOffset = vec2(-uAnimTime, -uAnimTime) * 0.5;
        float noiseValue = perlin(vUv * uNoiseScale + noiseOffset);

        for (int i = 0; i < 4; i++) {
            vec4 pointColor = uColors[i];
            pointColor.rgb *= pointColor.a;
            vec2 point = uPointsAnim[i];
            float rad = uPoints[i].z * uPointRadiusMulti;
            float d = distance(uv, point);
            float pct = smoothstep(rad, 0., d);
            color.rgb = mix(color.rgb, pointColor.rgb, pct);
            color.a = mix(color.a, pointColor.a, pct);
        }

        float oppositeNoise = smoothstep(0., 1., noiseValue);
        color.rgb /= color.a;
        vec3 hsv = rgb2hsv(color.rgb);
        hsv.y = mix(hsv.y, 0.0, oppositeNoise * uSaturateOffset);
        color.rgb = hsv2rgb(hsv);
        color.rgb += oppositeNoise * uLightOffset;
        color.a = clamp(color.a, 0., 1.);
        color.a *= uAlphaMulti;
        color += (10.0 / 255.0) * gradientNoise(fragCoord.xy) - (5.0 / 255.0);
        return vec4(color.rgb * color.a, color.a);
    }
    """
