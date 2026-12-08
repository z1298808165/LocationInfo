package com.locationinfo.app.ui.screens.apps

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.locationinfo.app.R
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.data.AppInventory
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.RemoteBridge
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SearchField
import com.locationinfo.app.ui.components.SectionCard
import com.locationinfo.app.ui.components.StatusPill
import com.locationinfo.app.ui.components.TopBarMenu
import com.locationinfo.app.ui.components.TopBarMenuButton
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.rememberTopBarMenuState
import com.locationinfo.app.ui.components.topBarScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AppsScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val bridge by RemoteBridge.status.collectAsState()
  val lsposedScope by RemoteBridge.scope.collectAsState()
  val context = androidx.compose.ui.platform.LocalContext.current
  var apps by remember { mutableStateOf<List<AppInventory.Entry>>(emptyList()) }
  // 「显示系统应用」打开后才补扫的这一批：包含没有启动图标的系统包（systemui / phone / provider…），
  // 默认列表只扫桌面图标那批，否则用户会以为这个开关没用。
  var systemPackages by remember { mutableStateOf<List<AppInventory.Entry>>(emptyList()) }
  var query by remember { mutableStateOf("") }
  var showSystem by
      remember(config.scope.excludeSystemApps) {
        mutableStateOf(config.scope.excludeSystemApps.not())
      }
  // 正在单独配置的应用（点应用名进入），null 表示没打开弹窗
  var editingPackage by remember { mutableStateOf<String?>(null) }
  // 顶栏「更多」菜单：按钮与菜单本体共用同一个锚点（官方的 GlassIconButton +
  // GlassIconDropdownMenu 一套），菜单本体放在 ScreenScaffold 的 overlay 槽里。
  val topBarMenu = rememberTopBarMenuState()
  val messenger = rememberMessenger()
  val scope = rememberCoroutineScope()
  // 「注入全部应用」的二次确认
  var confirmingAll by remember { mutableStateOf(false) }

  LaunchedEffect(context) {
    // 先用磁盘缓存秒开（上次的结果），再后台刷新。
    // 旧实现每次都对「所有已安装应用」做 getApplicationLabel，几百个应用要好几秒。
    apps = withContext(Dispatchers.IO) { AppInventory.loadCached(context) }
    apps = withContext(Dispatchers.IO) { AppInventory.refresh(context) }
  }

  // 打开「显示系统应用」时补扫系统包；关掉时保留（再打开不用重扫）
  LaunchedEffect(showSystem, context) {
    if (showSystem) {
      systemPackages = withContext(Dispatchers.IO) { AppInventory.loadSystemPackages(context) }
    }
  }

  val allApps =
      remember(apps, systemPackages) { (apps + systemPackages).distinctBy { it.packageName } }

  // 勾选的应用排在最上面，方便回看/取消；其余按名称排序。
  // 「是否已勾选」取模块配置；LSPosed 作用域是另一回事，见顶部提示条。
  val selectedPackages = config.scope.packages
  val filtered =
      allApps
          .filter { app ->
            (showSystem || !app.system) &&
                (query.isBlank() ||
                    app.label.contains(query, true) ||
                    app.packageName.contains(query, true))
          }
          .sortedWith(
              compareByDescending<AppInventory.Entry> { selectedPackages.contains(it.packageName) }
                  .thenBy { it.label.lowercase() }
          )

  // 右上角菜单项：官方 DropdownItem（selected 自己画勾），点整行切换
  val menuEntries =
      remember(showSystem, config.scope.hookAllApps) {
        listOf(
            DropdownEntry(
                items =
                    listOf(
                        DropdownItem(
                            text = "显示系统应用",
                            selected = showSystem,
                            onClick = {
                              val next = !showSystem
                              showSystem = next
                              AppStore.update {
                                it.copy(scope = it.scope.copy(excludeSystemApps = !next))
                              }
                            },
                        ),
                        DropdownItem(
                            text = "注入全部应用",
                            selected = config.scope.hookAllApps,
                            onClick = {
                              if (config.scope.hookAllApps) {
                                // 关掉「默认全部注入」：只改开关，作用域里的应用不会自动移除
                                AppStore.update {
                                  it.copy(scope = it.scope.copy(hookAllApps = false))
                                }
                                messenger.show("已关闭默认全部注入（已加入作用域的应用不会自动移除）")
                              } else {
                                confirmingAll = true
                              }
                            },
                        ),
                    )
            )
        )
      }

  ScreenScaffold(
      title = "作用应用",
      // 列表数量直接写出来：用户能一眼确认「显示系统应用」到底生效没有
      subtitle = "已选择 ${config.scope.packages.size} 个 · 显示 ${filtered.size} 个",
      onBack = onBack,
      // 右上角「更多」：和左侧返回键同一套 GlassIconButton（顶栏收起后一起浮起圆形玻璃底）
      actions = { TopBarMenuButton(topBarMenu, R.drawable.ic_more, "更多选项") },
      // 菜单本体：与按钮同一个根 BoxScope，才能从按钮展开成官方玻璃面板
      overlay = { TopBarMenu(topBarMenu, R.drawable.ic_more, menuEntries) },
      extraBottom = 16.dp,
  ) { padding ->
    // 整个页面就是一个列表：搜索框与开关也作为列表项，这样列表能从头到尾从玻璃顶栏
    // 和悬浮导航栏下面穿过去（insets 用 contentPadding 而不是外层 padding）。
    Box(Modifier.fillMaxSize()) {
      LazyColumn(
          modifier = Modifier.fillMaxSize().topBarScroll(),
          // 越界回弹交给 topBarScroll() 里的 overScrollVertical，默认效果要关掉（否则两份弹簧）
          overscrollEffect = null,
          contentPadding = padding,
      ) {
        item("scope") {
          // 模块内勾选 ≠ LSPosed 作用域：真正决定注入哪些进程的是作用域。
          // 这里直接通过 libxposed 的服务接口同步作用域，省得用户再去 LSPosed 里找一遍。
          SectionCard(
              Modifier.padding(horizontal = Metrics.pageMargin, vertical = Metrics.groupSpacing / 2)
          ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "LSPosed 作用域",
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.width(8.dp))
                // 注意：作用域里还包含系统应用（android / phone / shell …），
                // 不能用「数量相等」判断同步状态，要看勾选的应用是否都在作用域里。
                val missingInScope = config.scope.packages.filter { it !in lsposedScope }
                StatusPill(
                    text =
                        when {
                          bridge != RemoteBridge.Status.CONNECTED -> "未连接"
                          missingInScope.isEmpty() -> "已同步"
                          else -> "缺 ${missingInScope.size} 个"
                        },
                    color =
                        when {
                          bridge != RemoteBridge.Status.CONNECTED -> MiuixTheme.colorScheme.error
                          missingInScope.isEmpty() -> MiuixTheme.colorScheme.primary
                          else -> androidx.compose.ui.graphics.Color(0xFFF2A33C)
                        },
                )
              }
              Spacer(Modifier.height(4.dp))
              Text(
                  text =
                      when (bridge) {
                        RemoteBridge.Status.CONNECTED ->
                            "LSPosed 里已勾选 ${lsposedScope.size} 个应用。下面勾选/取消会同步到作用域，" +
                                "新增应用时 LSPosed 会弹一次确认。改完配置后：普通应用要强制停止再打开；" +
                                "小程序要「重载/重新进入」一次（它会缓存上一次的定位）。"
                        RemoteBridge.Status.OFFLINE ->
                            "模块还没有连上 LSPosed：请先在 LSPosed 里启用 LocationInfo，再回到这里勾选应用。"
                      },
                  fontSize = MiuixTheme.textStyles.body2.fontSize,
                  color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              )
              Spacer(Modifier.height(4.dp))
              Text(
                  // LSPosed 只会把模块注入到作用域内的应用：没有「注入全部应用」这回事，
                  // 想要全局生效只能在这里把应用逐个加入作用域。
                  text =
                      "注入哪些应用由 LSPosed 作用域决定：勾选即加入作用域；" +
                          "右上角菜单里的「注入全部应用」会一次性把全部应用加入作用域（需在 LSPosed 确认）。",
                  fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                  color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
              )
              // 一次性把「已勾选但不在作用域里」的应用补进 LSPosed（只弹一次确认）
              val missing = config.scope.packages.filter { it !in lsposedScope }
              if (bridge == RemoteBridge.Status.CONNECTED && missing.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "把 $missing.size 个未生效的应用同步到 LSPosed",
                    fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                    color = MiuixTheme.colorScheme.primary,
                    modifier =
                        Modifier.clickable { RemoteBridge.requestScope(missing) }
                            .padding(vertical = 4.dp),
                )
              }
            }
          }
        }
        item("header") {
          Column {
            SearchField(
                value = query,
                onValueChange = { query = it },
                // 与卡片对齐：TextField 自带 16dp 行内边距，这里补页面外边距与纵向间距
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(
                            horizontal = Metrics.pageMargin,
                            vertical = Metrics.groupSpacing / 2,
                        ),
                label = "搜索应用",
            )
            VerticalGap(6)
          }
        }
        if (filtered.isEmpty()) {
          item("empty") {
            EmptyHint(
                when {
                  query.isNotBlank() -> "没有匹配的应用"
                  allApps.isEmpty() -> "没有读到应用列表：请确认系统允许查询已安装应用（需要 QUERY_ALL_PACKAGES）"
                  !showSystem -> "当前没有非系统应用；打开右上角菜单里的「显示系统应用」可以看到系统应用"
                  else -> "没有匹配的应用"
                }
            )
          }
        } else {
          itemsIndexed(filtered, key = { _, app -> app.packageName }) { index, app ->
            val enabled = config.scope.packages.contains(app.packageName)
            val override = config.scope.overrides[app.packageName]
            AppRow(
                label = app.label,
                packageName = app.packageName,
                summary =
                    buildString {
                      val custom = SimFeature.entries.count { override?.feature(it) != null }
                      if (custom > 0) append("单独配置 $custom 项")
                      override?.coordinateSystem?.let {
                        if (isNotEmpty()) append(" · ")
                        append(it.label)
                      }
                    },
                selected = enabled,
                // 只有「已勾选作用」的应用才显示能力图标：没启用的应用谈不到开了什么
                featureIcons =
                    if (!enabled) emptyList()
                    else
                        SimFeature.entries
                            .filter { config.featureEnabled(it, app.packageName) }
                            .map { it.iconRes() },
                showDivider = index != filtered.lastIndex,
                onClick = { editingPackage = app.packageName },
                onToggle = { checked ->
                  AppStore.update { current ->
                    val packages =
                        if (checked) (current.scope.packages + app.packageName).distinct()
                        else current.scope.packages - app.packageName
                    val overrides =
                        if (checked) current.scope.overrides
                        else current.scope.overrides - app.packageName
                    current.copy(
                        scope = current.scope.copy(packages = packages, overrides = overrides)
                    )
                  }
                  // 同步 LSPosed 作用域：勾选时请求加入（系统会弹一次确认），取消时直接移出
                  if (checked) RemoteBridge.requestScope(listOf(app.packageName))
                  else RemoteBridge.removeScope(listOf(app.packageName))
                },
            )
          }
        }
      }
    }
  }

  editingPackage?.let { pkg ->
    AppOverrideDialog(
        packageName = pkg,
        label = apps.firstOrNull { it.packageName == pkg }?.label ?: pkg,
        config = config,
        onDismiss = { editingPackage = null },
    )
  }

  // 「注入全部应用」：把这个开关当成「默认全部打开」，同时一次性把全部包加入 LSPosed 作用域
  // （模块只能被注入到作用域内的应用，所以光改配置不够，必须真的往作用域里加）。
  if (confirmingAll) {
    ConfirmDialog(
        title = "注入全部应用",
        summary = "会把当前已安装的全部应用（含系统应用）加入 LSPosed 作用域，并让它们默认开启模拟。" + "LSPosed 会弹一次确认，请允许。",
        confirmText = "注入全部",
        onDismiss = { confirmingAll = false },
        onConfirm = {
          confirmingAll = false
          AppStore.update { it.copy(scope = it.scope.copy(hookAllApps = true)) }
          scope.launch {
            val all =
                withContext(Dispatchers.IO) {
                  (apps.map { it.packageName } +
                          AppInventory.loadSystemPackages(context).map { it.packageName })
                      .distinct()
                }
            val ok = RemoteBridge.requestScope(all)
            messenger.show(
                if (ok) "已请求把 ${all.size} 个应用加入作用域，请在 LSPosed 弹窗里确认"
                else "模块还没连上 LSPosed，无法同步作用域（先在 LSPosed 里勾选本模块）"
            )
          }
        },
    )
  }
}

/** 应用图标：按包名异步加载并缓存（Compose 侧只拿 ImageBitmap）。 */
@Composable
private fun AppBadgeIcon(packageName: String, label: String, size: Dp = 34.dp) {
  val context = LocalContext.current
  val image by
      produceState<ImageBitmap?>(initialValue = null, packageName) {
        value =
            withContext(Dispatchers.IO) {
              runCatching {
                    context.packageManager.getApplicationIcon(packageName).toBitmap(96, 96)
                  }
                  .getOrNull()
                  ?.asImageBitmap()
            }
      }
  Box(
      modifier =
          Modifier.padding(start = 14.dp)
              .size(size)
              .clip(RoundedCornerShape(9.dp))
              .background(MiuixTheme.colorScheme.secondaryContainerVariant),
      contentAlignment = Alignment.Center,
  ) {
    image?.let {
      Image(
          bitmap = it,
          contentDescription = label,
          modifier = Modifier.size(size),
      )
    }
  }
}

/**
 * 应用列表行：图标 + 标题 + 包名的单行布局。
 *
 * 图标 42dp、标题 15sp Bold、包名 11sp 次要色、最小行高 62dp； 分隔线 1dp、从图标右侧（75dp）开始，不再是「每个应用一张卡片」。
 */
@Composable
private fun AppRow(
    label: String,
    packageName: String,
    summary: String,
    selected: Boolean,
    featureIcons: List<Int>,
    showDivider: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
  Column(Modifier.fillMaxWidth()) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClickLabel = "打开配置", onClick = onClick)
                .heightIn(min = 62.dp)
                .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      AppBadgeIcon(packageName = packageName, label = label, size = 42.dp)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
              text = label,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              fontWeight = FontWeight.Bold,
              fontSize = MiuixTheme.textStyles.headline1.fontSize,
              lineHeight = 19.sp,
              modifier = Modifier.weight(1f, fill = false),
          )
          // 已开启的能力图标：一眼看出这个应用开了哪些模拟
          featureIcons.forEach { icon ->
            Spacer(Modifier.width(4.dp))
            AppIcon(
                icon = icon,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp),
            )
          }
        }
        Text(
            text = if (summary.isBlank()) packageName else "$packageName · $summary",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            lineHeight = 15.sp,
        )
      }
      Switch(checked = selected, onCheckedChange = onToggle)
    }
    if (showDivider) {
      Box(
          Modifier.fillMaxWidth()
              .padding(start = 75.dp)
              .height(1.dp)
              .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f))
      )
    }
  }
}

/** 能力 → 列表里显示的小图标。 */
private fun SimFeature.iconRes(): Int =
    when (this) {
      SimFeature.LOCATION -> R.drawable.ic_location
      SimFeature.CELLULAR -> R.drawable.ic_cell
      SimFeature.WIFI -> R.drawable.ic_wifi
      SimFeature.BLE -> R.drawable.ic_bluetooth
      SimFeature.NFC -> R.drawable.ic_nfc
      SimFeature.CAMERA -> R.drawable.ic_camera
    }
