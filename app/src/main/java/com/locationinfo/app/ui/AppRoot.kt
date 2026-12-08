package com.locationinfo.app.ui

import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.locationinfo.app.core.model.MapTileSource
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.components.BottomBarHeight
import com.locationinfo.app.ui.components.LocalAppearance
import com.locationinfo.app.ui.components.LocalBottomBarInset
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.LocalPlatformDensity
import com.locationinfo.app.ui.components.LocalSnackbarHostState
import com.locationinfo.app.ui.screens.apps.AppsScreen
import com.locationinfo.app.ui.screens.ble.BleScreen
import com.locationinfo.app.ui.screens.cellular.CellularScreen
import com.locationinfo.app.ui.screens.home.MapScreen
import com.locationinfo.app.ui.screens.log.LogScreen
import com.locationinfo.app.ui.screens.more.MoreScreen
import com.locationinfo.app.ui.screens.nfc.NfcScreen
import com.locationinfo.app.ui.screens.route.RouteScreen
import com.locationinfo.app.ui.screens.settings.MapSettingsScreen
import com.locationinfo.app.ui.screens.settings.SettingsScreen
import com.locationinfo.app.ui.screens.wifi.WifiScreen
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.MapAlbum
import top.yukonga.miuix.kmp.icon.symbol.Router
import top.yukonga.miuix.kmp.icon.symbol.SignalStrength
import top.yukonga.miuix.kmp.material.GlassStyles
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.nav.core.NavCornerClipMode
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavTransitions
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Top level destinations. Feature screens live in their own packages. */
enum class Dest(val key: String) : NavKey {
  MAP("map"),
  ROUTE("route"),
  CELLULAR("cellular"),
  MORE("more"),
  WIFI("wifi"),
  BLE("ble"),
  NFC("nfc"),
  CAMERA("camera"),
  APPS("apps"),
  SETTINGS("settings"),
  MAP_SERVICE("mapService"),
  LOG("log"),
  APPEARANCE("appearance"),
  ABOUT("about"),
}

private data class Tab(val dest: Dest, val icon: ImageVector, val label: String)

private val tabs =
    listOf(
        Tab(Dest.MAP, MiuixIcons.Symbol.MapAlbum.toImageVector(), "地图"),
        Tab(Dest.ROUTE, MiuixIcons.Symbol.Router.toImageVector(), "路径"),
        Tab(Dest.CELLULAR, MiuixIcons.Symbol.SignalStrength.toImageVector(), "基站"),
        Tab(Dest.MORE, MiuixIcons.Symbol.GridView.toImageVector(), "更多"),
    )

private val tabDests = tabs.map { it.dest }.toSet()

@Composable
fun AppRoot(window: Window) {
  val config by AppStore.config.collectAsState()
  // 界面缩放：放大 Compose 的 density（dp 与 sp 一起缩放），这才是「界面缩放」的语义。
  //
  // 必须包在 Scaffold **外层**：Scaffold 的弹窗 / 下拉浮层宿主（popupHost）与 content 是同级节点，
  // 把 LocalDensity 放在 content 里面（旧写法）会让弹窗、下拉、菜单仍按 100% 渲染——
  // 页面文字放大了、弹窗没变，就是「缩放没套到那个节点上」。官方示例同样是在 AppContent 外层提供。
  val baseDensity = LocalDensity.current
  val snackbarState = remember { SnackbarHostState() }
  // 悬浮底栏（胶囊）高度由 AppRootContent 按当前页面写入：Snackbar 要抬到胶囊上方，
  // 否则提示会压在玻璃底栏上。0 表示当前页没有悬浮底栏（二级页）。
  val snackbarBottomInset = remember { mutableStateOf(0.dp) }
  val uiScale = config.appearance.uiScale.let { if (it.isFinite()) it.coerceIn(0.8f, 1.2f) else 1f }
  val scaledDensity =
      remember(baseDensity, uiScale) {
        Density(density = baseDensity.density * uiScale, fontScale = baseDensity.fontScale)
      }
  CompositionLocalProvider(
      // 平台密度给「物理像素 ↔ CSS 像素」这类换算用（WebView 地图），不能用放大后的那份
      LocalPlatformDensity provides baseDensity,
      LocalDensity provides scaledDensity,
      LocalSnackbarHostState provides snackbarState,
  ) {
    // Miuix 的 Scaffold 在这里不负责布局，只用来提供「弹窗宿主」（LocalRootDialogStates /
    // MiuixPopupHost）：GlassDialog 必须在应用窗口内渲染，才能采样页面 Backdrop 做模糊；
    // 旧写法 WindowDialog 是独立窗口，采不到页面像素。因此容器色透明、insets 归零，
    // 页面仍然自己处理状态栏 / 导航栏。
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        // 官方提示层：页面通过 rememberMessenger() 往这里丢消息（代替散落的 Toast）
        snackbarHost = {
          Box(
              modifier = Modifier.fillMaxWidth().padding(bottom = snackbarBottomInset.value),
              contentAlignment = Alignment.BottomCenter,
          ) {
            SnackbarHost(state = snackbarState)
          }
        },
    ) { _ ->
      AppRootContent(window, onBottomBarInset = { snackbarBottomInset.value = it })
    }
  }
}

@Composable
private fun AppRootContent(window: Window, onBottomBarInset: (Dp) -> Unit) {
  val config by AppStore.config.collectAsState()
  // 首次启动引导：整屏显示，不走 NavDisplay（否则会露出底栏/顶栏）。同意后写 onboarded=true。
  if (!config.onboarded) {
    com.locationinfo.app.ui.screens.onboarding.OnboardingScreen(
        onFinish = { AppStore.update { it.copy(onboarded = true) } }
    )
    return
  }
  // 每次进入应用自动检查更新：只有发现新版本才弹窗，失败静默（结果同时写进运行日志）。
  com.locationinfo.app.ui.screens.about.AutoUpdatePrompt()

  // 返回栈直接用官方 miuix-nav 的 NavBackStack：
  // NavDisplay 的转场 + 预测性返回都靠它——手势时上层页面跟着手指缩/滑向边缘，
  // 下一层页面就在底下露出来（这才是官方的预测性返回观感）。
  val backStack =
      rememberSaveable(
          saver =
              listSaver<SnapshotStateList<NavKey>, String>(
                  save = { stack -> stack.map { (it as Dest).name } },
                  restore = { names ->
                    navBackStackOf(*names.map { name -> Dest.valueOf(name) }.toTypedArray())
                  },
              )
      ) {
        navBackStackOf(Dest.MAP)
      }
  val dest = backStack.lastOrNull() as? Dest ?: Dest.MAP
  val systemCornerRadius =
      rememberNavSystemCornerRadius().let { radius -> if (radius > 0.dp) radius else 24.dp }
  val activity = LocalContext.current as? android.app.Activity

  fun navigate(target: Dest) {
    if (backStack.lastOrNull() == target) return
    backStack.add(target)
  }

  // NavDisplay 只在栈里有上一级时接管返回；tab 根页要自己拦一层：先回地图，而不是直接退出 App.
  BackHandler(enabled = backStack.size == 1 && dest != Dest.MAP) { backStack[0] = Dest.MAP }

  fun goBack() {
    if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
  }

  // 整页共用一个 Backdrop：页面内容画进这一层，玻璃顶栏 / 玻璃导航栏再从这一层取样，
  // 于是「内容从玻璃下面穿过去」时能看到真实的模糊与折射。
  // 按官方写法（rememberBlurBackdrop）先把页面底色画进采样层：采样区域必须包含不透明背景，
  // 否则渐进模糊会采到透明像素，顶栏那块就是黑的。
  val pageSurface = MiuixTheme.colorScheme.surface
  val pageBackdrop = rememberLayerBackdrop {
    drawRect(pageSurface)
    drawContent()
  }
  // 地图页 / 路径页的主体是原生地图（WebView 或高德 SDK 的 SurfaceView），
  // Compose 的 GraphicsLayer 录不到这部分像素，采样只会得到空白，
  // 所以这两页把 backdrop 置空，玻璃导航栏退化成主题色胶囊。
  val sampling = dest != Dest.MAP && dest != Dest.ROUTE
  val showsTabBar = dest in tabDests
  // 底栏占位高度：官方 GlassNavigationBar 会按系统导航条自己加底部外边距
  // （<=16dp → 20dp / >=28dp → 系统值 / 其余 → 12+系统值），所以不能写死 112dp：
  // 三键导航实测 68+48=116dp（写死会压住最后一项），手势导航只有 68+24=92dp（写死会多留白）。
  val systemBottom =
      with(LocalDensity.current) { WindowInsets.navigationBars.getBottom(this).toDp() }
  val bottomBarMargin =
      when {
        systemBottom <= 16.dp -> 20.dp
        systemBottom >= 28.dp -> systemBottom
        else -> 12.dp + systemBottom
      }
  val bottomInset = if (showsTabBar) BottomBarHeight + bottomBarMargin else 0.dp
  // 把底栏占位回传给外层 Scaffold：Snackbar 用同一个值上移，避免压在胶囊上
  SideEffect { onBottomBarInset(bottomInset) }

  // 状态栏 / 导航栏图标反色：
  // - 普通页面：图标压在玻璃顶栏上，跟随实际生效的背景色（深色主题 → 白色图标）。
  //   只靠 enableEdgeToEdge() 不行，它取的是系统夜间模式，和「主题与外观」里的选择无关。
  // - 地图 / 路径页：状态栏下面是原生地图（没有 Compose 背景），按瓦片明暗决定，
  //   否则深色主题 + 浅色瓦片会出现「白图标压白地图」。
  val darkSystemBarIcons =
      when (dest) {
        Dest.MAP,
        Dest.ROUTE -> config.map.tileSource != MapTileSource.AMAP_SAT
        else -> MiuixTheme.colorScheme.surface.luminance() >= 0.5f
      }
  val view = LocalView.current
  SideEffect {
    WindowCompat.getInsetsController(window, view).apply {
      isAppearanceLightStatusBars = darkSystemBarIcons
      isAppearanceLightNavigationBars = darkSystemBarIcons
    }
  }

  // 界面缩放在 AppRoot 外层统一提供（见上），这里只管页面内容与玻璃栏。
  Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) {
    // 注意：不能在这里套 layerBackdrop —— 页面里的玻璃顶栏是 backdrop 的「消费者」，
    // 一旦被录进同一层，采样就会自己采样自己（RenderThread 递归到栈溢出）。
    // 每条滚动内容由 ScreenScaffold 自己录制，导航栏在这里采样同一份 Backdrop。
    CompositionLocalProvider(
        // 模糊开关：关掉时不再提供 Backdrop，玻璃组件退化成主题色表面。
        // 另加 isRuntimeShaderSupported()：minSdk 30 < miuix-blur 要求的 33，
        // 低版本上采样不会生效，但仍会整页录一个 GraphicsLayer（白掉 GPU 带宽）。
        LocalAppearance provides config.appearance,
        LocalGlassBackdrop provides
            if (sampling && config.appearance.blurEnabled && isRuntimeShaderSupported())
                pageBackdrop
            else null,
        LocalBottomBarInset provides bottomInset,
    ) {
      // 官方 NavDisplay：转场、手势返回、预测性返回（上层跟着手势走、下层在底下露出）
      // 全部由 miuix-nav 处理；关掉「页面切换动画」时用 NavTransitions.None（瞬时切换）。
      NavDisplay(
          backStack = backStack,
          onBack = {
            // NavDisplay 接管了系统返回：栈里还有上一级就弹栈；在 tab 根页就回地图；
            // 已经在地图（栈底）时退出 Activity，和之前 BackHandler 的行为一致。
            if (backStack.size > 1) goBack()
          },
          modifier = Modifier.fillMaxSize(),
          transition =
              if (config.appearance.predictiveBackEnabled) NavTransitions.MiuixDefault
              else NavTransitions.None,
          // 转场时页面圆角跟随屏幕圆角（官方 rememberNavSystemCornerRadius；取不到时退回 24dp），
          // 于是返回手势里上层页面是一个圆角卡片在滑动，而不是直角矩形。
          effects =
              NavDisplayEffects(
                  enableCornerClip = true,
                  cornerClipRadius = systemCornerRadius,
                  cornerClipMode = NavCornerClipMode.All,
              ),
      ) {
        entry<Dest> { route ->
          when (route) {
            Dest.MAP -> MapScreen(onOpenSettings = { navigate(Dest.SETTINGS) })
            Dest.ROUTE -> RouteScreen(onBack = { goBack() })
            Dest.CELLULAR -> CellularScreen(onBack = { goBack() })
            Dest.MORE ->
                MoreScreen(
                    onOpen = { key ->
                      navigate(Dest.entries.firstOrNull { it.key == key } ?: Dest.MORE)
                    }
                )
            Dest.WIFI -> WifiScreen(onBack = { goBack() })
            Dest.BLE -> BleScreen(onBack = { goBack() })
            Dest.NFC -> NfcScreen(onBack = { goBack() })
            Dest.CAMERA ->
                com.locationinfo.app.ui.screens.camera.CameraScreen(onBack = { goBack() })
            Dest.APPS -> AppsScreen(onBack = { goBack() })
            Dest.SETTINGS ->
                SettingsScreen(
                    onBack = { goBack() },
                    onOpenApps = { navigate(Dest.APPS) },
                    onOpenLog = { navigate(Dest.LOG) },
                    onOpenMap = { navigate(Dest.MAP_SERVICE) },
                )
            Dest.MAP_SERVICE -> MapSettingsScreen(onBack = { goBack() })
            Dest.LOG -> LogScreen(onBack = { goBack() })
            Dest.APPEARANCE ->
                com.locationinfo.app.ui.screens.appearance.AppearanceScreen(onBack = { goBack() })
            Dest.ABOUT -> com.locationinfo.app.ui.screens.about.AboutPage(onBack = { goBack() })
          }
        }
      }
      if (showsTabBar) {
        // 底栏样式（主题与外观 → 底栏样式）：
        // - HyperOS 4：悬浮胶囊（最宽 340dp，左右 24dp 外边距，Bionic 材质）
        // - 经典贴边：整条底栏贴屏幕两侧，不留外边距
        val classicBar =
            config.appearance.bottomBarStyle ==
                com.locationinfo.app.core.model.BottomBarStyle.CLASSIC
        Box(
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .then(if (classicBar) Modifier else Modifier.padding(horizontal = 24.dp)),
            contentAlignment = Alignment.Center,
        ) {
          GlassNavigationBar(
              items = tabs.map { GlassNavigationItem(icon = it.icon, label = it.label) },
              selectedIndex = tabs.indexOfFirst { it.dest == dest }.coerceAtLeast(0),
              onSelect = { index ->
                val target = tabs[index].dest
                // 切 tab = 把栈收敛回根再替换根（不要 clear 成空栈，NavDisplay 要求非空）
                if (backStack.size > 1) backStack.removeRange(1, backStack.size)
                if (backStack.firstOrNull() != target) backStack[0] = target
              },
              // 模糊开关同时管顶栏 / 底栏 / 弹窗：关掉后底栏也不再采样，退化成主题色胶囊
              backdrop =
                  if (sampling && config.appearance.blurEnabled && isRuntimeShaderSupported())
                      pageBackdrop
                  else null,
              modifier =
                  if (classicBar) Modifier.fillMaxWidth() else Modifier.widthIn(max = 340.dp),
              style = GlassStyles.BionicMediumNormal,
              height = BottomBarHeight,
          )
        }
      }
    }
  }
}
