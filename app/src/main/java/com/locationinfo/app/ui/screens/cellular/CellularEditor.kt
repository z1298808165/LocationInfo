@file:Suppress("DEPRECATION") // 基站编辑要填的就是 MCC/MNC 这组旧字段（与 CellIdentity 上的读取口一致）

package com.locationinfo.app.ui.screens.cellular

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.cellular.cellTowerKey
import com.locationinfo.app.core.cellular.mccMncString
import com.locationinfo.app.core.cellular.operatorLabel
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.RadioType
import com.locationinfo.app.ui.components.AppDialog
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.DividerRow
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.topBarScroll
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CellularEditor(
    profile: CellularProfile,
    onCancel: () -> Unit,
    onSave: (CellularProfile) -> Unit,
    onDelete: (() -> Unit)? = null,
    active: Boolean = false,
    onToggleActive: (() -> Unit)? = null,
) {
  var draft by remember(profile.id) { mutableStateOf(profile) }
  // 删除模板 / 删除邻区都要先确认（破坏性操作）
  var confirmDelete by remember { mutableStateOf(false) }
  var pendingNeighborDelete by remember { mutableStateOf<Int?>(null) }
  // 点邻区行走弹窗编辑（不再把四个输入框直接铺在页面里）
  var editingNeighbor by remember { mutableStateOf<Int?>(null) }

  fun updateServing(transform: (CellTower) -> CellTower) {
    draft = draft.copy(serving = transform(draft.serving))
  }

  fun updateNeighbor(index: Int, transform: (CellTower) -> CellTower) {
    val neighbors = draft.neighbors.toMutableList()
    val current = neighbors.getOrNull(index) ?: return
    neighbors[index] = transform(current)
    draft = draft.copy(neighbors = neighbors)
  }

  fun addNeighbor() {
    val serving = draft.serving
    // 邻区默认比服务小区弱 6 dBm，cellId / pci 递增，避免和服务小区完全重复
    val next =
        CellTower(
            type = serving.type,
            mcc = serving.mcc,
            mnc = serving.mnc,
            area = serving.area,
            cellId = serving.cellId + draft.neighbors.size + 1,
            pci = serving.pci + draft.neighbors.size + 1,
            arfcn = serving.arfcn,
            band = serving.band,
            dbm = (serving.dbm - 6).coerceIn(-140, -25),
            level = serving.level,
            registered = false,
        )
    draft = draft.copy(neighbors = draft.neighbors + next)
  }

  /** 保存前的兜底：补默认值、裁剪邻区数量、把非法数值夹回合法区间。 */
  fun normalize(): CellularProfile {
    val serving = draft.serving.copy(registered = true, dbm = draft.serving.dbm.coerceIn(-140, -25))
    val neighbors =
        draft.neighbors.take(12).mapIndexed { index, tower ->
          tower.copy(
              mcc = if (tower.mcc == 0) serving.mcc else tower.mcc,
              mnc = if (tower.mnc == 0) serving.mnc else tower.mnc,
              cellId = if (tower.cellId == 0) serving.cellId + index + 1 else tower.cellId,
              dbm = tower.dbm.coerceIn(-140, -25),
              registered = false,
          )
        }
    return draft.copy(
        name = draft.name.trim().ifBlank { "未命名基站" },
        serving = serving,
        neighbors = neighbors,
        operatorName = draft.operatorName.ifBlank { operatorLabel(serving) },
        simOperator = draft.simOperator.ifBlank { mccMncString(serving.mcc, serving.mnc) },
        networkType = serving.type.name,
    )
  }

  ScreenScaffold(
      title = "编辑基站模板",
      subtitle = draft.name,
      onBack = onCancel,
      // 删除放到右上角：底部只留「取消 / 保存」两个按钮，不再三个并排
      actions = {
        if (onDelete != null) {
          // 与返回按钮同一套玻璃按钮，只把图标染成错误色，提示这是破坏性操作
          GlassIconButton(onClick = { confirmDelete = true }) {
            AppIcon(
                icon = R.drawable.ic_delete,
                contentDescription = "删除模板",
                tint = MiuixTheme.colorScheme.error,
            )
          }
        }
      },
  ) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                // 先滚动、再让出顶栏/导航栏高度：内容从玻璃栏下面穿过
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      // 设置行单独一张卡片；表单字段不再套 GlassCard（TextField 自己就是一块表面，
      // 套两层会变成「卡片套卡片」，中间那行下拉也会显得"没有卡片"）。
      PreferenceGroup("服务小区") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = RadioType.entries.map { it.label },
            selectedIndex = RadioType.entries.indexOf(draft.serving.type).coerceAtLeast(0),
            title = "网络制式",
            startAction = {
              AppIcon(
                  R.drawable.ic_cell,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onSelectedIndexChange = { index ->
              val radio = RadioType.entries.getOrNull(index)
              if (radio != null) {
                updateServing { it.copy(type = radio) }
                draft = draft.copy(networkType = radio.name)
              }
            },
        )
        InfoPreference("模板标识", "${cellTowerKey(draft.serving)} · ${signalText(draft.serving.dbm)}")
        if (onToggleActive != null) {
          SwitchPreference(
              title = "设为当前模板",
              startAction = {
                AppIcon(
                    R.drawable.ic_star,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onBackground,
                )
              },
              checked = active,
              onCheckedChange = { checked -> if (checked && !active) onToggleActive() },
          )
        }
      }

      VerticalGap(8)
      // 表单字段与上面的卡片对齐（pageMargin），字段之间由 LabeledField 自带的 10dp 间距分开
      FormGroup {
        LabeledField(
            label = "模板名称",
            value = draft.name,
            onValueChange = { draft = draft.copy(name = it) },
        )
        LabeledField(
            label = "运营商名称",
            value = draft.operatorName,
            onValueChange = { draft = draft.copy(operatorName = it) },
        )
        IntField("MCC（国家码，中国=460）", draft.serving.mcc) { value ->
          updateServing { it.copy(mcc = value.coerceIn(0, 999)) }
        }
        IntField("MNC（网络码，0 / 1 / 3 / 11）", draft.serving.mnc) { value ->
          updateServing { it.copy(mnc = value.coerceIn(0, 999)) }
        }
        IntField("Area（TAC / LAC）", draft.serving.area) { value ->
          updateServing { it.copy(area = value.coerceAtLeast(0)) }
        }
        IntField("Cell ID（CI / CID / NCI）", draft.serving.cellId) { value ->
          updateServing { it.copy(cellId = value.coerceAtLeast(0)) }
        }
        IntField("PCI / PSC / BSIC", draft.serving.pci) { value ->
          updateServing { it.copy(pci = value.coerceAtLeast(0)) }
        }
        IntField("ARFCN（频点，可留 0）", draft.serving.arfcn) { value ->
          updateServing { it.copy(arfcn = value.coerceAtLeast(0)) }
        }
        IntField(
            label = "信号强度（dBm，-120 ~ -50）",
            value = draft.serving.dbm,
            allowNegative = true,
        ) { value ->
          updateServing { it.copy(dbm = value) }
        }
      }

      VerticalGap()
      PreferenceGroup("邻区（最多 12 个）") {
        if (draft.neighbors.isEmpty()) {
          EmptyHint("没有邻区，点下面「添加邻区」")
        } else {
          draft.neighbors.forEachIndexed { index, tower ->
            key(index) {
              NeighborRow(
                  index = index,
                  tower = tower,
                  onClick = { editingNeighbor = index },
              )
              if (index < draft.neighbors.lastIndex) DividerRow()
            }
          }
        }
        ArrowPreference(
            title = "添加邻区",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = {
              addNeighbor()
              // 新增后直接打开编辑弹窗，省得用户再点一次
              editingNeighbor = draft.neighbors.lastIndex
            },
        )
      }

      Row(Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp)) {
        SecondaryButton(text = "取消", onClick = onCancel, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        PrimaryButton(
            text = "保存模板",
            onClick = { onSave(normalize()) },
            modifier = Modifier.weight(1f),
        )
      }
      VerticalGap(24)
    }
  }

  if (confirmDelete && onDelete != null) {
    ConfirmDialog(
        title = "删除基站模板",
        summary = "将删除「${draft.name.ifBlank { "未命名基站" }}」，不可恢复。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDelete()
        },
    )
  }
  pendingNeighborDelete?.let { index ->
    ConfirmDialog(
        title = "删除邻区",
        summary = "将移除第 ${index + 1} 个邻区。",
        onDismiss = { pendingNeighborDelete = null },
        onConfirm = {
          draft = draft.copy(neighbors = draft.neighbors.filterIndexed { i, _ -> i != index })
          pendingNeighborDelete = null
        },
    )
  }
  editingNeighbor?.let { index ->
    val tower = draft.neighbors.getOrNull(index)
    if (tower != null) {
      NeighborEditorDialog(
          index = index,
          tower = tower,
          onDismiss = { editingNeighbor = null },
          onChange = { transform -> updateNeighbor(index) { transform(it) } },
          onDelete = {
            editingNeighbor = null
            pendingNeighborDelete = index
          },
      )
    }
  }
}

@Composable
internal fun NeighborRow(
    index: Int,
    tower: CellTower,
    onClick: () -> Unit,
) {
  // 官方设置行：标题 + 摘要（把四个字段压成一行摘要），点整行进弹窗编辑；
  // 删除在弹窗里（列表行不再挂删除图标）
  BasicComponent(
      title = "邻区 #${index + 1}",
      summary =
          "Area ${tower.area} · Cell ${tower.cellId} · PCI ${tower.pci} · ${signalText(tower.dbm)}",
      startAction = {
        AppIcon(
            R.drawable.ic_cell,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onBackground,
        )
      },
      onClick = onClick,
  )
}

/** 邻区编辑弹窗：四个数值字段（与卡片同宽、字段间 10dp），确认后写回草稿。 */
@Composable
internal fun NeighborEditorDialog(
    index: Int,
    tower: CellTower,
    onDismiss: () -> Unit,
    onChange: ((CellTower) -> CellTower) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
  var confirmDelete by remember { mutableStateOf(false) }
  AppDialog(
      title = "邻区 #${index + 1}",
      summary = "Area / Cell ID / PCI / 信号强度",
      onDismiss = onDismiss,
  ) {
    Column(Modifier.fillMaxWidth()) {
      FormGroup {
        IntField("Area（TAC / LAC）", tower.area) { value ->
          onChange { it.copy(area = value.coerceAtLeast(0)) }
        }
        IntField("Cell ID", tower.cellId) { value ->
          onChange { it.copy(cellId = value.coerceAtLeast(0)) }
        }
        IntField("PCI / PSC / BSIC", tower.pci) { value ->
          onChange { it.copy(pci = value.coerceAtLeast(0)) }
        }
        IntField("信号强度（dBm）", tower.dbm, allowNegative = true) { value ->
          onChange { it.copy(dbm = value) }
        }
      }
      if (onDelete != null) {
        BasicComponent(
            title = "删除这个邻区",
            titleColor =
                BasicComponentColors(
                    color = MiuixTheme.colorScheme.error,
                    disabledColor = MiuixTheme.colorScheme.disabledOnSecondaryVariant,
                ),
            onClick = { confirmDelete = true },
        )
      }
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassDialogButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
          Text("完成", style = MiuixTheme.textStyles.button)
        }
      }
    }
  }
  if (confirmDelete && onDelete != null) {
    ConfirmDialog(
        title = "删除邻区",
        summary = "将移除第 ${index + 1} 个邻区。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDelete()
        },
    )
  }
}

/** 数值输入框：用本地字符串保存输入过程，避免「清空输入框」被立刻回填成 0、以及 输入 `-` 时被立刻改写。 */
@Composable
internal fun IntField(
    label: String,
    value: Int,
    allowNegative: Boolean = false,
    onValue: (Int) -> Unit,
) {
  var text by remember { mutableStateOf(value.toString()) }
  var emitted by remember { mutableStateOf(value) }
  // 外部改动（切换模板 / 按钮调整）时才回填，用户输入过程中不打断
  LaunchedEffect(value) {
    if (value != emitted) {
      text = value.toString()
      emitted = value
    }
  }
  LabeledField(
      label = label,
      value = text,
      onValueChange = { raw ->
        val filtered = raw.filter { ch -> ch.isDigit() || (allowNegative && ch == '-') }
        text = filtered
        val parsed = filtered.toIntOrNull()
        if (parsed != null) {
          emitted = parsed
          onValue(parsed)
        }
        // 空串 / 只有一个 "-"：保持上一个有效值，避免输入被打断
      },
      keyboardType = KeyboardType.Number,
  )
}

// ---------------------------------------------------------------------------
// 真实基站读取
// ---------------------------------------------------------------------------

/**
 * 读取本机真实的基站信息并转成模板。
 *
 * 需要 `READ_PHONE_STATE`（小区标识）+ `ACCESS_FINE_LOCATION`（Android 10 起 `getAllCellInfo()`
 * 的硬性要求）；缺权限时调用会抛 SecurityException，这里统一转成空列表。
 */
internal object RealCellReader {

  fun scan(context: Context): List<CellTower> {
    val manager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return emptyList()
    val infos: List<CellInfo> = manager.allCellInfo ?: return emptyList()
    val out = ArrayList<CellTower>(infos.size)
    for (info in infos) {
      val tower = towerOf(info) ?: continue
      out += tower
    }
    // 服务小区放最前面：模板里第一条就是 serving
    return out.sortedByDescending { it.registered }
  }

  internal fun towerOf(info: CellInfo): CellTower? =
      try {
        when (info) {
          is CellInfoLte -> {
            val identity = info.cellIdentity
            val signal = info.cellSignalStrength
            CellTower(
                type = RadioType.LTE,
                mcc = identity.mcc,
                mnc = identity.mnc,
                area = identity.tac,
                cellId = identity.ci,
                pci = identity.pci,
                arfcn = identity.earfcn,
                dbm = signal.dbm.coerceIn(-140, -25),
                level = signal.level,
                asu = signal.asuLevel,
                registered = info.isRegistered,
            )
          }

          is CellInfoNr -> {
            // CellInfoNr.getCellIdentity() 的返回类型是基类 CellIdentity，需要强转
            val identity = info.cellIdentity as? CellIdentityNr ?: return null
            val signal = info.cellSignalStrength
            CellTower(
                type = RadioType.NR,
                mcc = identity.mccString?.toIntOrNull() ?: 0,
                mnc = identity.mncString?.toIntOrNull() ?: 0,
                area = identity.tac,
                // NCI 是 36 bit，模型里只有 Int，这里截断到低 32 位
                cellId = (identity.nci and 0xFFFFFFFFL).toInt(),
                pci = identity.pci,
                arfcn = identity.nrarfcn,
                dbm = signal.dbm.coerceIn(-140, -25),
                level = signal.level,
                asu = signal.asuLevel,
                registered = info.isRegistered,
            )
          }

          is CellInfoGsm -> {
            val identity = info.cellIdentity
            val signal = info.cellSignalStrength
            CellTower(
                type = RadioType.GSM,
                mcc = identity.mcc,
                mnc = identity.mnc,
                area = identity.lac,
                cellId = identity.cid,
                pci = identity.bsic,
                arfcn = identity.arfcn,
                dbm = signal.dbm.coerceIn(-140, -25),
                level = signal.level,
                asu = signal.asuLevel,
                registered = info.isRegistered,
            )
          }

          is CellInfoWcdma -> {
            val identity = info.cellIdentity
            val signal = info.cellSignalStrength
            CellTower(
                type = RadioType.WCDMA,
                mcc = identity.mcc,
                mnc = identity.mnc,
                area = identity.lac,
                cellId = identity.cid,
                pci = identity.psc,
                arfcn = identity.uarfcn,
                dbm = signal.dbm.coerceIn(-140, -25),
                level = signal.level,
                asu = signal.asuLevel,
                registered = info.isRegistered,
            )
          }

          else -> null
        }
      } catch (t: Throwable) {
        // 缺权限 / 厂商 ROM 字段异常：跳过这一条
        null
      }
}

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------

internal fun queryDisplayName(context: Context, uri: Uri): String? =
    runCatching {
          context.contentResolver
              .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
              ?.use { cursor ->
                if (cursor.moveToFirst() && cursor.columnCount > 0) cursor.getString(0) else null
              }
        }
        .getOrNull()

internal fun runStateText(config: AppConfig): String =
    when {
      !config.cellular.enabled -> "已关闭"
      config.cellularProfiles.isEmpty() -> "没有模板，不会生效"
      config.playing -> "运行中"
      else -> "待开始（需「开始模拟」）"
    }

@Composable
internal fun runStateColor(config: AppConfig): Color =
    when {
      !config.cellular.enabled || config.cellularProfiles.isEmpty() ->
          MiuixTheme.colorScheme.onSurfaceVariantSummary

      config.playing -> MiuixTheme.colorScheme.primary
      else -> MiuixTheme.colorScheme.onBackground
    }

/** 把 dBm 翻译成口语描述。 */
internal fun signalText(dbm: Int): String =
    when {
      dbm >= -70 -> "极佳"
      dbm >= -85 -> "良好"
      dbm >= -100 -> "一般"
      else -> "较弱"
    }
