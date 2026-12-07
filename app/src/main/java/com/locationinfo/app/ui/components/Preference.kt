package com.locationinfo.app.ui.components

/*
 * 官方 MIUIX Preference 组件的页面级封装。
 *
 * 页面统一使用官方 SwitchPreference / ArrowPreference /
 * OverlayDropdownPreference，并从本文件取分组容器、只读行与脚注，
 * 这样各页面的行内边距与文字层级不会再次各写一套。
 *
 * 行内边距走库默认值（16dp），不要再传 Metrics.rowPaddingH：官方组件的标题 / 摘要位置、
 * 点击热区与 SmallTitle 的分组标题是按 16dp 设计的，混用 20dp 会让行文字与分割线错位。
 * 未迁移的页面仍用 SwitchRow / SettingRow，等它们迁完再统一删掉旧封装。
 */

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 设置分组：分组标题 + 玻璃卡片，卡片内直接放官方 Preference 行（官方列表不画分割线）。 */
@Composable
fun PreferenceGroup(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
  if (title != null) SectionTitle(title)
  SectionCard(modifier = modifier.padding(horizontal = Metrics.pageMargin), content = content)
}

/** 行间分割线：左侧缩进与行文字对齐（官方 Preference 列表本身不画线，需要时由页面插入）。 */
/** 行首图标（MIUIX 符号版）：同一个页面里不要有两行用同一个图标，符号库按语义挑。 */
@Composable
fun PrefSymbol(symbol: VariableSymbol, tint: Color = MiuixTheme.colorScheme.onBackground) {
  Image(
      painter = rememberSymbolPainter(symbol),
      contentDescription = null,
      colorFilter = ColorFilter.tint(tint),
      modifier = Modifier.size(24.dp),
  )
}

/** 只读信息行（左侧标题 + 右侧取值），用于「当前环境」这类只看不改的分组。 */
@Composable
fun InfoPreference(
    title: String,
    value: String,
    valueColor: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    icon: Int? = null,
) {
  // 图标按标题语义取（见 infoIconOf），调用点不用每个都传；个别行要换图标时传 icon 覆盖。
  val resolvedIcon = icon ?: infoIconOf(title)
  BasicComponent(
      title = title,
      startAction =
          resolvedIcon?.let { drawable ->
            { AppIcon(icon = drawable, tint = MiuixTheme.colorScheme.onBackground) }
          },
      endActions = {
        Text(
            text = value,
            color = valueColor,
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            textAlign = TextAlign.End,
            maxLines = 2,
        )
      },
  )
}

/**
 * 只读行标题 → 图标（按语义）。
 *
 * 集中在这里而不是每个调用点传：这些标题都是固定文案，同一语义在多个页面复用（模板 / 记录数 / 信号…），集中一处能保证"同一类信息永远同一个图标"。
 */
private fun infoIconOf(title: String): Int? =
    when (title) {
      "模板",
      "当前模板",
      "已导入文件",
      "数据来源" -> R.drawable.ic_import
      "模拟状态",
      "运行状态",
      "状态",
      "可用状态",
      "生效条件",
      "LSPosed 服务" -> R.drawable.ic_info
      "接入点数量",
      "设备数量",
      "记录数" -> R.drawable.ic_scan
      "已连接网络",
      "已配对" -> R.drawable.ic_check
      "广播名称",
      "模板标识" -> R.drawable.ic_bluetooth
      "定位",
      "起点路点" -> R.drawable.ic_location
      "NDEF 类型" -> R.drawable.ic_nfc
      "路点数量",
      "总里程",
      "预计用时" -> R.drawable.ic_route
      "瓦片源" -> R.drawable.ic_map
      "搜索通道",
      "Key" -> R.drawable.ic_search
      "高德应用 Key",
      "高德 Web Key",
      "百度 AK",
      "Google Key",
      "SHA1" -> R.drawable.ic_settings
      else -> null
    }

/** 分组脚注：说明性小字。缩进对齐行文字（页边距 + 行内边距），不要再写魔法数字。 */
@Composable
fun PreferenceHint(text: String, modifier: Modifier = Modifier) {
  Text(
      text = text,
      fontSize = MiuixTheme.textStyles.footnote2.fontSize,
      color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
      modifier =
          modifier.padding(
              start = Metrics.pageMargin + PreferenceRowInset,
              end = Metrics.pageMargin,
              top = 6.dp,
              bottom = 4.dp,
          ),
  )
}

/**
 * 官方 Preference 行的左右内边距。
 *
 * 与 `BasicComponentDefaults.InsideMargin`（16dp）保持一致；提成常量只是为了让 [PreferenceHint] 跟行文字对齐时不用各写一个
 * 16.dp，改一处全站生效。
 */
val PreferenceRowInset: Dp = 16.dp
