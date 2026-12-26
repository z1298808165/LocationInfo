package com.locationinfo.app.ui.screens.wifi

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.locationinfo.app.R
import com.locationinfo.app.core.model.WifiAp
import com.locationinfo.app.core.model.WifiConfig
import com.locationinfo.app.core.model.WifiProfile
import com.locationinfo.app.core.network.CoverageDraft
import com.locationinfo.app.core.network.CoverageSource
import com.locationinfo.app.core.wifi.WifiFactory
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.CoverageCredentialsStore
import com.locationinfo.app.data.WifiScanner
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.topBarScroll
import com.locationinfo.app.ui.screens.coverage.CoverageDraftDialog
import com.locationinfo.app.ui.screens.coverage.CoverageQueryButton
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Wi-Fi 模拟页面。
 *
 * 页面结构按 MIUIX 官方设置页重排：`SmallTitle` 分组 + 卡片 + 官方 Preference 行 （`SwitchPreference` /
 * `ArrowPreference` / `OverlayDropdownPreference`）， 不再手写 `SwitchRow` / `SettingRow`。
 *
 * 所有修改都通过 [AppStore.update] 写回 `AppConfig.wifi` / `AppConfig.wifiProfiles`， 由
 * [com.locationinfo.app.data.RemoteBridge] 转发给 Hook 侧，不直接写 SharedPreferences。
 */
@Composable
fun WifiScreen(onBack: () -> Unit) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val config by AppStore.config.collectAsState()
  val liveTick by AppLog.tick.collectAsState()
  val coverageCredentials by CoverageCredentialsStore.credentials.collectAsState()
  val liveTickState = rememberUpdatedState(liveTick)
  val wifi = config.wifi
  val profiles = config.wifiProfiles
  val profile = config.activeWifiProfile()
  val aps = profile?.aps.orEmpty()

  // 编辑态：index = -1 未在编辑，-2 表示新增
  val edit = remember { WifiEditState() }
  val messenger = rememberMessenger()
  var pendingWifi by remember { mutableStateOf<Pair<CoverageDraft, String>?>(null) }
  var pendingPreview by remember { mutableStateOf("") }
  // 编辑器是页面内的「二级页」：系统返回先收起它，否则会直接退回地图页
  BackHandler(enabled = edit.editing) { edit.cancel() }
  val scrollState = rememberScrollState()
  LaunchedEffect(edit.editing) {
    // Editing an existing template must not receive a late search result.
    if (edit.editing) {
      pendingWifi = null
      pendingPreview = ""
    }
  }

  fun updateWifi(transform: (WifiConfig) -> WifiConfig) {
    AppStore.update { it.copy(wifi = transform(it.wifi)) }
  }

  /** 修改当前生效的模板；没有模板时先落一份默认模板再改。 */
  fun updateProfile(transform: (WifiProfile) -> WifiProfile) {
    AppStore.update { cfg ->
      val list = cfg.wifiProfiles.toMutableList()
      if (list.isEmpty()) {
        val created = transform(WifiFactory.defaultProfile())
        return@update cfg.copy(
            wifiProfiles = listOf(created),
            wifi = cfg.wifi.copy(profileId = created.id),
        )
      }
      val index = list.indexOfFirst { it.id == cfg.wifi.profileId }.takeIf { it >= 0 } ?: 0
      val updated = transform(list[index])
      list[index] = updated
      cfg.copy(wifiProfiles = list, wifi = cfg.wifi.copy(profileId = updated.id))
    }
  }

  fun applyCoverageQuery(draft: CoverageDraft) {
    when (draft) {
      is CoverageDraft.WiFi -> {
        AppStore.update { cfg ->
          val profile = draft.profile
          val name =
              profile.name.takeIf { existing -> cfg.wifiProfiles.none { it.name == existing } }
                  ?: "${profile.name} · ${profile.id.takeLast(8)}"
          cfg.copy(
              wifiProfiles =
                  cfg.wifiProfiles.filterNot { it.id == profile.id } + profile.copy(name = name),
              wifi = cfg.wifi.copy(profileId = profile.id),
          )
        }
        AppLog.add("WiFi", "已保存 WiGLE 模板：${draft.profile.aps.size} 条记录")
        messenger.show("已保存 ${draft.profile.aps.size} 个热点的独立模板；启用 Wi-Fi 模拟后生效")
      }
      is CoverageDraft.Cellular -> Unit
    }
  }

  /** 切换当前生效的模板（扫描 / 一键生成都会追加新模板，靠这里选回来）。 */
  fun selectProfile(index: Int) {
    val target = profiles.getOrNull(index) ?: return
    edit.cancel()
    updateWifi { it.copy(profileId = target.id) }
  }

  fun deleteAt(index: Int) {
    updateProfile { p -> p.copy(aps = p.aps.filterIndexed { i, _ -> i != index }) }
    edit.cancel()
  }

  fun saveDraft() {
    val item = edit.toAp()
    val target = edit.index
    updateProfile { p ->
      val list = p.aps.toMutableList()
      if (target !in list.indices) {
        // 新增：若标记为已连接，先把其它 AP 的连接状态清掉，保证只有一个已连接
        if (item.connected) {
          for (i in list.indices) list[i] = list[i].copy(connected = false)
        }
        list.add(item)
      } else {
        if (item.connected) {
          for (i in list.indices) {
            if (i != target) list[i] = list[i].copy(connected = false)
          }
        }
        list[target] = item
      }
      p.copy(aps = list, connectedSsid = if (item.connected) item.ssid else p.connectedSsid)
    }
    edit.cancel()
  }

  fun generateDefault() {
    val preset = WifiFactory.defaultProfile()
    AppStore.update { cfg ->
      val others = cfg.wifiProfiles.filter { it.id != preset.id }
      cfg.copy(
          wifiProfiles = others + preset,
          wifi = cfg.wifi.copy(enabled = true, profileId = preset.id),
      )
    }
    edit.cancel()
  }

  fun setConnectedAt(index: Int) {
    val target = aps.getOrNull(index) ?: return
    // 点一下是切换：当前已连接就断开，当前未连接就只连它
    val makeConnected = !target.connected
    updateProfile { p ->
      p.copy(
          aps =
              p.aps.mapIndexed { i, ap ->
                when {
                  i == index -> ap.copy(connected = makeConnected)
                  makeConnected -> ap.copy(connected = false)
                  else -> ap
                }
              },
          connectedSsid = if (makeConnected) target.ssid else "",
      )
    }
  }

  fun scanAndSave() {
    scope.launch {
      val scanned = WifiScanner.scan(context)
      if (scanned == null) {
        AppLog.add("WiFi", "扫描失败：请开启 Wi-Fi、授予定位权限并打开系统定位")
      } else {
        AppStore.update { cfg ->
          cfg.copy(
              wifi = cfg.wifi.copy(enabled = true, profileId = scanned.id),
              wifiProfiles = cfg.wifiProfiles + scanned,
          )
        }
        edit.cancel()
        AppLog.add("WiFi", "已保存模板「${scanned.name}」，共 ${scanned.aps.size} 个热点")
      }
    }
  }

  ScreenScaffold(
      title =
          if (edit.editing) {
            if (edit.creating) "新增接入点" else "编辑接入点"
          } else {
            "Wi-Fi 模拟"
          },
      subtitle = if (edit.editing) "改完点保存写回模板" else "虚拟扫描列表与已连接信息",
      onBack = if (edit.editing) ({ edit.cancel() }) else onBack,
  ) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                // 先滚动、再让出顶栏/导航栏高度：内容从玻璃栏下面穿过
                .topBarScroll()
                .verticalScroll(scrollState, overscrollEffect = null)
                .padding(padding),
    ) {
      // 编辑态只显示编辑器（之前插在接入点列表和快捷操作之间，把页面切成三段）
      if (edit.editing) {
        WifiApEditor(
            edit = edit,
            onSave = { saveDraft() },
            onCancel = { edit.cancel() },
            onDelete = if (edit.creating) null else ({ deleteAt(edit.index) }),
        )
        VerticalGap(24)
        return@Column
      }
      PreferenceGroup("总开关") {
        SwitchPreference(
            title = "启用 Wi-Fi 模拟",
            startAction = {
              AppIcon(
                  R.drawable.ic_wifi,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = wifi.enabled,
            onCheckedChange = { value -> updateWifi { it.copy(enabled = value) } },
        )
        SwitchPreference(
            title = "保留真实扫描结果",
            startAction = {
              AppIcon(
                  R.drawable.ic_scan,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = wifi.keepRealScanResults,
            onCheckedChange = { value -> updateWifi { it.copy(keepRealScanResults = value) } },
        )
        SwitchPreference(
            title = "模拟已连接 Wi-Fi",
            startAction = {
              AppIcon(
                  R.drawable.ic_check,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = wifi.simulateConnection,
            onCheckedChange = { value -> updateWifi { it.copy(simulateConnection = value) } },
        )
        SwitchPreference(
            title = "系统 Wi-Fi 开关状态",
            startAction = {
              AppIcon(
                  R.drawable.ic_settings,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = profile?.wifiEnabled ?: true,
            onCheckedChange = { value -> updateProfile { it.copy(wifiEnabled = value) } },
        )
      }

      VerticalGap()
      PreferenceGroup("当前环境") {
        if (profiles.isEmpty()) {
          InfoPreference("模板", "未创建（将自动生成）")
        } else {
          GlassDropdownPreference(
              backdrop = LocalGlassBackdrop.current,
              items = profiles.map { it.name },
              selectedIndex = profiles.indexOfFirst { it.id == profile?.id }.coerceAtLeast(0),
              title = "模板",
              startAction = {
                AppIcon(
                    R.drawable.ic_import,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onBackground,
                )
              },
              onSelectedIndexChange = { index -> selectProfile(index) },
          )
        }
        InfoPreference(
            title = "模拟状态",
            value = if (wifi.enabled) "已开启" else "已关闭",
            valueColor =
                if (wifi.enabled) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        InfoPreference("接入点数量", "${aps.size} 个")
        InfoPreference("已连接网络", aps.firstOrNull { it.connected }?.ssid ?: "无")
      }

      VerticalGap()
      PreferenceGroup("接入点列表") {
        if (aps.isEmpty()) {
          EmptyHint("还没有接入点，点下面「新增接入点」或「一键生成默认环境」")
        } else {
          aps.forEachIndexed { index, ap ->
            WifiApRow(
                ap = ap,
                onEdit = { edit.start(index, ap) },
                onToggleConnect = { setConnectedAt(index) },
            )
          }
        }
        // 「添加」跟列表放在同一张卡片里：层级更清楚（列表 → 添加），不用滚到另一个分组去找
        ArrowPreference(
            title = "新增接入点",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { edit.start(-2, WifiAp(bssid = WifiFactory.bssidFor("NewWifi"))) },
        )
      }

      VerticalGap()
      PreferenceGroup("快捷操作") {
        ArrowPreference(
            title = "扫描并保存当前环境",
            startAction = {
              AppIcon(
                  R.drawable.ic_scan,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { scanAndSave() },
        )
        ArrowPreference(
            title = "一键生成默认环境",
            startAction = {
              AppIcon(
                  R.drawable.ic_star,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { generateDefault() },
        )
      }
      VerticalGap()
      PreferenceGroup("按虚拟位置查询") {
        InfoPreference("WiGLE", if (coverageCredentials.hasWiGle()) "已配置" else "未配置")
        CoverageQueryButton(
            source = CoverageSource.WIGLE,
            onDraft = { draft, detail -> pendingWifi = draft to detail },
            onMessage = { messenger.show(it) },
        )
        PreferenceHint("查询基于当前虚拟位置的 WGS-84 坐标，半径约 300 米；结果先预览，确认后才保存为独立模板。查询不会连接热点。")
      }

      PreferenceHint("模拟只在「开始模拟」后、且当前应用在作用域内时生效；改完配置请强制停止目标应用再打开。")
      VerticalGap(24)
    }
  }
  pendingWifi?.let { (draft, detail) ->
    CoverageDraftDialog(
        title = "保存 WiGLE 模板",
        summary = (draft as? CoverageDraft.WiFi)?.profile?.name.orEmpty(),
        detail = detail,
        confirmText = "保存模板",
        onDismiss = {
          pendingWifi = null
          pendingPreview = ""
        },
        onConfirm = {
          applyCoverageQuery(draft)
          pendingWifi = null
        },
    )
  }
}

@Composable
private fun WifiApRow(ap: WifiAp, onEdit: () -> Unit, onToggleConnect: () -> Unit) {
  ArrowPreference(
      title = ap.ssid.ifBlank { "隐藏网络" } + if (ap.hidden) "（隐藏）" else "",
      summary =
          buildString {
            if (ap.connected) append("已连接 · ")
            append("${ap.bssid} · ${ap.level} dBm · ${WifiFactory.bandLabel(ap.frequency)} · ")
            append(signalText(ap.level))
          },
      startAction = {
        AppIcon(
            icon = R.drawable.ic_wifi,
            tint =
                if (ap.connected) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
      },
      // 行点击进编辑，右侧开关做「设为已连接」：同一时刻只有一个 AP 已连接，开关由 setConnectedAt 保证互斥
      endActions = { Switch(checked = ap.connected, onCheckedChange = { onToggleConnect() }) },
      onClick = onEdit,
  )
}

/** 把 dBm 翻译成人能看懂的口语描述。 */
private fun signalText(level: Int): String =
    when {
      level >= -50 -> "极佳"
      level >= -65 -> "良好"
      level >= -75 -> "一般"
      else -> "较弱"
    }
