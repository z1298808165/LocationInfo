package com.locationinfo.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 页面内容的「背景采样层」（Miuix Backdrop）。
 *
 * 玻璃组件（[top.yukonga.miuix.kmp.glass.GlassTopAppBar] / `GlassNavigationBar` /
 * `Modifier.glassPanel`）通过它读取自己背后真正画出来的像素再做实时模糊与折射， 这就是「内容从玻璃下面穿过去」的效果来源。
 *
 * 值为 `null` 表示当前页面没有可采样的图层：例如地图页由原生 WebView / 高德 SDK 绘制， Compose 的 GraphicsLayer
 * 录制不到这部分像素，采样只会得到黑块或纯色， 因此这些页面把 `null` 传下去，让玻璃退化为主题色表面。
 */
val LocalGlassBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

/**
 * 系统原始密度（**没有**被「界面缩放」放大过的那一份）。
 *
 * 官方示例在 `LocalDensity provides appDensity` 之前另存一份平台密度，给「物理像素 ↔ CSS 像素」 这类换算用：WebView 内部的 CSS px
 * 只和系统 density 有关，界面缩放调到 120% 时若还用放大后的 density 去算，Leaflet 拿到的尺寸就只有真实视口的 83%（地图缩在左上角、选点偏移）。
 */
val LocalPlatformDensity = staticCompositionLocalOf<Density?> { null }

/**
 * 无 Backdrop 页面的悬浮面板（地图 / 路径页的控制卡、信息条）。
 *
 * 走官方 `Modifier.glassPanel` 的「无 backdrop 回退」：阴影 + 描边 + 回退底色 （`colorScheme.background` 97%），而不是手写
 * `surface.copy(alpha = 0.94f)`。 官方 `guide/glass.md` 就是这么处理"页面像素采不到"的场景的；自造 alpha 会让地图卡
 * 和设置页卡片/玻璃弹窗的"厚度"对不上（深色下尤其明显）。
 */
@Composable
fun Modifier.floatingSurface(cornerRadius: Dp): Modifier {
  val shape = remember(cornerRadius) { GlassShape(cornerRadius) }
  val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
  val stroke = GlassEdgeStrokes.forTheme(isDark)
  val fill = MiuixTheme.colorScheme.background.copy(alpha = 0.97f)
  return glassPanel(
      backdrop = null,
      shape = shape,
      stroke = stroke,
      shadow = GlassShadows.Regular,
      fallback = Modifier.clip(shape).background(fill),
  )
}

/**
 * 无 Scaffold 页面（地图 / 路径）顶部栏的安全区：系统栏 ∪ 刘海。
 *
 * 横向那份同样要加：横屏时如果只有 statusBars 的顶部 inset，卡片会压进左侧刘海； 只作用于「顶部 + 横向」，底部让位交给 [LocalBottomBarInset]。
 */
@Composable
fun Modifier.safeAreaTopBar(): Modifier {
  val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
  return windowInsetsPadding(insets.only(WindowInsetsSides.Horizontal))
      .windowInsetsPadding(insets.only(WindowInsetsSides.Top))
}

/** 无 Scaffold 页面底部悬浮卡的横向安全区（横屏刘海 / 侧边导航条）。 */
@Composable
fun Modifier.safeAreaHorizontal(): Modifier {
  val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
  return windowInsetsPadding(insets.only(WindowInsetsSides.Horizontal))
}

/** 当前外观配置（顶栏样式 / 模糊开关 / 底栏样式等），由 AppRoot 统一提供。 */
val LocalAppearance:
    androidx.compose.runtime.ProvidableCompositionLocal<
        com.locationinfo.app.core.model.AppearanceConfig
    > =
    androidx.compose.runtime.staticCompositionLocalOf {
      com.locationinfo.app.core.model.AppearanceConfig()
    }

val LocalBottomBarInset = staticCompositionLocalOf<Dp> { 0.dp }

/**
 * 悬浮玻璃底栏的胶囊高度。
 *
 * 底部占位 = 这个高度 + 官方 `GlassNavigationBar` 自己按系统导航条加的底部外边距 （见 AppRoot，别再写死总高度）；改这里要同步 `AppRoot` 里
 * `GlassNavigationBar(height = …)`。
 */
val BottomBarHeight: Dp = 68.dp

/**
 * 顶栏滚动行为（官方 `MiuixScrollBehavior`）。
 *
 * 页面把 [topBarScroll] 挂到滚动容器上，玻璃顶栏就会按官方行为走： 大标题随上滑收缩成小标题、下滑再展开。
 */
val LocalTopBarScrollBehavior = staticCompositionLocalOf<ScrollBehavior?> { null }

/**
 * 当前顶栏是否已经「浮在内容之上」（内容已经压到栏下 / 越界回弹）。
 *
 * 官方把同一个状态传给 `glassPopupAnchor(floating = …)`：它决定弹出面板在「从按钮展开」的 过渡里按悬浮曲线还是按普通曲线走，写死 true
 * 会让面板和顶栏收起状态脱节。
 */
val LocalTopBarContentScrolled = staticCompositionLocalOf { false }

/** 把当前页面的滚动事件交给顶栏；没有顶栏（比如地图页）时原样返回。 */
@Composable
fun Modifier.topBarScroll(enableScrollEndHaptic: Boolean = true): Modifier {
  val behavior = LocalTopBarScrollBehavior.current ?: return this
  val state = behavior.state
  // 回调必须 remember：OverscrollNode.update() 用身份比较判断是否重装，
  // 每次重组都新建 lambda 会让它先写 0f 再写回上次的值，回弹时顶栏状态抖一下。
  val onOffsetChanged: (Float) -> Unit =
      remember(state) { { offset -> state.overscrollOffset = offset } }
  // 顺序与官方 pageScrollModifiers 一致：先 overScrollVertical（把越界量写进 state.overscrollOffset，
  // 回弹时顶栏也能跟着展开），再挂 nestedScroll 连接。
  return this.then(if (enableScrollEndHaptic) Modifier.scrollEndHaptic() else Modifier)
      .overScrollVertical(onOffsetChanged = onOffsetChanged)
      .nestedScroll(behavior.nestedScrollConnection)
      .fillMaxHeight()
}
