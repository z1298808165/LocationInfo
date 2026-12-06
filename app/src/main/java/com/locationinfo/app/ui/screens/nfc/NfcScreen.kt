package com.locationinfo.app.ui.screens.nfc

import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.model.NdefRecordSpec
import com.locationinfo.app.core.model.NfcProfile
import com.locationinfo.app.core.model.NfcTagSpec
import com.locationinfo.app.core.nfc.NfcFactory
import com.locationinfo.app.data.AppStore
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
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.topBarScroll
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * NFC 模拟页。
 *
 * 结构：模拟开关 → 标签模板 → 快捷操作 → 标签编辑 → 每条 NDEF 记录 → 记录操作。 每个编辑区都是「设置行进卡、表单字段出卡」：TextField 自己就是一块表面，再套
 * GlassCard 会变成卡片套卡片。 所有修改都通过 [AppStore.update] 写进 `nfc` / `nfcProfiles`，页面本身不碰 SharedPreferences。
 */
@Composable
fun NfcScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val nfc = config.nfc
  val profiles = config.nfcProfiles
  val profile = profiles.firstOrNull { it.id == nfc.profileId } ?: profiles.firstOrNull()

  // 模板编辑改成二级页面：之前是在列表下面直接铺一大片字段 + 记录，页面越滚越长，
  // 也不符合「列表点进去 → 详情页」的 MIUIX 层级。
  var editingId by rememberSaveable { mutableStateOf<String?>(null) }
  // 新建模板只放草稿：点「添加模板」才写进配置，取消/返回不会在列表里留下空模板
  var draftProfile by remember { mutableStateOf<NfcProfile?>(null) }
  val editing = draftProfile ?: editingId?.let { id -> profiles.firstOrNull { it.id == id } }
  BackHandler(enabled = editing != null) {
    draftProfile = null
    editingId = null
  }
  if (editing != null) {
    NfcEditorPage(
        initial = editing,
        creating = draftProfile != null,
        onBack = {
          draftProfile = null
          editingId = null
        },
        onDelete =
            if (draftProfile != null) null
            else {
              {
                deleteProfile(editing.id)
                editingId = null
              }
            },
        onSave = { updated ->
          AppStore.update { cfg ->
            val exists = cfg.nfcProfiles.any { it.id == updated.id }
            cfg.copy(
                nfcProfiles =
                    if (exists) {
                      cfg.nfcProfiles.map { if (it.id == updated.id) updated else it }
                    } else {
                      cfg.nfcProfiles + updated
                    },
                nfc = cfg.nfc.copy(profileId = updated.id),
            )
          }
          draftProfile = null
          editingId = null
        },
    )
    return
  }

  // 破坏性操作先确认：清空记录（删除模板在编辑页右上角）
  var pendingClearId by remember { mutableStateOf<String?>(null) }

  // 首次进入（或模板被删光）时补一个默认模板，否则编辑区没有可编辑对象
  LaunchedEffect(Unit) {
    val current = AppStore.config.value
    if (current.nfcProfiles.isEmpty()) {
      val created = NfcFactory.defaultProfile()
      AppStore.update {
        it.copy(nfcProfiles = listOf(created), nfc = it.nfc.copy(profileId = created.id))
      }
    } else if (current.nfcProfiles.none { it.id == current.nfc.profileId }) {
      val firstId = current.nfcProfiles.first().id
      AppStore.update { it.copy(nfc = it.nfc.copy(profileId = firstId)) }
    }
  }

  ScreenScaffold(title = "NFC 模拟", subtitle = "向目标应用投递虚拟 NFC 标签", onBack = onBack) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      PreferenceGroup("总开关") {
        SwitchPreference(
            title = "启用 NFC 模拟",
            startAction = {
              AppIcon(
                  R.drawable.ic_nfc,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = nfc.enabled,
            onCheckedChange = { checked ->
              AppStore.update { it.copy(nfc = it.nfc.copy(enabled = checked)) }
            },
        )
        SwitchPreference(
            title = "自动重放",
            startAction = {
              AppIcon(
                  R.drawable.ic_play,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = nfc.autoReplay,
            enabled = nfc.enabled,
            onCheckedChange = { checked ->
              AppStore.update { it.copy(nfc = it.nfc.copy(autoReplay = checked)) }
            },
        )
      }

      VerticalGap()
      // 当前环境：与 Wi-Fi / 蓝牙 / 基站页保持同一套信息
      PreferenceGroup("当前环境") {
        InfoPreference(
            "生效条件",
            if (nfc.enabled) "已开启" else "未开启",
            valueColor =
                if (nfc.enabled) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        InfoPreference("当前模板", profile?.name?.ifBlank { "未命名标签" } ?: "未创建")
        InfoPreference("记录数", "${profile?.tag?.records?.size ?: 0} 条")
        InfoPreference("NDEF 类型", profile?.let { NfcFactory.ndefTypeName(it.tag) } ?: "—")
      }

      VerticalGap()
      PreferenceGroup("模板列表") {
        if (profiles.isEmpty()) {
          EmptyHint("还没有 NFC 模板，点下面「新建模板」")
        } else {
          profiles.forEach { item ->
            NfcProfileRow(
                profile = item,
                active = item.id == nfc.profileId,
                onSelect = {
                  AppStore.update { cfg -> cfg.copy(nfc = cfg.nfc.copy(profileId = item.id)) }
                },
                onEdit = { editingId = item.id },
            )
          }
        }
        // 「添加」和列表同卡片（列表 → 添加）
        ArrowPreference(
            title = "新建模板",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = {
              // 新建：只开一个草稿编辑页，保存后才落进模板列表
              draftProfile = NfcFactory.defaultProfile(name = "NFC 模板 ${profiles.size + 1}")
              editingId = null
            },
        )
      }

      PreferenceHint("点模板进入编辑页；字段和 NDEF 记录都在编辑页里，保存后才生效。")

      PreferenceHint(
          "Reader Mode 可完整模拟；前台调度 / 系统 NDEF 发现依赖系统分发 Intent，模块侧无法伪造。" +
              "Tag / Ndef 依赖隐藏构造器，个别 ROM 可能构造失败（日志里会有记录）。"
      )
      VerticalGap(24)
    }
  }

  pendingClearId?.let { id ->
    ConfirmDialog(
        title = "清空记录",
        summary = "将删除这个标签的全部 NDEF 记录，不可恢复。",
        onDismiss = { pendingClearId = null },
        onConfirm = {
          clearRecords(id)
          pendingClearId = null
        },
    )
  }
}

// --------------------------------------------------------------------------- 模板行

@Composable
private fun NfcProfileRow(
    profile: NfcProfile,
    active: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
) {
  // 整行点击 = 设为当前模板；右侧箭头按钮 = 进编辑页（删除在编辑页右上角）
  ArrowPreference(
      title = profile.name.ifBlank { "未命名标签" },
      summary = (if (active) "当前 · " else "") + profileSummary(profile),
      startAction = {
        AppIcon(
            icon = R.drawable.ic_nfc,
            contentDescription = null,
            tint =
                if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground,
        )
      },
      endActions = {
        IconButton(onClick = onEdit) {
          AppIcon(
              icon = R.drawable.ic_edit,
              contentDescription = "编辑模板",
              tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          )
        }
      },
      onClick = onSelect,
  )
}

// --------------------------------------------------------------------------- 模板编辑（二级页）

@Composable
private fun NfcEditorPage(
    initial: NfcProfile,
    creating: Boolean,
    onSave: (NfcProfile) -> Unit,
    onBack: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
  // 编辑中的草稿：只有点「保存 / 添加模板」才写回配置（新建取消后不会在列表里留下空模板）
  var draft by remember(initial.id) { mutableStateOf(initial) }
  var recordIndex by remember { mutableStateOf<Int?>(null) }
  var pendingClear by remember { mutableStateOf(false) }
  var confirmDelete by remember { mutableStateOf(false) }
  val tag = draft.tag

  ScreenScaffold(
      title = if (creating) "新建标签模板" else "编辑标签模板",
      subtitle = draft.name.ifBlank { "未命名标签" },
      onBack = onBack,
      // 删除模板放在编辑页右上角（列表行只负责选中/进入），与基站/蓝牙/Wi-Fi 编辑页一致
      actions = {
        if (onDelete != null) {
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
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      PreferenceGroup("标签") {
        SwitchPreference(
            title = "可写",
            startAction = {
              AppIcon(
                  R.drawable.ic_check,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = tag.writable,
            onCheckedChange = { checked -> draft = draft.copy(tag = tag.copy(writable = checked)) },
        )
        InfoPreference("NDEF 类型", NfcFactory.ndefTypeName(tag))
        InfoPreference("记录数", "${tag.records.size} 条")
      }

      VerticalGap(8)
      FormGroup {
        LabeledField(
            label = "模板名称",
            value = draft.name,
            onValueChange = { text -> draft = draft.copy(name = text) },
        )
        LabeledField(
            label = "标签 ID（十六进制）",
            value = tag.idHex,
            placeholder = "例如 04A1B2C3D4E5F6",
            keyboardType = KeyboardType.Ascii,
            onValueChange = { text ->
              draft = draft.copy(tag = tag.copy(idHex = NfcFactory.sanitizeHex(text)))
            },
        )
        LabeledField(
            label = "技术类型（逗号分隔，可写短名）",
            value = tag.techList.joinToString(", ") { shortTechName(it) },
            placeholder = "Ndef, NfcA",
            keyboardType = KeyboardType.Ascii,
            onValueChange = { text ->
              draft = draft.copy(tag = tag.copy(techList = NfcFactory.splitTechList(text)))
            },
        )
        if (
            tag.records.isNotEmpty() &&
                tag.techList.none { shortTechName(it).equals("Ndef", ignoreCase = true) }
        ) {
          // 没有 Ndef 技术位时系统的 Ndef.get(tag) 一定返回 null，提前提示，避免以为模拟没生效
          Text(
              text = "技术列表缺少 Ndef，App 调 Ndef.get(tag) 会拿到 null（建议补上 Ndef）",
              fontSize = MiuixTheme.textStyles.footnote1.fontSize,
              color = MiuixTheme.colorScheme.error,
              modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 8.dp),
          )
        }
        NumberField(
            label = "容量（字节）",
            value = tag.maxSize,
            range = 0..65535,
            onValueChange = { value -> draft = draft.copy(tag = tag.copy(maxSize = value)) },
        )
        NumberField(
            label = "重放间隔（毫秒，300-60000）",
            value = draft.repeatIntervalMs.toInt(),
            range = 300..60000,
            onValueChange = { value -> draft = draft.copy(repeatIntervalMs = value.toLong()) },
        )
      }

      VerticalGap()
      PreferenceGroup("NDEF 记录") {
        if (tag.records.isEmpty()) {
          EmptyHint("还没有 NDEF 记录，App 读到的会是空消息")
        } else {
          tag.records.forEachIndexed { index, record ->
            RecordRow(index = index, record = record, onClick = { recordIndex = index })
            if (index < tag.records.lastIndex) DividerRow()
          }
        }
        ArrowPreference(
            title = "追加记录",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = {
              if (tag.records.size < MAX_RECORDS) {
                draft = draft.copy(tag = tag.copy(records = tag.records + defaultRecord()))
                // 追加后直接打开这条记录的编辑弹窗
                recordIndex = draft.tag.records.lastIndex
              }
            },
        )
        if (tag.records.isNotEmpty()) {
          ArrowPreference(
              title = "清空记录",
              startAction = {
                AppIcon(
                    R.drawable.ic_delete,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.error,
                )
              },
              onClick = { pendingClear = true },
          )
        }
      }

      PreferenceHint(
          "Reader Mode 可完整模拟；前台调度 / 系统 NDEF 发现依赖系统分发 Intent，模块侧无法伪造。" +
              "Tag / Ndef 依赖隐藏构造器，个别 ROM 可能构造失败（日志里会有记录）。"
      )
      VerticalGap()
      Row(Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp)) {
        SecondaryButton(text = "取消", onClick = onBack, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        PrimaryButton(
            text = if (creating) "添加模板" else "保存",
            onClick = { onSave(draft) },
            modifier = Modifier.weight(1f),
        )
      }
      VerticalGap(24)
    }
  }

  recordIndex?.let { index ->
    val record = draft.tag.records.getOrNull(index)
    if (record != null) {
      RecordDialog(
          index = index,
          record = record,
          onDismiss = { recordIndex = null },
          onChange = { updated ->
            draft =
                draft.copy(
                    tag =
                        draft.tag.copy(
                            records =
                                draft.tag.records.mapIndexed { i, item ->
                                  if (i == index) updated else item
                                }
                        )
                )
          },
          onDelete = {
            draft =
                draft.copy(
                    tag =
                        draft.tag.copy(
                            records = draft.tag.records.filterIndexed { i, _ -> i != index }
                        )
                )
            recordIndex = null
          },
      )
    }
  }
  if (pendingClear) {
    ConfirmDialog(
        title = "清空记录",
        summary = "将清空这个标签的全部 NDEF 记录（保存后才生效），不可恢复。",
        onDismiss = { pendingClear = false },
        onConfirm = {
          draft = draft.copy(tag = draft.tag.copy(records = emptyList()))
          pendingClear = false
        },
    )
  }
  if (confirmDelete && onDelete != null) {
    ConfirmDialog(
        title = "删除 NFC 模板",
        summary = "将删除「${draft.name.ifBlank { "未命名标签" }}」，不可恢复。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDelete()
        },
    )
  }
}

/** 记录行：标题写类型，摘要写内容，点行进弹窗编辑。 */
@Composable
private fun RecordRow(index: Int, record: NdefRecordSpec, onClick: () -> Unit) {
  BasicComponent(
      title = "记录 ${index + 1} · ${recordTypeLabels[recordTypeIndex(record)]}",
      summary = record.payload.ifBlank { "（空内容）" }.take(80),
      startAction = {
        AppIcon(
            R.drawable.ic_info,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onBackground,
        )
      },
      onClick = onClick,
  )
}

/** 记录编辑弹窗：类型 / TNF / 内容 / 十六进制开关，删除也在这里（带二次确认）。 */
@Composable
private fun RecordDialog(
    index: Int,
    record: NdefRecordSpec,
    onDismiss: () -> Unit,
    onChange: (NdefRecordSpec) -> Unit,
    onDelete: () -> Unit,
) {
  var confirmDelete by remember { mutableStateOf(false) }
  AppDialog(title = "记录 ${index + 1}", summary = "NDEF 记录内容", onDismiss = onDismiss) {
    Column(Modifier.fillMaxWidth()) {
      GlassDropdownPreference(
          backdrop = LocalGlassBackdrop.current,
          items = recordTypeLabels,
          selectedIndex = recordTypeIndex(record),
          title = "记录类型",
          onSelectedIndexChange = { selected ->
            when (selected) {
              0 -> onChange(record.copy(tnf = WELL_KNOWN_TNF, type = "T"))
              1 -> onChange(record.copy(tnf = WELL_KNOWN_TNF, type = "U"))
              else -> Unit // 自定义：保留当前 TNF / 类型，由下面的输入框改
            }
          },
      )
      FormGroup {
        NumberField(
            label = "TNF（0-7）",
            value = record.tnf,
            range = 0..7,
            onValueChange = { value -> onChange(record.copy(tnf = value)) },
        )
        LabeledField(
            label = "类型",
            value = record.type,
            placeholder = "T 文本 / U 链接 / 自定义 MIME",
            keyboardType = KeyboardType.Ascii,
            onValueChange = { text -> onChange(record.copy(type = text)) },
        )
        LabeledField(
            label = "内容",
            value = record.payload,
            placeholder = "文本记录写文字；URI 记录写完整链接",
            singleLine = false,
            onValueChange = { text -> onChange(record.copy(payload = text)) },
        )
      }
      SwitchPreference(
          title = "内容为十六进制",
          startAction = {
            AppIcon(
                R.drawable.ic_import,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onBackground,
            )
          },
          checked = record.payloadIsHex,
          onCheckedChange = { checked -> onChange(record.copy(payloadIsHex = checked)) },
      )
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassDialogButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
          Text("完成", style = MiuixTheme.textStyles.button)
        }
        GlassDialogButton(
            onClick = { confirmDelete = true },
            modifier = Modifier.weight(1f),
            role = GlassDialogButtonRole.Destructive,
        ) {
          Text("删除", style = MiuixTheme.textStyles.button)
        }
      }
    }
  }
  if (confirmDelete) {
    ConfirmDialog(
        title = "删除 NDEF 记录",
        summary = "将移除第 ${index + 1} 条记录（保存后生效），不可恢复。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDelete()
        },
    )
  }
}

private val recordTypeLabels = listOf("文本（T）", "URI（U）", "自定义")

/** 记录类型下拉的当前项：well-known 的 T / U 映射到前两项，其余都算自定义。 */
private fun recordTypeIndex(record: NdefRecordSpec): Int =
    when {
      record.tnf == WELL_KNOWN_TNF && record.type == "T" -> 0
      record.tnf == WELL_KNOWN_TNF && record.type == "U" -> 1
      else -> 2
    }

/** 数字输入框：内部保留文本状态，只在能解析成合法数字时才写回 store。 */
@Composable
private fun NumberField(label: String, value: Int, range: IntRange, onValueChange: (Int) -> Unit) {
  var text by remember(value) { mutableStateOf(value.toString()) }
  LabeledField(
      label = label,
      value = text,
      keyboardType = KeyboardType.Number,
      onValueChange = { raw ->
        val digits = raw.filter { it.isDigit() }.take(6)
        text = digits
        val parsed = digits.toIntOrNull()
        if (parsed != null && parsed in range) onValueChange(parsed)
      },
  )
}

// --------------------------------------------------------------------------- 数据操作

/** well-known 类型的 TNF 值（NdefRecord.TNF_WELL_KNOWN）。 */
private const val WELL_KNOWN_TNF = 1

/** 新记录的默认内容（与列表里「追加记录」一致）。 */
private fun defaultRecord(): NdefRecordSpec =
    NdefRecordSpec(tnf = WELL_KNOWN_TNF, type = "T", payload = "新的文本记录")

/** 单个模板的 NDEF 记录上限：标签容量有限，再多也没有实际意义。 */
private const val MAX_RECORDS = 16

private fun profileSummary(profile: NfcProfile): String {
  val tech =
      if (profile.tag.techList.isEmpty()) {
        "无技术"
      } else {
        profile.tag.techList.joinToString(" / ") { shortTechName(it) }
      }
  val id = profile.tag.idHex.ifBlank { "无 ID" }
  return "${profile.tag.records.size} 条记录 · $tech · ID $id"
}

private fun shortTechName(tech: String): String = tech.substringAfterLast('.')

private fun createProfile() {
  val existing = AppStore.config.value.nfcProfiles
  val created = NfcFactory.defaultProfile(name = "NFC 模板 ${existing.size + 1}")
  AppStore.update { cfg ->
    cfg.copy(nfcProfiles = cfg.nfcProfiles + created, nfc = cfg.nfc.copy(profileId = created.id))
  }
}

private fun deleteProfile(profileId: String) {
  AppStore.update { cfg ->
    val remaining = cfg.nfcProfiles.filterNot { it.id == profileId }
    val nextProfileId =
        if (cfg.nfc.profileId != profileId) {
          cfg.nfc.profileId
        } else {
          remaining.firstOrNull()?.id ?: ""
        }
    cfg.copy(nfcProfiles = remaining, nfc = cfg.nfc.copy(profileId = nextProfileId))
  }
}

private fun updateProfile(profileId: String, transform: (NfcProfile) -> NfcProfile) {
  AppStore.update { cfg ->
    cfg.copy(
        nfcProfiles =
            cfg.nfcProfiles.map { profile ->
              if (profile.id == profileId) transform(profile) else profile
            }
    )
  }
}

private fun updateTag(profileId: String, transform: (NfcTagSpec) -> NfcTagSpec) {
  updateProfile(profileId) { it.copy(tag = transform(it.tag)) }
}

private fun updateRecord(
    profileId: String,
    index: Int,
    transform: (NdefRecordSpec) -> NdefRecordSpec,
) {
  updateProfile(profileId) { profile ->
    profile.copy(
        tag =
            profile.tag.copy(
                records =
                    profile.tag.records.mapIndexed { i, record ->
                      if (i == index) transform(record) else record
                    }
            )
    )
  }
}

private fun addRecord(profileId: String) {
  updateProfile(profileId) { profile ->
    if (profile.tag.records.size >= MAX_RECORDS) {
      profile
    } else {
      profile.copy(
          tag =
              profile.tag.copy(
                  records =
                      profile.tag.records +
                          NdefRecordSpec(tnf = WELL_KNOWN_TNF, type = "T", payload = "新的文本记录")
              )
      )
    }
  }
}

private fun clearRecords(profileId: String) {
  updateProfile(profileId) { profile ->
    profile.copy(tag = profile.tag.copy(records = emptyList()))
  }
}

private fun removeRecord(profileId: String, index: Int) {
  updateProfile(profileId) { profile ->
    profile.copy(
        tag = profile.tag.copy(records = profile.tag.records.filterIndexed { i, _ -> i != index })
    )
  }
}
