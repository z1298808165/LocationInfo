package com.locationinfo.app.ui.components

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 全站布局度量（对齐 MIUIX 官方页面的栅格：卡片外边距 12dp、行内边距 16dp、分组标题缩进 28dp）。
 *
 * 官方 `Card` / `CardSegment` 的 `outerHorizontalPadding = 12.dp`、`SmallTitle.InsideMargin = 28.dp`；
 * 文字距屏幕边缘 = 12 + 16 = **28dp**。旧实现按参考项目写成 16/32，卡片窄 8dp、文字右移 4dp， 长标题换行位置和官方截图对不上。
 */
object Metrics {
  /** 页面左右边距（官方卡片外边距 12dp）。 */
  val pageMargin: Dp = 12.dp

  /** 卡片（分组）圆角。 */
  val cardCorner: Dp = 24.dp

  /** 卡片内部左右内边距：行文字的起点。与官方 `BasicComponentDefaults.InsideMargin` 一致（16dp）。 */
  val rowPaddingH: Dp = 16.dp

  /** 行内纵向内边距。 */
  val rowPaddingV: Dp = 9.dp

  /** 行最小高度。 */
  val rowMinHeight: Dp = 56.dp

  /** 行首图标底座尺寸。 */
  val iconSize: Dp = 30.dp

  /** 行首图标底座圆角。 */
  val iconCorner: Dp = 9.dp

  /** 图标与文字的间距。 */
  val iconGap: Dp = 14.dp

  /** 行标题字号 / 行高。 */
  val titleSize: TextUnit = 16.sp
  val titleLineHeight: TextUnit = 20.sp

  /** 行副标题字号。 */
  val summarySize: TextUnit = 11.sp

  /** 分组标题与卡片之间的间距：用官方 `SmallTitle` 自带的上下 8dp，不再单独加 token。 */

  /** 分组之间的纵向间距。 */
  val groupSpacing: Dp = 12.dp
}
