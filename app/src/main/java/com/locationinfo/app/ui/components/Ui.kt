package com.locationinfo.app.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.basic.TopAppBarDefaults
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Bluetooth
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.Location
import top.yukonga.miuix.kmp.icon.symbol.Log1
import top.yukonga.miuix.kmp.icon.symbol.MapAlbum
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.Pause
import top.yukonga.miuix.kmp.icon.symbol.Play
import top.yukonga.miuix.kmp.icon.symbol.Router
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.SignalStrength
import top.yukonga.miuix.kmp.icon.symbol.Starred
import top.yukonga.miuix.kmp.icon.symbol.Tags
import top.yukonga.miuix.kmp.icon.symbol.Wifi63Bars
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Shared page frame: 玻璃顶栏 + 可滚动内容 + 可选悬浮按钮。
 *
 * 关键点：顶栏是**叠加**在内容之上的（不是把内容挤到下面）， 传出去的 [PaddingValues] 由页面放进滚动容器内部使用，
 * 这样卡片滚动时会从玻璃顶栏下面穿过去，顶栏才有东西可以模糊。 底部 padding 预留给悬浮玻璃导航栏（[LocalBottomBarInset]）。
 *
 * [overlay] 是叠在顶栏之上的一层（与顶栏、内容同一个根 `Box`）：官方玻璃菜单 （`GlassIconDropdownMenu`）要求菜单本体与它的按钮处于**同一个根
 * BoxScope**，就放在这里， 见 [TopBarMenu]。
 */
@Composable
fun ScreenScaffold(
    title: String,
    subtitle: String = "",
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: (@Composable () -> Unit)? = null,
    extraBottom: Dp = 0.dp,
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
  val backdrop = LocalGlassBackdrop.current
  val bottomInset = LocalBottomBarInset.current
  val density = LocalDensity.current
  // 官方顶栏滚动行为：大标题 —— 上滑收缩成小标题、下滑恢复
  val scrollBehavior = MiuixScrollBehavior()
  // 安全区 = 系统栏 ∪ 刘海：横向那份（横屏刘海 / 侧边导航条）只给「前景」用 ——
  // 顶栏标题与按钮、页面内容各吃一份，而顶栏背景带保持满幅，否则横屏时两侧会露出页面底色。
  val safeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
  val safeHorizontal = safeInsets.only(WindowInsetsSides.Horizontal)
  // 顶栏高度 = 安全区 + 52dp（TopAppBarDefaults.CollapsedHeight）。先给解析值占位，
  // 再由实测高度校正：字体缩放或刘海屏下解析值不一定准，硬编码会在首帧把内容顶到状态栏上。
  val estimatedTop =
      with(density) { safeInsets.getTop(this).toDp() + TopAppBarDefaults.CollapsedHeight }
  // 只取「最大实测高度」：顶栏收缩时高度会变小，跟着改 inset 会让内容在滚动中跳动。
  var barHeight by remember { mutableStateOf(estimatedTop) }
  // 「收起后」的真实高度：带 subtitle 或大字号时，收起高度是 52dp + 副标题行（官方
  // TopAppBar 布局里 contentTop = max(collapsedHeight, subtitleY + subtitleH + 8dp)），
  // 硬编码 52dp 会让内容比顶栏高 4~20dp、首项钻进玻璃色带里。收到底那一刻实测一次即可。
  var collapsedTop by remember { mutableStateOf(estimatedTop) }
  // 官方语义：内容真的压到顶栏下面（或越界回弹）时按钮才浮起 —— 对应
  // `scrollBehavior.state.contentOffset < -1 || overscrollOffset < -1`。
  // 用 derivedStateOf 包一层，只在 true/false 翻转时重组。
  val contentScrolled by
      remember(scrollBehavior) {
        derivedStateOf {
          val state = scrollBehavior.state
          state.contentOffset < -1f || state.overscrollOffset < -1f
        }
      }
  // 收起后的顶栏高度（实测）。滚动时内容按「当前顶栏高度」让位：
  // 顶栏一开始收缩，内容就跟着上移，不会出现「标题缩上去了、下面留一块空白」的呆滞感。
  // 放在 calculateTopPadding 里读 collapsedFraction：只触发重新布局，不会每帧重组整页。
  // 底部让位 = max(悬浮底栏高度, 系统导航条) + 页面额外留白：
  // 二级页没有悬浮底栏（bottomInset=0），旧写法会让最后一项被系统导航条压住。
  val systemNavBars = WindowInsets.navigationBars
  val bottomPadding =
      remember(bottomInset, density, extraBottom) {
        with(density) { maxOf(systemNavBars.getBottom(this).toDp(), bottomInset) + extraBottom }
      }
  val insets =
      remember(barHeight, collapsedTop, bottomPadding, scrollBehavior) {
        object : PaddingValues {
          override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = 0.dp

          override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = 0.dp

          override fun calculateTopPadding(): Dp {
            val collapse = scrollBehavior.state.collapsedFraction.coerceIn(0f, 1f)
            return barHeight - (barHeight - collapsedTop) * collapse
          }

          override fun calculateBottomPadding(): Dp = bottomPadding
        }
      }

  Box(Modifier.fillMaxSize()) {
    // 只有滚动内容进 Backdrop 的录制层；玻璃顶栏是自己这一层的「消费者」，
    // 把它也录进去就形成采样环（hwui 会在 RenderThread 里递归到栈溢出）。
    // 背景色必须画在录制层**内部**（所以 layerBackdrop 在前、background 在后）：
    // 否则图层里是透明像素，玻璃采样到透明 → 顶栏背景变成一块发黑的色块。
    // 官方示例同样是 rememberLayerBackdrop { drawRect(surface); drawContent() }。
    Box(
        Modifier.fillMaxSize()
            .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
            .background(MiuixTheme.colorScheme.surface)
            // 横屏刘海 / 侧边导航条：内容让出横向安全区（录制层仍是满幅，玻璃采样不受影响）
            .windowInsetsPadding(safeHorizontal)
            // 键盘：edge-to-edge 下窗口不再为 IME 让位（adjustResize 不生效），
            // 不补这层的话「新建模板」这类靠近底部的输入框会被键盘整块盖住。
            .imePadding()
    ) {
      CompositionLocalProvider(LocalTopBarScrollBehavior provides scrollBehavior) {
        content(insets)
      }
    }
    // 顶栏与它里面的按钮共享「是否已浮起」状态（官方把它也传给 glassPopupAnchor(floating = …)）
    CompositionLocalProvider(LocalTopBarContentScrolled provides contentScrolled) {
      GlassTopAppBar(
          title = title,
          isContentScrolled = contentScrolled,
          subtitle = subtitle,
          modifier =
              Modifier.align(Alignment.TopCenter).onSizeChanged { size ->
                val height = with(density) { size.height.toDp() }
                barHeight = maxOf(barHeight, height)
                // 收到底时的实测高度才是「收起高度」：平时不覆盖，避免滚动中途把预估改小
                if (scrollBehavior.state.collapsedFraction >= 0.95f) collapsedTop = height
              },
          // 官方写法：顶栏自己不再吃系统 inset（否则背景带也会被内缩，横屏两侧露出页面底），
          // 改由 contentModifier 只给前景加「横向安全区 + 顶部安全区」。
          defaultWindowInsetsPadding = false,
          contentModifier =
              Modifier.windowInsetsPadding(safeHorizontal)
                  .windowInsetsPadding(safeInsets.only(WindowInsetsSides.Top)),
          backdrop = backdrop,
          // 顶栏背景带 / 渐进模糊的 scrim 官方都按 MiuixTheme.colorScheme.surface 取色（surface 才是官方页面底色：
          // 深色 #000000、浅色 #F7F7F7），所以页面底也必须画 surface，否则深色下会在顶部压出一条
          // 比页面更黑的渐变块。这里不再自定义 bandBrush，交回官方默认。
          // 用官方默认：progressiveBlur = false（渐变底色 + 玻璃按钮采样）。
          // 之前开成 true 会对从栏下穿过的内容做最大 32dp 的渐进模糊，文字（比如「运行模式」）
          // 滑到栏下就被糊成一团，明显比官方观感更糊。
          // 渐进模糊跟随「主题与外观 → 顶栏样式」；默认模糊（false）与官方一致
          progressiveBlur =
              LocalAppearance.current.topBarStyle ==
                  com.locationinfo.app.core.model.TopBarStyle.PROGRESSIVE,
          scrollBehavior = scrollBehavior,
          expandable = true,
          navigationIcon = {
            if (onBack != null) {
              GlassIconButton(onClick = onBack) {
                // 官方玻璃按钮里的图标用 28dp 画布 + onSurface 前景色（普通按钮是 24dp / onBackground）
                AppIcon(
                    com.locationinfo.app.R.drawable.ic_back,
                    "返回",
                    tint = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.size(28.dp),
                )
              }
            }
          },
          actions = actions,
      )
    }
    if (floatingActionButton != null) {
      Box(
          modifier =
              Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = bottomInset + 16.dp)
      ) {
        floatingActionButton()
      }
    }
    // 页面级浮层（顶栏下拉菜单等）：画在顶栏之上，才有「从按钮展开成面板」的官方动效
    overlay()
  }
}

/**
 * 图标统一入口：优先用 MIUIX 官方符号图标（MiuixIcons.Symbol.*，与 HyperOS 桌面同源）， 没有对应符号的（NFC 标签以外的少数语义）才退回项目自带的
 * ic_*.xml。
 *
 * 映射按"语义"对齐，不要按名字硬凑：wifi→Wifi63Bars、cell→SignalStrength、nfc→Tags、
 * import→Import、export→Share、主题/设置→Settings、日志→Log1、地图→MapAlbum、应用→GridView…
 */
@Composable
fun AppIcon(
    @DrawableRes icon: Int,
    contentDescription: String? = null,
    tint: Color = MiuixTheme.colorScheme.onBackground,
    modifier: Modifier = Modifier.size(24.dp),
) {
  val symbol = symbolIconOf(icon)
  if (symbol != null) {
    Image(
        painter = rememberSymbolPainter(symbol),
        contentDescription = contentDescription,
        colorFilter = ColorFilter.tint(tint),
        modifier = modifier,
    )
    return
  }
  Image(
      painter = painterResource(id = icon),
      contentDescription = contentDescription,
      colorFilter = ColorFilter.tint(tint),
      modifier = modifier,
  )
}

/** 资源 id → MIUIX 官方符号图标；没有合适符号时返回 null（上层退回自带 drawable）。 */
private fun symbolIconOf(@DrawableRes icon: Int): VariableSymbol? =
    when (icon) {
      R.drawable.ic_wifi -> MiuixIcons.Symbol.Wifi63Bars
      R.drawable.ic_bluetooth -> MiuixIcons.Symbol.Bluetooth
      R.drawable.ic_nfc -> MiuixIcons.Symbol.Tags
      R.drawable.ic_cell -> MiuixIcons.Symbol.SignalStrength
      R.drawable.ic_location -> MiuixIcons.Symbol.Location
      R.drawable.ic_scan -> MiuixIcons.Symbol.Scan
      R.drawable.ic_add -> MiuixIcons.Symbol.Add
      R.drawable.ic_delete -> MiuixIcons.Symbol.Delete
      R.drawable.ic_star -> MiuixIcons.Symbol.Starred
      R.drawable.ic_import -> MiuixIcons.Symbol.Import
      R.drawable.ic_arrow_up -> MiuixIcons.Symbol.Share
      R.drawable.ic_settings -> MiuixIcons.Symbol.Settings
      R.drawable.ic_log -> MiuixIcons.Symbol.Log1
      R.drawable.ic_map -> MiuixIcons.Symbol.MapAlbum
      R.drawable.ic_apps -> MiuixIcons.Symbol.GridView
      R.drawable.ic_play -> MiuixIcons.Symbol.Play
      R.drawable.ic_pause -> MiuixIcons.Symbol.Pause
      // 返回 / 更多都用官方符号（和官方示例顶栏一致）
      R.drawable.ic_back -> MiuixIcons.Symbol.Back
      R.drawable.ic_more -> MiuixIcons.Symbol.More
      R.drawable.ic_info -> MiuixIcons.Symbol.Info
      R.drawable.ic_home -> MiuixIcons.Symbol.HomeScreen
      R.drawable.ic_search -> MiuixIcons.Symbol.Search
      R.drawable.ic_route -> MiuixIcons.Symbol.Router
      R.drawable.ic_edit -> MiuixIcons.Symbol.Edit
      R.drawable.ic_check -> MiuixIcons.Symbol.Link
      R.drawable.ic_chevron_right -> MiuixIcons.Symbol.ChevronForward
      else -> null
    }

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
  // 官方 SmallTitle 的默认 insideMargin 是 (start 28, top/bottom 8)，28 = 官方卡片外边距 12 + 行内边距 16。
  // 本项目的卡片外边距是 Metrics.pageMargin(12)，所以 start 直接给 pageMargin + PreferenceRowInset(16) = 28dp，
  // 让分组标题与卡片里的行文字同为 28dp；上下留官方默认的 8dp，不要再叠加 sectionTitleGap，
  // 否则标题离下面的卡片会明显偏大（之前 start 还多给了 6dp，看起来会往右偏一点）。
  // 注意是 28dp 不是 32dp：pageMargin 是 12 不是 16，按 16 算会让标题比行文字右移 4dp。
  SmallTitle(
      text = text,
      modifier = modifier,
      insideMargin =
          PaddingValues(
              start = Metrics.pageMargin + PreferenceRowInset,
              top = 8.dp,
              end = Metrics.pageMargin,
              bottom = 8.dp,
          ),
  )
}

/** Grouped container used across all settings-like pages. */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
  // 官方普通页面用 Card（surfaceContainer、圆角 16dp、insideMargin 0，行自己带 16dp 内边距）。
  // 之前用的 GlassCard 在不透明页面上只是一层淡色蒙层（GlassCard 本身不采样背景），
  // 和玻璃弹窗/底栏不是一套材质，深色下卡片边界几乎看不出来。
  Card(
      modifier = modifier.fillMaxWidth(),
      cornerRadius = CardDefaults.CornerRadius,
      insideMargin = CardDefaults.InsideMargin,
      content = content,
  )
}

/**
 * 破坏性操作的二次确认弹窗（删除模板 / 清空日志 / 恢复默认…）。
 *
 * 全部走 [AppDialog]（官方 GlassDialog），确认按钮用 Destructive 角色； 调用方用 `if (pending) ConfirmDialog(...)`
 * 控制显隐即可（AppDialog 内部会先播退场再回调）。
 */
@Composable
fun ConfirmDialog(
    title: String,
    summary: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmText: String = "删除",
    dismissText: String = "取消",
) {
  AppDialog(title = title, summary = summary, onDismiss = onDismiss) {
    androidx.compose.foundation.layout.Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
    ) {
      GlassDialogButton(
          onClick = onDismiss,
          modifier = Modifier.weight(1f),
          role = GlassDialogButtonRole.Normal,
      ) {
        Text(dismissText, style = MiuixTheme.textStyles.button)
      }
      GlassDialogButton(
          onClick = onConfirm,
          modifier = Modifier.weight(1f),
          role = GlassDialogButtonRole.Destructive,
      ) {
        Text(confirmText, style = MiuixTheme.textStyles.button)
      }
    }
  }
}

@Composable
fun DividerRow() {
  HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
}

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
  Button(
      onClick = onClick,
      modifier = modifier,
      enabled = enabled,
      insideMargin = ButtonDefaults.InsideMargin,
      // 用 MIUIX 的 primary 配色，文字颜色由内容色自动提供，避免出现"浅底白字"看不清的情况
      colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.buttonColorsPrimary(),
  ) {
    Text(
        text = text,
        maxLines = 2,
        softWrap = true,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
    )
  }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
  // 次要操作也用有底色的按钮：纯文字按钮在卡片/地图上容易看起来像普通文字
  Button(
      onClick = onClick,
      modifier = modifier,
      enabled = enabled,
      insideMargin = ButtonDefaults.InsideMargin,
      colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.buttonColors(),
  ) {
    Text(
        text = text,
        maxLines = 2,
        softWrap = true,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
    )
  }
}

@Composable
fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    clearContentDescription: String? = null,
) {
  InlineTextField(
      value = value,
      onValueChange = onValueChange,
      // 表单里字段是上下堆叠的：官方示例给每个 TextField 留 12dp 底部间距，
      // 这里统一加 10dp（之前字段紧挨着，看起来"挤在一起"）。
      modifier = modifier.fillMaxWidth().padding(bottom = 10.dp),
      label = label,
      placeholder = placeholder,
      keyboardType = keyboardType,
      enabled = enabled,
      singleLine = singleLine,
      clearContentDescription = clearContentDescription,
  )
}

/**
 * 表单区：把整页级别的输入框收进「与卡片同一个外边距」的容器里。
 *
 * 直接放在页面 Column 里的 `LabeledField` 会占满屏宽——比上面的卡片还宽一圈， 既不符合 MIUIX 的栅格（卡片外边距 12dp），也显得字段跟卡片没关系。
 */
@Composable
fun FormGroup(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
  androidx.compose.foundation.layout.Column(
      modifier = modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 4.dp),
      content = content,
  )
}

/**
 * 紧凑输入框（行内 / 列内用），与 [LabeledField] 共用一套 state 承载。
 *
 * 官方 0.9.5 起 `TextField(value: …)` 两个 overload 都已废弃，推荐 state 版本： `TextFieldState` 自己持有光标 / 选区 /
 * 组合状态，不需要调用点再拼 `TextFieldValue` 修光标。
 */
@Composable
fun InlineTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    clearContentDescription: String? = null,
) {
  val state = rememberTextFieldState(value)
  // 外部值变化（切换路点、模板、程序化写入）时同步；值相同就不动，避免打断输入
  LaunchedEffect(value) {
    if (value != state.text.toString()) state.setTextAndPlaceCursorAtEnd(value)
  }
  // 输入回传调用方：调用方过滤 / 格式化后的值会经上面的 LaunchedEffect 写回
  LaunchedEffect(state) {
    snapshotFlow { state.text.toString() }
        .collect { text -> if (text != value) onValueChange(text) }
  }
  TextField(
      state = state,
      // 内边距用官方默认（TextFieldDefaults.InsideMargin），不要再叠 16dp
      modifier = modifier,
      // 底色换成 surfaceContainerHigh：官方默认是 secondaryContainer，深色主题下它和卡片
      // 的 surfaceContainer 几乎同色，输入框几乎看不出边界（用户实测反馈"区分不明显"）。
      // 标签色用 onSurfaceVariantSummary，聚焦时边框仍是 primary。
      colors =
          TextFieldDefaults.textFieldColors(
              backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
              labelColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              borderColor = MiuixTheme.colorScheme.primary,
          ),
      label = label,
      useLabelAsPlaceholder = placeholder.isNotEmpty(),
      enabled = enabled,
      keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
      lineLimits = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.Default,
      trailingIcon =
          if (clearContentDescription != null) {
            {
              if (state.text.isNotEmpty()) {
                Box(
                    modifier =
                        Modifier.padding(end = 4.dp).size(36.dp).clip(CircleShape).clickable(
                            enabled = enabled
                        ) {
                          state.setTextAndPlaceCursorAtEnd("")
                          onValueChange("")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                  AppIcon(
                      R.drawable.ic_close,
                      clearContentDescription,
                      tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                      modifier = Modifier.size(16.dp),
                  )
                }
              }
            }
          } else {
            null
          },
  )
}

/**
 * 搜索框：官方 `TextField` + 右侧清除按钮。
 *
 * 之前列表里的搜索用 `LabeledField`，清空只能靠退格；给一个明确的 × 后， 清空一定会回写 `onValueChange("")`，列表也会立即恢复（避免"删了文字列表不恢复"）。
 */
@Composable
fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "搜索",
) {
  val state = rememberTextFieldState(value)
  LaunchedEffect(value) {
    if (value != state.text.toString()) state.setTextAndPlaceCursorAtEnd(value)
  }
  LaunchedEffect(state) {
    snapshotFlow { state.text.toString() }
        .collect { text -> if (text != value) onValueChange(text) }
  }
  TextField(
      state = state,
      modifier = modifier,
      colors =
          TextFieldDefaults.textFieldColors(
              backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
              labelColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              borderColor = MiuixTheme.colorScheme.primary,
          ),
      label = label,
      useLabelAsPlaceholder = true,
      lineLimits = TextFieldLineLimits.SingleLine,
      trailingIcon = {
        if (value.isNotEmpty()) {
          Box(
              modifier =
                  Modifier.padding(end = 4.dp).size(28.dp).clip(CircleShape).clickable {
                    state.setTextAndPlaceCursorAtEnd("")
                    onValueChange("")
                  },
              contentAlignment = Alignment.Center,
          ) {
            AppIcon(
                R.drawable.ic_close,
                "清除搜索",
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(16.dp),
            )
          }
        }
      },
  )
}

@Composable
fun StatusPill(text: String, color: Color, modifier: Modifier = Modifier) {
  Box(
      modifier =
          modifier
              .clip(RoundedCornerShape(50))
              .background(color.copy(alpha = 0.14f))
              .padding(horizontal = 12.dp, vertical = 5.dp)
  ) {
    Text(
        text = text,
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        fontWeight = FontWeight.Medium,
        color = color,
    )
  }
}

@Composable
fun Dot(color: Color, size: Int = 8) {
  Box(modifier = Modifier.size(size.dp).clip(CircleShape).background(color))
}

@Composable
fun EmptyHint(text: String, modifier: Modifier = Modifier) {
  Box(
      modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 28.dp),
      contentAlignment = Alignment.Center,
  ) {
    Text(
        text = text,
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
  }
}

@Composable
fun VerticalGap(height: Int = 16) {
  Spacer(Modifier.height(height.dp))
}
