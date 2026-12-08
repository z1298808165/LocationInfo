package com.locationinfo.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle

class MainActivity : ComponentActivity() {

  private companion object {
    /** 闪屏最短停留时间：略大于动画时长（880ms），保证动画每次都能完整播完。 */
    const val SPLASH_MIN_MS = 900L
  }

  private val permissionLauncher =
      registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        AppLog.add("Permission", "权限结果: $result")
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    // 闪屏动画自带 880ms（res/values*/themes.xml 的 windowSplashScreenAnimationDuration）。
    // 不调用 installSplashScreen() 时，系统在首帧就撤掉闪屏，动画会被截短（启动越快越短）；
    // 这里把闪屏固定保留 900ms，保证每次都能完整播完。
    val splash = installSplashScreen()
    val startedAt = SystemClock.elapsedRealtime()
    splash.setKeepOnScreenCondition { SystemClock.elapsedRealtime() - startedAt < SPLASH_MIN_MS }
    super.onCreate(savedInstanceState)
    // 必须在 super.onCreate() 之后：Activity 的主题是在 super 里挂到窗口上的，
    // 先 enableEdgeToEdge() 会被 Material.Light 的 windowLightStatusBar 覆盖回「黑色图标」，
    // 深色主题下状态栏的字和图标就变成黑底黑字（真机上几乎看不见）。
    enableEdgeToEdge()
    AppStore.init(this)
    requestRuntimePermissions()
    // 上次退出时还在模拟：把前台服务拉起来，路径推进 / tick 发布才能继续；
    // 即使服务起不来，Hook 侧也会用配置里的固定坐标兜底，模拟不会「莫名其妙失效」。
    if (AppStore.config.value.playing) {
      quietly { com.locationinfo.app.service.SimulationService.start(this) }
    }
    setContent {
      // 主题控制器：模式 + 动态取色参数（强调色 / 色彩风格 / 色彩标准）都来自「主题与外观」
      val config by AppStore.config.collectAsState()
      val appearance = config.appearance
      val mode = appearance.themeMode.toColorSchemeMode()
      // 强调色为空 = 跟随系统壁纸；解析失败也退回默认，避免整个 App 起不来
      val keyColor =
          remember(appearance.keyColorHex) {
            appearance.keyColorHex
                .takeIf { it.isNotBlank() }
                ?.let { hex ->
                  runCatching {
                        androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(hex))
                      }
                      .getOrNull()
                }
          }
      val colorSpec =
          remember(appearance.colorSpec) {
            ThemeColorSpec.entries.firstOrNull { it.name == appearance.colorSpec }
                ?: ThemeColorSpec.Spec2021
          }
      val paletteStyle =
          remember(appearance.paletteStyle) {
            ThemePaletteStyle.entries.firstOrNull { it.name == appearance.paletteStyle }
                ?: ThemePaletteStyle.TonalSpot
          }
      // 模式 / 强调色 / 风格 / 标准变化时重建控制器：ThemeController 的这些参数在构造时确定
      val controller =
          remember(mode, keyColor, colorSpec, paletteStyle) {
            ThemeController(
                colorSchemeMode = mode,
                keyColor = keyColor,
                colorSpec = colorSpec,
                paletteStyle = paletteStyle,
            )
          }
      MiuixTheme(controller = controller) {
        // 状态栏 / 导航栏图标反色（跟随实际生效的配色 / 地图瓦片）在 AppRoot 里做：
        // 那里才知道当前是不是地图页、地图用的是不是深色卫星瓦片
        AppRoot(window)
      }
    }
  }

  private fun requestRuntimePermissions() {
    val wanted =
        buildList {
              add(Manifest.permission.ACCESS_FINE_LOCATION)
              add(Manifest.permission.ACCESS_COARSE_LOCATION)
              if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
              add(Manifest.permission.READ_PHONE_STATE)
              if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_SCAN)
            }
            .filter {
              ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
    if (wanted.isNotEmpty()) {
      permissionLauncher.launch(wanted.toTypedArray())
    }
  }
}

/** 持久化的主题模式 → Miuix 的 ColorSchemeMode。 */
private fun com.locationinfo.app.core.model.ThemeMode.toColorSchemeMode(): ColorSchemeMode =
    when (this) {
      com.locationinfo.app.core.model.ThemeMode.SYSTEM -> ColorSchemeMode.System
      com.locationinfo.app.core.model.ThemeMode.LIGHT -> ColorSchemeMode.Light
      com.locationinfo.app.core.model.ThemeMode.DARK -> ColorSchemeMode.Dark
      com.locationinfo.app.core.model.ThemeMode.MONET_SYSTEM -> ColorSchemeMode.MonetSystem
      com.locationinfo.app.core.model.ThemeMode.MONET_LIGHT -> ColorSchemeMode.MonetLight
      com.locationinfo.app.core.model.ThemeMode.MONET_DARK -> ColorSchemeMode.MonetDark
    }
