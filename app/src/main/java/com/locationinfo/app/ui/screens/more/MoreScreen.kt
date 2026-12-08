package com.locationinfo.app.ui.screens.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.RemoteBridge
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PrefSymbol
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SectionCard
import com.locationinfo.app.ui.components.SectionTitle
import com.locationinfo.app.ui.components.StatusPill
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.topBarScroll
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Background
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun MoreScreen(onOpen: (String) -> Unit) {
  val config by AppStore.config.collectAsState()
  val bridge by RemoteBridge.status.collectAsState()

  ScreenScaffold(title = "更多", extraBottom = 28.dp) { padding ->
    Column(
        Modifier.fillMaxSize()
            // 先滚动、再让出顶栏高度：卡片从玻璃顶栏下面穿过去，顶栏才有内容可模糊
            .topBarScroll()
            .verticalScroll(rememberScrollState(), overscrollEffect = null)
            // 传 PaddingValues 对象本身：各 calculate*Padding 在布局期求值，
            // 组合期直接调 calculateTopPadding() 会让顶栏每收一帧就重组整页。
            .padding(padding)
    ) {
      SectionTitle("环境模拟")
      SectionCard(Modifier.padding(horizontal = Metrics.pageMargin)) {
        Entry(
            icon = R.drawable.ic_wifi,
            title = "Wi-Fi 模拟",
            summary =
                if (config.wifi.enabled) "已启用 · ${config.wifiProfiles.size} 个场景"
                else "虚拟热点、扫描结果与连接信息",
            onClick = { onOpen("wifi") },
        )
        Entry(
            icon = R.drawable.ic_bluetooth,
            title = "蓝牙模拟",
            summary =
                if (config.ble.enabled) "已启用 · ${config.bleProfiles.size} 个场景"
                else "经典蓝牙与 BLE 广播/扫描",
            onClick = { onOpen("ble") },
        )
        Entry(
            icon = R.drawable.ic_nfc,
            title = "NFC 模拟",
            summary =
                if (config.nfc.enabled) "已启用 · ${config.nfcProfiles.size} 个标签"
                else "Reader Mode 标签注入与 NDEF 读取",
            onClick = { onOpen("nfc") },
        )
        Entry(
            icon = R.drawable.ic_camera,
            title = "虚拟摄像头",
            summary =
                if (config.camera.enabled) "已启用 · ${config.camera.media.size} 个素材"
                else "把相机画面替换成视频或图片",
            onClick = { onOpen("camera") },
        )
      }

      VerticalGap()
      SectionTitle("生效范围")
      SectionCard(Modifier.padding(horizontal = Metrics.pageMargin)) {
        Entry(
            icon = R.drawable.ic_map,
            title = "地图服务",
            summary = "瓦片源与高德 / 百度 / Google 凭证",
            onClick = { onOpen("mapService") },
        )
        Entry(
            icon = R.drawable.ic_apps,
            title = "作用应用",
            summary = "${config.scope.packages.size} 个应用",
            onClick = { onOpen("apps") },
        )
        Entry(
            icon = R.drawable.ic_log,
            title = "运行日志",
            summary = "Hook 与模拟过程记录",
            onClick = { onOpen("log") },
        )
        Entry(
            icon = R.drawable.ic_settings,
            symbol = MiuixIcons.Symbol.Background,
            title = "主题与外观",
            summary = "主题模式、顶栏/底栏样式、模糊与手势",
            onClick = { onOpen("appearance") },
        )
        Entry(
            icon = R.drawable.ic_settings,
            title = "设置",
            summary = "运行模式、坐标系、外部控制",
            onClick = { onOpen("settings") },
        )
        Entry(
            icon = R.drawable.ic_info,
            title = "关于",
            summary = "项目简介、免责声明与版本信息",
            onClick = { onOpen("about") },
        )
      }

      VerticalGap()
      SectionCard(Modifier.padding(horizontal = Metrics.pageMargin)) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column {
            Text(
                "LocationInfo",
                fontSize = MiuixTheme.textStyles.body1.fontSize,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "libxposed API 102 · 仅用于授权测试",
                fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
          }
          StatusPill(
              text = if (bridge == RemoteBridge.Status.CONNECTED) "已激活" else "未激活",
              color =
                  if (bridge == RemoteBridge.Status.CONNECTED) MiuixTheme.colorScheme.primary
                  else MiuixTheme.colorScheme.error,
          )
        }
      }
    }
  }
}

@Composable
private fun Entry(
    icon: Int,
    title: String,
    summary: String,
    onClick: () -> Unit,
    symbol: VariableSymbol? = null,
) {
  ArrowPreference(
      title = title,
      summary = summary,
      startAction = {
        // 有官方符号就用符号：「设置」和「主题与外观」不能共用一个齿轮图标
        if (symbol != null) PrefSymbol(symbol)
        else AppIcon(icon, contentDescription = null, tint = MiuixTheme.colorScheme.onBackground)
      },
      onClick = onClick,
  )
}
