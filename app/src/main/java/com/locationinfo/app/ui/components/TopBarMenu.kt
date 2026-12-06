package com.locationinfo.app.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 玻璃顶栏图标画布：官方 GlassIconButton 内是 28dp（普通图标行仍是 24dp）。 */
private val TopBarMenuIconSize = 28.dp

/**
 * 顶栏「图标 + 下拉菜单」的状态：按钮锚点 + 展开状态，两者必须成对使用。
 *
 * 官方 `GlassIconDropdownMenu` 的约束有两条，缺一条就会出现「按钮是平的 / 弹层样式不对」：
 * 1. 按钮本身必须是 [GlassIconButton]，并用 `Modifier.glassPopupAnchor(anchor)` 上报自己的位置和玻璃材质； 圆形底、模糊、材质都由顶栏的
 *    header context 驱动，自己画一个 `Box` + `background` 是仿不出来的 （收缩顶栏时不会跟着浮起，展开后也无法作为弹层的「起点」）。
 * 2. 菜单本体必须和按钮在**同一个根 BoxScope** 里：放在 [ScreenScaffold] 的 `overlay` 槽， 而不是塞进 `actions` 里（`actions`
 *    是顶栏内部的 Row，弹层会被栏裁切/层级压低）。
 */
@Stable
class TopBarMenuState internal constructor(val anchor: GlassPopupAnchor) {
  var expanded by mutableStateOf(false)
    internal set

  internal fun toggle() {
    expanded = !expanded
  }

  internal fun dismiss() {
    expanded = false
  }
}

/** 创建顶栏菜单状态（内部持有官方 [GlassPopupAnchor]，页面不要自己再造一个）。 */
@Composable
fun rememberTopBarMenuState(): TopBarMenuState {
  val anchor = rememberGlassPopupAnchor()
  return remember(anchor) { TopBarMenuState(anchor) }
}

/**
 * 顶栏菜单按钮：和左侧返回键完全同一套 [GlassIconButton]。
 *
 * `floating = true` 与官方示例一致：顶栏收起后按钮随内容一起浮起，圆形玻璃底由顶栏的 materialProgress 驱动，不再需要页面自己判断滚动状态。
 */
@Composable
fun TopBarMenuButton(
    state: TopBarMenuState,
    @DrawableRes icon: Int,
    contentDescription: String?,
) {
  // 与顶栏的「已浮起」状态联动：官方示例传的是 contentUnderTopBar，写死 true 会让
  // 展开过渡里的面板透明度/缩放不跟随顶栏是否收起。
  val floating = LocalTopBarContentScrolled.current
  GlassIconButton(
      onClick = state::toggle,
      modifier =
          Modifier.glassPopupAnchor(
              anchor = state.anchor,
              // 44dp 按钮的正圆 = 半径 22dp
              cornerRadius = GlassTopAppBarDefaults.ButtonSize / 2,
              floating = floating,
          ),
  ) {
    AppIcon(
        icon = icon,
        contentDescription = contentDescription,
        // 玻璃表面上的前景色是 onSurface（普通页面图标用 onBackground）
        tint = MiuixTheme.colorScheme.onSurface,
        modifier = Modifier.size(TopBarMenuIconSize).glassPopupAnchorContent(state.anchor),
    )
  }
}

/**
 * 菜单本体：必须放进 [ScreenScaffold] 的 `overlay` 槽（与 [TopBarMenuButton] 同一个根 BoxScope）。
 *
 * 未展开时也要一直组合（官方展开/收起动效依赖它留在树上），所以外面不要再套 `if (expanded)`。
 */
@Composable
fun BoxScope.TopBarMenu(
    state: TopBarMenuState,
    @DrawableRes icon: Int,
    entries: List<DropdownEntry>,
) {
  GlassIconDropdownMenu(
      show = state.expanded,
      onDismissRequest = state::dismiss,
      anchor = state.anchor,
      // 收起过程中官方会把按钮内容「搬进」面板做过渡，这里给一份同样的图标
      anchorContent = {
        AppIcon(
            icon = icon,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.size(TopBarMenuIconSize),
        )
      },
      entries = entries,
      // 采样页面 Backdrop：菜单展开后是同一套玻璃材质；模糊关掉时这里是 null，退化为不透明面板
      backdrop = LocalGlassBackdrop.current,
  )
}
