package com.locationinfo.app.ui.screens.cellular

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.locationinfo.app.R
import com.locationinfo.app.core.cellular.CellDatabase
import com.locationinfo.app.core.cellular.cellTowerKey
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CellularConfig
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.core.network.COVERAGE_DRAFT_TAG
import com.locationinfo.app.core.network.CoverageDraft
import com.locationinfo.app.core.network.CoverageSource
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.CoverageCredentialsStore
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.topBarScroll
import com.locationinfo.app.ui.screens.coverage.CoverageDraftDialog
import com.locationinfo.app.ui.screens.coverage.CoverageQueryButton
import com.locationinfo.app.ui.screens.coverage.coverageDraftText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 基站模拟页面。
 *
 * 页面结构按 MIUIX 官方设置页重排：`SmallTitle` 分组 + 卡片 + 官方 Preference 行。
 *
 * 结构：
 * - 总开关 / 当前模板 / 运行状态
 * - 模板列表（点行进入编辑，右侧「应用」「删除」）
 * - 编辑页（服务小区 + 邻区增删，见 `CellularEditor`）
 * - 基站数据库（导入 CSV → 存成 `source = "database"` 的模板，可跟随位置动态匹配）
 * - 现场采集（扫描真实基站生成模板）
 *
 * 所有修改都走 [AppStore.update]，由 RemoteBridge 同步给 Hook 侧，不直接写 SharedPreferences。
 */
@Composable
fun CellularScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  var editingId by rememberSaveable { mutableStateOf<String?>(null) }
  // 新建模板先只放在草稿里：点「保存模板」才写进配置，取消/返回不会在列表里留下空模板
  var draftProfile by remember { mutableStateOf<CellularProfile?>(null) }
  val existing = editingId?.let { id -> config.cellularProfiles.firstOrNull { it.id == id } }
  val editing = existing ?: draftProfile
  val creating = existing == null && draftProfile != null
  val liveTick by AppLog.tick.collectAsState()
  val liveTickState = rememberUpdatedState(liveTick)
  var pendingCells by remember { mutableStateOf<Pair<CellularProfile, String>?>(null) }
  var pendingCellDraft by remember { mutableStateOf<Pair<CoverageDraft, String>?>(null) }

  // 编辑器是页面内部的「二级页」：系统返回要先收起它。
  // 少了这一层，返回键会落到 AppRoot 的 BackHandler，直接退回地图页（"返回跳首页"）。
  BackHandler(enabled = editing != null) {
    pendingCells = null
    pendingCellDraft = null
    if (creating) draftProfile = null else editingId = null
  }
  LaunchedEffect(editing != null) {
    if (editing != null) {
      pendingCells = null
      pendingCellDraft = null
    }
  }

  if (editing != null) {
    CellularEditor(
        profile = editing,
        onCancel = { if (creating) draftProfile = null else editingId = null },
        onDelete =
            if (creating) null
            else {
              {
                deleteCellularProfile(editing.id)
                editingId = null
              }
            },
        active = !creating && editing.id == config.cellular.activeProfileId,
        onToggleActive =
            if (creating) null
            else {
              {
                AppStore.update { cfg ->
                  cfg.copy(
                      cellular = cfg.cellular.copy(activeProfileId = editing.id, enabled = true),
                  )
                }
              }
            },
        onSave = { updated ->
          AppStore.update { cfg ->
            val exists = cfg.cellularProfiles.any { it.id == updated.id }
            val fromCoverage = updated.id.startsWith("$COVERAGE_DRAFT_TAG")
            cfg.copy(
                cellularProfiles =
                    if (exists) {
                      cfg.cellularProfiles.map { if (it.id == updated.id) updated else it }
                    } else {
                      cfg.cellularProfiles + updated
                    },
                cellular =
                    if (fromCoverage || cfg.cellular.activeProfileId.isBlank()) {
                      cfg.cellular.copy(
                          activeProfileId = updated.id,
                          useDatabase = if (fromCoverage) false else cfg.cellular.useDatabase,
                      )
                    } else {
                      cfg.cellular
                    },
            )
          }
          draftProfile = null
          editingId = null
        },
    )
  } else {
    CellularHome(
        config = config,
        onBack = onBack,
        onEdit = { id -> editingId = id },
        onCreate = {
          // 只生成草稿，不写配置：保存后才出现在模板列表里
          draftProfile =
              CellularProfile(
                  id = "cell-" + AppStore.newId(),
                  name = "新基站模板",
                  serving = CellTower(registered = true),
                  neighbors = emptyList(),
                  operatorName = "中国移动",
                  simOperator = "46000",
                  networkType = RadioType.LTE.name,
                  source = "manual",
              )
        },
        onCreateDraft = { scanned -> draftProfile = scanned },
    )
  }
  pendingCells?.let { (profile, _) ->
    CoverageDraftDialog(
        title = "使用 OpenCelliD 基站草稿",
        summary = profile.name,
        detail = coverageDraftText({ true }, "", profile) ?: return@let,
        confirmText = "编辑草稿",
        onDismiss = {
          pendingCells = null
          pendingCellDraft = null
        },
        onConfirm = {
          draftProfile = profile
          pendingCells = null
          pendingCellDraft = null
        },
    )
  }
  pendingCellDraft?.let { (draft, detail) ->
    val cells = draft as? CoverageDraft.Cellular ?: return@let
    CoverageDraftDialog(
        title = "使用 OpenCelliD 基站草稿",
        summary = cells.profile.name,
        detail = detail,
        confirmText = "编辑草稿",
        onDismiss = { pendingCellDraft = null },
        onConfirm = {
          draftProfile = cells.profile
          pendingCellDraft = null
        },
    )
  }
}

// ---------------------------------------------------------------------------
// 列表页
// ---------------------------------------------------------------------------

@Composable
private fun CellularHome(
    config: AppConfig,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    onCreate: () -> Unit,
    onCreateDraft: (CellularProfile) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val messenger = rememberMessenger()
  val credentials by CoverageCredentialsStore.credentials.collectAsState()
  val configState = rememberUpdatedState(config)
  // 扫描中状态：禁用重复点击，并在行内显示「扫描中…」
  var scanning by remember { mutableStateOf(false) }
  val cellular = config.cellular
  val activeProfile = config.activeCellularProfile()
  val databaseProfile =
      CellDatabase.findDatabaseProfile(config.cellularProfiles, cellular.databaseId)
  val databaseTowers =
      remember(databaseProfile) {
        if (databaseProfile == null) {
          emptyList()
        } else {
          CellDatabase.databaseTowers(config.cellularProfiles, cellular.databaseId)
        }
      }

  fun updateCellular(transform: (CellularConfig) -> CellularConfig) {
    AppStore.update { cfg -> cfg.copy(cellular = transform(cfg.cellular)) }
  }

  fun deleteProfile(profile: CellularProfile) = deleteCellularProfile(profile.id)

  fun applyProfile(profile: CellularProfile) {
    AppStore.update { cfg ->
      cfg.copy(cellular = cfg.cellular.copy(activeProfileId = profile.id, enabled = true))
    }
  }

  /** 扫描真实基站 -> 生成模板。 */
  fun performScan() {
    // 扫描本身很快；但没有任何可见状态时用户会以为"一直在扫描"，所以给行内状态 + 防重入
    if (scanning) return
    scanning = true
    scope.launch {
      try {
        val towers =
            withContext(Dispatchers.IO) {
              runCatching { RealCellReader.scan(context) }.getOrDefault(emptyList())
            }
        if (towers.isEmpty()) {
          messenger.show("没有读到真实基站（可能无信号、飞行模式或权限被拒）")
        } else {
          val profile =
              CellDatabase.toProfile("scan-" + AppStore.newId(), "现场扫描", towers, limit = 8)
          if (profile == null) {
            messenger.show("生成模板失败")
          } else {
            // 扫描结果先进草稿编辑页，保存后才写进模板列表
            onCreateDraft(profile)
            messenger.show("已读取 ${towers.size} 个小区，确认后保存模板")
          }
        }
      } finally {
        scanning = false
      }
    }
  }

  val scanPermissions = remember {
    arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ACCESS_FINE_LOCATION)
  }
  val permissionLauncher =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
          grants ->
        if (grants.values.all { it }) {
          performScan()
        } else {
          messenger.show("缺少电话状态 / 定位权限，无法读取真实基站")
        }
      }

  /** 导入 CSV 数据库。 */
  val performImport: (Uri) -> Unit = { uri ->
    scope.launch {
      val loaded =
          withContext(Dispatchers.IO) {
            runCatching {
                  val fileName = queryDisplayName(context, uri) ?: "基站数据库.csv"
                  val text =
                      context.contentResolver.openInputStream(uri)?.use { stream ->
                        stream.readBytes().toString(Charsets.UTF_8)
                      } ?: ""
                  fileName to CellDatabase.parseCsv(text)
                }
                .getOrNull()
          }
      if (loaded == null) {
        messenger.show("读取文件失败")
      } else {
        val (fileName, towers) = loaded
        val profile = CellDatabase.toProfile("db-" + AppStore.newId(), "数据库", towers)
        if (profile == null) {
          messenger.show("没有解析到有效基站（需要 mcc / cell_id / lat / lon 四列）")
        } else {
          val created =
              AppStore.updateForId { id ->
                val saved = profile.copy(id = id)
                AppStore.config.value.copy(
                    // 查询草稿仍可作为固定模板保留，不能因它碰巧排在前面而被 CSV 导入替换。
                    cellularProfiles = AppStore.config.value.cellularProfiles + saved,
                    cellular =
                        AppStore.config.value.cellular.copy(
                            enabled = true,
                            useDatabase = true,
                            followLocation = true,
                            databaseId = saved.id,
                            databasePath = fileName,
                        ),
                )
              }
          if (created) messenger.show("已导入 ${towers.size} 个基站（$fileName）")
          else messenger.show("基站数据库保存失败，请重试")
        }
      }
    }
  }

  val documentLauncher =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) performImport(uri)
      }

  fun requestScan() {
    if (scanning) return
    val missing =
        scanPermissions.filter {
          ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
    if (missing.isEmpty()) performScan() else permissionLauncher.launch(missing.toTypedArray())
  }

  fun exportToClipboard() {
    val towers =
        if (databaseTowers.isNotEmpty()) {
          databaseTowers
        } else {
          activeProfile?.let { listOf(it.serving) + it.neighbors }.orEmpty()
        }
    if (towers.isEmpty()) {
      messenger.show("没有可导出的基站")
      return
    }
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (clipboard == null) {
      messenger.show("剪贴板不可用")
    } else {
      clipboard.setPrimaryClip(ClipData.newPlainText("基站数据库", CellDatabase.toCsv(towers)))
      messenger.show("已复制 ${towers.size} 条基站 CSV 到剪贴板")
    }
  }

  ScreenScaffold(title = "基站模拟", subtitle = activeProfile?.name ?: "尚未选择模板", onBack = onBack) {
      padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                // 先滚动、再让出顶栏/导航栏高度：内容从玻璃栏下面穿过
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding),
    ) {
      PreferenceGroup("总开关") {
        SwitchPreference(
            title = "启用基站模拟",
            startAction = {
              AppIcon(
                  R.drawable.ic_cell,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = cellular.enabled,
            onCheckedChange = { value -> updateCellular { it.copy(enabled = value) } },
        )
      }

      VerticalGap()
      // 与 Wi-Fi / 蓝牙 / NFC 一致：开关一组、状态信息一组
      PreferenceGroup("当前环境") {
        InfoPreference("当前模板", activeProfile?.name ?: "未选择")
        InfoPreference("运行状态", runStateText(config), valueColor = runStateColor(config))
        InfoPreference(
            "数据来源",
            if (cellular.useDatabase && databaseProfile != null) "基站数据库（跟随位置）" else "固定模板",
        )
      }

      VerticalGap()
      PreferenceGroup("模板列表") {
        if (config.cellularProfiles.isEmpty()) {
          EmptyHint("还没有基站模板，点下面「新建模板」或「扫描真实基站」")
        } else {
          config.cellularProfiles.forEachIndexed { index, profile ->
            CellularProfileRow(
                profile = profile,
                active = profile.id == cellular.activeProfileId,
                editable = profile.source != CellDatabase.SOURCE_DATABASE,
                onOpen = { onEdit(profile.id) },
                onApply = { applyProfile(profile) },
            )
          }
        }
        // 「添加」和列表同卡片（列表 → 添加）
        ArrowPreference(
            title = "新建空白模板",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = onCreate,
        )
      }

      VerticalGap()
      PreferenceGroup("快捷操作") {
        ArrowPreference(
            title = "扫描真实基站",
            summary = if (scanning) "扫描中…" else "读取系统当前注册/邻区列表并生成模板",
            enabled = !scanning,
            startAction = {
              AppIcon(
                  R.drawable.ic_scan,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { requestScan() },
        )
      }

      VerticalGap()
      PreferenceGroup("基站数据库") {
        SwitchPreference(
            title = "使用基站数据库",
            startAction = {
              AppIcon(
                  R.drawable.ic_import,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = cellular.useDatabase,
            enabled = databaseProfile != null,
            onCheckedChange = { value -> updateCellular { it.copy(useDatabase = value) } },
        )
        InfoPreference("已导入文件", cellular.databasePath.ifBlank { "无" })
        InfoPreference("记录数", if (databaseTowers.isEmpty()) "0 条" else "${databaseTowers.size} 条")
        ArrowPreference(
            title = "导入 CSV",
            startAction = {
              AppIcon(
                  R.drawable.ic_import,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { documentLauncher.launch(arrayOf("*/*")) },
        )
        ArrowPreference(
            title = "导出当前基站为 CSV",
            startAction = {
              AppIcon(
                  R.drawable.ic_arrow_up,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { exportToClipboard() },
        )
      }
      VerticalGap()
      PreferenceGroup("按虚拟位置查询") {
        InfoPreference("OpenCelliD", if (credentials.hasOpenCellId()) "已配置" else "未配置")
        CoverageQueryButton(
            source = CoverageSource.OPENCELLID,
            onDraft = { draft, detail -> onCreateDraft(draft.profile) },
            onMessage = { messenger.show(it) },
        )
        PreferenceHint("按当前虚拟位置的 WGS-84 坐标查询约 300 米内的基站；结果只在草稿中，编辑并保存后才写入模板。")
      }

      VerticalGap()
      PreferenceGroup("跟随与抖动") {
        SwitchPreference(
            title = "跟随模拟位置",
            checked = cellular.followLocation,
            onCheckedChange = { value -> updateCellular { it.copy(followLocation = value) } },
        )
        SwitchPreference(
            title = "信号强度抖动",
            checked = cellular.signalJitter,
            onCheckedChange = { value -> updateCellular { it.copy(signalJitter = value) } },
        )
      }

      PreferenceHint(
          "Hook 覆盖 getAllCellInfo / requestCellInfoUpdate / getCellLocation / " +
              "getSignalStrength / 网络制式与运营商；模拟只在「开始模拟」后、且当前应用在作用域内时生效。",
      )
      VerticalGap(24)
    }
  }
}

@Composable
internal fun CellularProfileRow(
    profile: CellularProfile,
    active: Boolean,
    editable: Boolean,
    onOpen: () -> Unit,
    onApply: () -> Unit,
) {
  val serving = profile.serving
  // 整行点击 = 设为当前模板（列表里直接切换）；右侧箭头按钮 = 进编辑页。
  // 删除移到编辑页右上角，列表行不再挂两个图标。
  BasicComponent(
      title = profile.name.ifBlank { "未命名基站" },
      summary =
          buildString {
            if (active) append("使用中 · ")
            if (profile.source == CellDatabase.SOURCE_DATABASE) append("数据库 · ")
            append("${serving.type.label} · ${cellTowerKey(serving)} · ${serving.dbm} dBm · ")
            append("邻区 ${profile.neighbors.size} 个")
          },
      startAction = {
        AppIcon(
            icon = if (active) R.drawable.ic_check else R.drawable.ic_cell,
            contentDescription = null,
            tint =
                if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground,
        )
      },
      endActions = {
        if (editable) {
          IconButton(onClick = onOpen) {
            AppIcon(
                icon = R.drawable.ic_edit,
                contentDescription = "编辑模板",
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
          }
        }
      },
      onClick = onApply,
  )
}

/** 删除模板：清掉指向它的「当前模板 / 数据库」引用，避免留下悬空 id。 */
internal fun deleteCellularProfile(profileId: String) {
  AppStore.update { cfg ->
    val wasDatabase = cfg.cellular.databaseId == profileId
    cfg.copy(
        cellularProfiles = cfg.cellularProfiles.filterNot { it.id == profileId },
        cellular =
            cfg.cellular.copy(
                activeProfileId =
                    if (cfg.cellular.activeProfileId == profileId) ""
                    else cfg.cellular.activeProfileId,
                databaseId = if (wasDatabase) "" else cfg.cellular.databaseId,
                databasePath = if (wasDatabase) "" else cfg.cellular.databasePath,
                useDatabase = if (wasDatabase) false else cfg.cellular.useDatabase,
            ),
    )
  }
}
