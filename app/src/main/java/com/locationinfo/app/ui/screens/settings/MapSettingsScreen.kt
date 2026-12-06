package com.locationinfo.app.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.model.GeocodeProvider
import com.locationinfo.app.core.model.MapTileSource
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppSignature
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.topBarScroll
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 地图服务与凭证设置。
 *
 * 瓦片走公开瓦片服务（高德瓦片带 GCJ-02 纠偏），搜索 / 逆地理编码按所选服务带上用户自己的 Key。 结构按 MIUIX 官方设置页重排：分组卡片 + 官方 Preference 行。
 */
@Composable
fun MapSettingsScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val map = config.map
  val context = LocalContext.current
  val messenger = rememberMessenger()
  // 签名只随安装包变化，读一次即可；高德 AppKey 必须和这两项严格对应
  val sha1List = remember(context) { AppSignature.sha1List(context) }
  val isDebugBuild = remember(context) { AppSignature.isDebugBuild(context) }

  var amapAppKey by remember(map.amapAppKey) { mutableStateOf(map.amapAppKey) }
  var amapWebKey by remember(map.amapWebKey) { mutableStateOf(map.amapWebKey) }
  var baiduAk by remember(map.baiduAk) { mutableStateOf(map.baiduAk) }
  var googleKey by remember(map.googleKey) { mutableStateOf(map.googleKey) }

  fun save() {
    AppStore.update {
      it.copy(
          map =
              it.map.copy(
                  amapAppKey = amapAppKey.trim(),
                  amapWebKey = amapWebKey.trim(),
                  baiduAk = baiduAk.trim(),
                  googleKey = googleKey.trim(),
              )
      )
    }
    AppLog.add("Map", "地图凭证已保存（搜索通道 ${map.provider.label}）")
  }

  ScreenScaffold(title = "地图服务", subtitle = map.keyHint(), onBack = onBack) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      PreferenceGroup("地图显示") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = MapTileSource.entries.map { it.label },
            selectedIndex = MapTileSource.entries.indexOf(map.tileSource).coerceAtLeast(0),
            title = "瓦片源",
            startAction = {
              AppIcon(
                  R.drawable.ic_map,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onSelectedIndexChange = { index ->
              val source = MapTileSource.entries[index]
              AppStore.update { it.copy(map = it.map.copy(tileSource = source)) }
              AppLog.add("Map", "瓦片源切换为 ${source.label}")
            },
        )
      }

      VerticalGap()
      PreferenceGroup("搜索与逆地理编码") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = GeocodeProvider.entries.map { it.label.substringBefore('（') },
            selectedIndex = GeocodeProvider.entries.indexOf(map.provider).coerceAtLeast(0),
            title = "搜索通道",
            startAction = {
              AppIcon(
                  R.drawable.ic_search,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onSelectedIndexChange = { index ->
              val provider = GeocodeProvider.entries[index]
              AppStore.update { it.copy(map = it.map.copy(provider = provider)) }
              AppLog.add("Map", "搜索通道切换为 ${provider.label}")
            },
        )
        InfoPreference(
            "可用状态",
            if (map.isReady()) "可用 · ${map.keyHint()}" else "缺少 Key",
            valueColor =
                if (map.isReady()) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
        )
        if (map.provider == GeocodeProvider.OSM) {
          InfoPreference("Key", "无需（Nominatim 免费，国内访问可能较慢）")
        }
      }

      // Key 输入框不再塞进卡片：字段统一在卡片外的 FormGroup，与卡片同宽
      if (map.provider != GeocodeProvider.OSM) {
        VerticalGap(8)
        FormGroup {
          when (map.provider) {
            GeocodeProvider.AMAP -> {
              LabeledField(
                  label = "高德应用 Key（AppKey）",
                  value = amapAppKey,
                  onValueChange = { amapAppKey = it },
                  placeholder = "高德开放平台 → 应用管理 → Android 平台 Key（绑定包名与签名 SHA1）",
              )
              LabeledField(
                  label = "高德 Web 服务 Key（可选，用于搜索）",
                  value = amapWebKey,
                  onValueChange = { amapWebKey = it },
                  placeholder = "应用 Key 不能调用 REST 接口，地点搜索需另建「Web 服务」Key",
              )
            }
            GeocodeProvider.BAIDU ->
                LabeledField(
                    label = "百度地图 AK（浏览器端）",
                    value = baiduAk,
                    onValueChange = { baiduAk = it },
                    placeholder = "百度地图开放平台 → 浏览器端 AK",
                )
            GeocodeProvider.GOOGLE ->
                LabeledField(
                    label = "Google Maps API Key",
                    value = googleKey,
                    onValueChange = { googleKey = it },
                    placeholder = "需启用 Geocoding API（按量计费）",
                )
            GeocodeProvider.OSM -> Unit
          }
        }
        PrimaryButton(
            text = "保存凭证",
            onClick = { save() },
            modifier =
                Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp),
        )
      }

      VerticalGap()
      PreferenceGroup("签名信息") {
        ArrowPreference(
            title = "包名",
            summary = context.packageName,
            onClick = { copyToClipboard(context, context.packageName) { messenger.show("包名已复制") } },
        )
        if (sha1List.isEmpty()) {
          InfoPreference("SHA1", "读取失败")
        } else {
          sha1List.forEachIndexed { index, sha1 ->
            ArrowPreference(
                title = if (index == 0) "SHA1" else "SHA1（第 ${index + 1} 个签名）",
                summary = sha1,
                onClick = { copyToClipboard(context, sha1) { messenger.show("SHA1 已复制") } },
            )
          }
        }
      }

      // 按钮不放进卡片（卡片只放设置行）：与其它页面的页级按钮一致
      VerticalGap(8)
      SecondaryButton(
          text = "一键复制包名 + SHA1",
          modifier =
              Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp),
          onClick = {
            val text = buildString {
              append("包名：")
              append(context.packageName)
              sha1List.firstOrNull()?.let { sha1 ->
                append('\n')
                append("SHA1：")
                append(sha1)
              }
            }
            copyToClipboard(context, text) { messenger.show("包名与 SHA1 已复制") }
          },
      )

      PreferenceHint(
          "高德控制台 → 应用管理 → 创建新应用 → 添加 Key，平台选「Android」，包名与 SHA1 填上面两项。" +
              if (isDebugBuild) "当前是 debug 包：debug keystore 的 SHA1 每台机器都不同，换机器 / 换签名后要在控制台新增 Key。"
              else ""
      )

      VerticalGap()
      PreferenceGroup("当前配置") {
        InfoPreference("瓦片源", map.tileSource.label)
        InfoPreference("搜索通道", map.provider.label)
        InfoPreference("高德应用 Key", mask(map.amapAppKey))
        InfoPreference("高德 Web Key", mask(map.amapWebKey))
        InfoPreference("百度 AK", mask(map.baiduAk))
        InfoPreference("Google Key", mask(map.googleKey))
      }

      VerticalGap(24)
    }
  }
}

private fun mask(key: String): String =
    when {
      key.isBlank() -> "未配置"
      key.length <= 8 -> "已配置"
      else -> key.take(4) + "****" + key.takeLast(4)
    }

private fun copyToClipboard(context: Context, text: String, onCopied: () -> Unit) {
  runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("LocationInfo", text))
      }
      .onSuccess { onCopied() }
}
