package com.locationinfo.app.ui.screens.appearance

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.locationinfo.app.core.model.AppearanceConfig
import com.locationinfo.app.core.model.BottomBarStyle
import com.locationinfo.app.core.model.ThemeMode
import com.locationinfo.app.core.model.TopBarStyle
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.PrefSymbol
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.topBarScroll
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.Cycle
import top.yukonga.miuix.kmp.icon.symbol.FitToScreen
import top.yukonga.miuix.kmp.icon.symbol.PadDevice
import top.yukonga.miuix.kmp.icon.symbol.PaperTexture
import top.yukonga.miuix.kmp.icon.symbol.Stylus
import top.yukonga.miuix.kmp.icon.symbol.Tags
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.TopNavigation
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle

/** 主题与外观：主题模式、动态取色、顶栏/底栏样式、模糊、显示、手势。 */
@Composable
fun AppearanceScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val appearance = config.appearance

  fun update(transform: (AppearanceConfig) -> AppearanceConfig) {
    AppStore.update { it.copy(appearance = transform(it.appearance)) }
  }

  ScreenScaffold(title = "主题与外观", onBack = onBack) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      PreferenceGroup("主题") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = ThemeMode.entries.map { it.label },
            selectedIndex = ThemeMode.entries.indexOf(appearance.themeMode).coerceAtLeast(0),
            title = "主题模式",
            startAction = { PrefSymbol(MiuixIcons.Symbol.Theme) },
            onSelectedIndexChange = { index ->
              update { it.copy(themeMode = ThemeMode.entries[index]) }
            },
        )
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = TopBarStyle.entries.map { it.label },
            selectedIndex = TopBarStyle.entries.indexOf(appearance.topBarStyle).coerceAtLeast(0),
            title = "顶栏样式",
            startAction = { PrefSymbol(MiuixIcons.Symbol.TopNavigation) },
            onSelectedIndexChange = { index ->
              update { it.copy(topBarStyle = TopBarStyle.entries[index]) }
            },
        )
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = BottomBarStyle.entries.map { it.label },
            selectedIndex =
                BottomBarStyle.entries.indexOf(appearance.bottomBarStyle).coerceAtLeast(0),
            title = "底栏样式",
            startAction = { PrefSymbol(MiuixIcons.Symbol.PadDevice) },
            onSelectedIndexChange = { index ->
              update { it.copy(bottomBarStyle = BottomBarStyle.entries[index]) }
            },
        )
      }

      if (appearance.monetActive) {
        VerticalGap()
        PreferenceGroup("动态取色") {
          GlassDropdownPreference(
              backdrop = LocalGlassBackdrop.current,
              items = keyColorOptions.map { it.first },
              selectedIndex =
                  keyColorOptions
                      .indexOfFirst { it.second == appearance.keyColorHex }
                      .coerceAtLeast(0),
              title = "强调色",
              startAction = { PrefSymbol(MiuixIcons.Symbol.Stylus) },
              onSelectedIndexChange = { index ->
                update { it.copy(keyColorHex = keyColorOptions[index].second) }
              },
          )
          GlassDropdownPreference(
              backdrop = LocalGlassBackdrop.current,
              items = paletteStyleOptions.map { it.second },
              selectedIndex =
                  paletteStyleOptions
                      .indexOfFirst { it.first.name == appearance.paletteStyle }
                      .coerceAtLeast(0),
              title = "色彩风格",
              startAction = { PrefSymbol(MiuixIcons.Symbol.Tags) },
              onSelectedIndexChange = { index ->
                update { it.copy(paletteStyle = paletteStyleOptions[index].first.name) }
              },
          )
          GlassDropdownPreference(
              backdrop = LocalGlassBackdrop.current,
              items = colorSpecOptions.map { it.second },
              selectedIndex =
                  colorSpecOptions
                      .indexOfFirst { it.first.name == appearance.colorSpec }
                      .coerceAtLeast(0),
              title = "色彩标准",
              startAction = { PrefSymbol(MiuixIcons.Symbol.Cycle) },
              onSelectedIndexChange = { index ->
                update { it.copy(colorSpec = colorSpecOptions[index].first.name) }
              },
          )
        }
      }

      VerticalGap()
      PreferenceGroup("显示") {
        // 模糊效果属于「显示」：之前单独一张「模糊」卡片，语义上重复
        SwitchPreference(
            title = "模糊效果",
            // miuix-blur / AGSL 需要 Android 13+：低版本上开关点了不会有任何变化，
            // 官方示例也是包在 isRuntimeShaderSupported() 里才显示这一项。
            summary = if (isRuntimeShaderSupported()) null else "当前系统不支持（需要 Android 13 及以上）",
            enabled = isRuntimeShaderSupported(),
            startAction = { PrefSymbol(MiuixIcons.Symbol.PaperTexture) },
            checked = appearance.blurEnabled && isRuntimeShaderSupported(),
            onCheckedChange = { checked -> update { it.copy(blurEnabled = checked) } },
        )
        // 界面缩放：官方横向滑杆。拖动只改本地草稿，松手才写回配置，避免每帧落盘。
        var scaleDraft by remember { mutableFloatStateOf(appearance.uiScale) }
        LaunchedEffect(appearance.uiScale) { scaleDraft = appearance.uiScale }
        SliderPreference(
            value = scaleDraft,
            onValueChange = { scaleDraft = it },
            onValueChangeFinished = { update { it.copy(uiScale = scaleDraft) } },
            title = "界面缩放",
            valueText = "${(scaleDraft * 100).roundToInt()}%",
            valueRange = 0.8f..1.2f,
            // 官方「关键点」：滑杆上画出 80/90/100/110/120% 节点，靠近时磁吸，
            // 这样可以快速滑动也不会停在奇怪的比例上（之前只有离散 steps，没有节点）。
            showKeyPoints = true,
            keyPoints = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.2f),
            magnetThreshold = 0.01f,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            startAction = { PrefSymbol(MiuixIcons.Symbol.FitToScreen) },
        )
      }

      VerticalGap()
      PreferenceGroup("手势") {
        // 这一个开关同时管「转场动画」和「预测性返回」：NavDisplay 的页面切换动画就是手势返回的
        // 跟手预览，拆成两个开关没有意义（之前「预测性返回手势」也确实没被任何代码读取）。
        SwitchPreference(
            title = "预测性返回手势",
            summary =
                if (appearance.predictiveBackEnabled) {
                  "返回时上一页跟手滑出、下一层露出（页面切换也带转场动画）"
                } else {
                  "已关闭：返回立即切页，没有跟手预览与转场动画"
                },
            startAction = { PrefSymbol(MiuixIcons.Symbol.ChevronBackward) },
            checked = appearance.predictiveBackEnabled,
            onCheckedChange = { checked -> update { it.copy(predictiveBackEnabled = checked) } },
        )
      }

      VerticalGap(24)
    }
  }
}

/** 强调色（seed）：空串表示跟随系统壁纸。 */
private val keyColorOptions =
    listOf(
        "默认（跟随壁纸）" to "",
        "蓝" to "#3482FF",
        "青" to "#00A3A3",
        "绿" to "#00A15C",
        "黄" to "#C9A227",
        "橙" to "#E8730C",
        "红" to "#E9453C",
        "粉" to "#E45C9A",
        "紫" to "#8E5BF0",
        "棕" to "#8A6A5B",
    )

/** 色彩风格：Material Color Utilities 的 palette style。 */
private val paletteStyleOptions =
    listOf(
        ThemePaletteStyle.TonalSpot to "柔和",
        ThemePaletteStyle.Neutral to "中性",
        ThemePaletteStyle.Vibrant to "鲜艳",
        ThemePaletteStyle.Expressive to "表现力",
        ThemePaletteStyle.Rainbow to "彩虹",
        ThemePaletteStyle.FruitSalad to "果味",
        ThemePaletteStyle.Monochrome to "单色",
        ThemePaletteStyle.Fidelity to "保真",
        ThemePaletteStyle.Content to "内容色",
        ThemePaletteStyle.Cmf to "CMF",
    )

/** 色彩标准：2021 / 2025 两套 spec。 */
private val colorSpecOptions =
    listOf(ThemeColorSpec.Spec2021 to "2021 规范", ThemeColorSpec.Spec2025 to "2025 规范")
