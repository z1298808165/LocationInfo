package com.locationinfo.app.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.locationinfo.app.R
import com.locationinfo.app.core.model.RunMode
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.RemoteBridge
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.PrefSymbol
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.topBarScroll
import com.locationinfo.app.ui.screens.coverage.CoverageSettingsScreen
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.Log2
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val satelliteOptions = listOf(8, 12, 18, 24, 32)
private val logLevelLabels = listOf("错误", "警告", "信息", "调试")

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenLog: () -> Unit,
    onOpenMap: () -> Unit,
) {
  val config by AppStore.config.collectAsState()
  val bridge by RemoteBridge.status.collectAsState()
  val scope by RemoteBridge.scope.collectAsState()
  val connected = bridge == RemoteBridge.Status.CONNECTED
  var confirmReset by remember { mutableStateOf(false) }
  var showCoverage by remember { mutableStateOf(false) }

  if (showCoverage) {
    CoverageSettingsScreen(onBack = { showCoverage = false })
    return
  }

  ScreenScaffold(title = "设置", onBack = onBack) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                // 先滚动、再让出顶栏高度：内容从玻璃顶栏下面穿过
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding),
    ) {
      PreferenceGroup("运行模式") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = RunMode.entries.map { it.label },
            selectedIndex = RunMode.entries.indexOf(config.mode).coerceAtLeast(0),
            title = "运行模式",
            startAction = {
              AppIcon(
                  R.drawable.ic_settings,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onSelectedIndexChange = { index -> AppStore.setMode(RunMode.entries[index]) },
        )
        InfoPreference(
            title = "LSPosed 服务",
            value =
                if (connected) {
                  "已连接 · 作用域 ${scope.size} 个"
                } else {
                  "未连接：请在 LSPosed 中启用模块并勾选作用应用"
                },
            valueColor =
                if (connected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
        )
        ArrowPreference(
            title = "作用应用",
            startAction = {
              AppIcon(
                  R.drawable.ic_apps,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = onOpenApps,
        )
        ArrowPreference(
            title = "地图服务",
            startAction = {
              AppIcon(
                  R.drawable.ic_map,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = onOpenMap,
        )
        ArrowPreference(
            title = "网络数据服务",
            startAction = { PrefSymbol(MiuixIcons.Symbol.Link) },
            onClick = { showCoverage = true },
        )
      }

      VerticalGap()
      PreferenceGroup("模拟内容") {
        SwitchPreference(
            title = "GNSS 卫星状态",
            startAction = {
              AppIcon(
                  R.drawable.ic_location,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = config.gnssSimulation,
            onCheckedChange = { checked -> AppStore.update { it.copy(gnssSimulation = checked) } },
        )
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = satelliteOptions.map { "$it" },
            selectedIndex = satelliteOptions.indexOf(config.satelliteCount).coerceAtLeast(0),
            title = "卫星数量",
            startAction = {
              AppIcon(
                  R.drawable.ic_star,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onSelectedIndexChange = { index ->
              AppStore.update { it.copy(satelliteCount = satelliteOptions[index]) }
            },
        )
      }

      VerticalGap()
      PreferenceGroup("调试与自动化") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = logLevelLabels,
            selectedIndex = config.logLevel.coerceIn(0, logLevelLabels.lastIndex),
            title = "日志等级",
            startAction = {
              AppIcon(
                  R.drawable.ic_log,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onSelectedIndexChange = { index -> AppStore.update { it.copy(logLevel = index) } },
        )
        SwitchPreference(
            title = "允许外部广播控制",
            startAction = {
              AppIcon(
                  R.drawable.ic_route,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = config.externalControl,
            onCheckedChange = { checked ->
              AppStore.update { it.copy(externalControl = checked) }
              ExternalControlToggle.apply(checked)
            },
        )
        ArrowPreference(
            title = "运行日志",
            startAction = { PrefSymbol(MiuixIcons.Symbol.Log2) },
            onClick = onOpenLog,
        )
        ArrowPreference(
            title = "恢复默认配置",
            startAction = { PrefSymbol(MiuixIcons.Symbol.Refresh) },
            onClick = { confirmReset = true },
        )
      }

      VerticalGap()
      PreferenceGroup("关于") {
        BasicComponent(
            title = "LocationInfo",
        )
        BasicComponent(title = "API", summary = "libxposed API 102")
        BasicComponent(title = "合规说明", summary = "仅用于已授权的测试、开发调试与研究")
      }

      PreferenceHint("改完开关 / 作用域后，目标应用需要强制停止再打开才会重新读取配置。")
      VerticalGap(24)
    }
  }

  if (confirmReset) {
    ConfirmDialog(
        title = "恢复默认配置",
        summary = "会重置运行模式、模拟坐标与四项能力的开关（模板与作用域保留），不可撤销。",
        confirmText = "恢复",
        onDismiss = { confirmReset = false },
        onConfirm = {
          confirmReset = false
          AppStore.update { cfg ->
            cfg.copy(
                mode = RunMode.APP_HOOK,
                location = com.locationinfo.app.core.model.LocationParams(),
                cellular = cfg.cellular.copy(enabled = false),
                wifi = cfg.wifi.copy(enabled = false),
                ble = cfg.ble.copy(enabled = false),
                nfc = cfg.nfc.copy(enabled = false),
            )
          }
          com.locationinfo.app.data.AppLog.add("Settings", "已恢复默认配置")
        },
    )
  }
}

private fun levelLabel(level: Int): String =
    when (level) {
      0 -> "仅错误"
      1 -> "警告及以上"
      2 -> "信息及以上（默认）"
      else -> "调试（详细）"
    }

private object ExternalControlToggle {
  fun apply(enabled: Boolean) {
    quietly {
      val context = com.locationinfo.app.LocationInfoApp.context()
      val component =
          android.content.ComponentName(
              context,
              com.locationinfo.app.control.ExternalControlReceiver::class.java,
          )
      context.packageManager.setComponentEnabledSetting(
          component,
          if (enabled) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
          else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
          android.content.pm.PackageManager.DONT_KILL_APP,
      )
    }
  }
}
