package com.locationinfo.app.core.model

import kotlinx.serialization.Serializable

/** 主题模式（对应 Miuix 的 ColorSchemeMode）。 */
@Serializable
enum class ThemeMode(val key: String, val label: String) {
  SYSTEM("system", "跟随系统"),
  LIGHT("light", "浅色"),
  DARK("dark", "深色"),
  MONET_SYSTEM("monetSystem", "动态取色 · 跟随系统"),
  MONET_LIGHT("monetLight", "动态取色 · 浅色"),
  MONET_DARK("monetDark", "动态取色 · 深色"),
  ;

  companion object {
    fun of(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
  }
}

/** 顶栏样式。 */
@Serializable
enum class TopBarStyle(val key: String, val label: String) {
  BLUR("blur", "模糊"),
  PROGRESSIVE("progressive", "渐进模糊"),
  ;

  companion object {
    fun of(key: String?): TopBarStyle = entries.firstOrNull { it.key == key } ?: BLUR
  }
}

/** 底栏样式。 */
@Serializable
enum class BottomBarStyle(val key: String, val label: String) {
  CLASSIC("classic", "经典贴边"),
  HYPER_OS4("hyperos4", "HyperOS 4"),
  ;

  companion object {
    fun of(key: String?): BottomBarStyle = entries.firstOrNull { it.key == key } ?: HYPER_OS4
  }
}

/**
 * 主题与外观。
 *
 * `uiScale` 只影响界面密度（通过 CompositionLocal 缩放关键间距），不做位图缩放。 模糊在 Android 12 及以下（`minSdk 30 < miuix-blur
 * 要求的 33`）会退化为不透明玻璃表面， 页面里会给出可见提示，避免"开关点了没反应"。
 */
@Serializable
data class AppearanceConfig(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val topBarStyle: TopBarStyle = TopBarStyle.BLUR,
    val bottomBarStyle: BottomBarStyle = BottomBarStyle.HYPER_OS4,
    val blurEnabled: Boolean = true,
    val predictiveBackEnabled: Boolean = true,
    val uiScale: Float = 1.0f,
    /** 动态取色的强调色（seed color），空串 = 跟随壁纸默认色；存 `#RRGGBB`。 */
    val keyColorHex: String = "",
    /** 色彩标准：ThemeColorSpec 的名字（Spec2021 / Spec2025）。 */
    val colorSpec: String = "Spec2021",
    /** 色彩风格：ThemePaletteStyle 的名字（TonalSpot / Vibrant …）。 */
    val paletteStyle: String = "TonalSpot",
) {
  /** 当前模式是否是动态取色（Monet）——只有这几种模式才用得上强调色 / 风格 / 标准。 */
  val monetActive: Boolean
    get() =
        themeMode == ThemeMode.MONET_SYSTEM ||
            themeMode == ThemeMode.MONET_LIGHT ||
            themeMode == ThemeMode.MONET_DARK
}
