package com.locationinfo.app.ui.screens.ble

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.ble.BleFactory
import com.locationinfo.app.core.model.BleDevice
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.VerticalGap
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val DEVICE_TYPE_LABELS = listOf("经典蓝牙", "低功耗", "双模")

/**
 * 设备编辑面板的状态。
 *
 * RSSI / 设备类别 / 厂商 ID / 发射功率都用字符串保存：直接绑 Int 的话， 用户把输入框清空的瞬间就会被回填成 0，十六进制字段还会被吃掉前缀 0。
 */
internal class BleEditState {
  var index by mutableStateOf(-1)
  var draft by mutableStateOf(BleDevice())
  var rssiText by mutableStateOf("")
  var classText by mutableStateOf("")
  var manufacturerIdText by mutableStateOf("")
  var txPowerText by mutableStateOf("")
  var uuidsText by mutableStateOf("")

  /** -1 未在编辑，-2 表示新增。 */
  val editing: Boolean
    get() = index != -1

  val creating: Boolean
    get() = index == -2

  fun start(index: Int, device: BleDevice) {
    this.index = index
    draft = device
    rssiText = device.rssi.toString()
    classText = "%06X".format(device.deviceClass and 0xFFFFFF)
    manufacturerIdText = "%04X".format(device.manufacturerId and 0xFFFF)
    txPowerText = device.txPower.toString()
    uuidsText = device.serviceUuids.joinToString(", ")
  }

  fun cancel() {
    index = -1
  }
}

/** 把编辑态收敛成可保存的 [BleDevice]：非法 UUID 直接丢掉，MAC 规范化，数值夹回合理区间。 */
internal fun BleEditState.toDevice(): BleDevice {
  val uuids =
      uuidsText
          .split(',', ';', '\n', ' ')
          .map { it.trim() }
          .filter { it.isNotEmpty() && BleFactory.parseUuid(it) != null }
  return draft.copy(
      name = draft.name.trim().ifBlank { "未命名设备" },
      address = normalizeMac(draft.address),
      rssi = (rssiText.toIntOrNull() ?: draft.rssi).coerceIn(-100, -20),
      deviceClass = (classText.trim().toIntOrNull(16) ?: draft.deviceClass),
      manufacturerId = (manufacturerIdText.trim().toIntOrNull(16) ?: draft.manufacturerId),
      txPower = (txPowerText.toIntOrNull() ?: draft.txPower).coerceIn(-100, 20),
      serviceUuids = uuids,
  )
}

/** 设备编辑分组：字段用 [LabeledField]，枚举与开关用官方 Preference 行。 */
@Composable
internal fun BleDeviceEditor(
    edit: BleEditState,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onDelete: (() -> Unit)?,
) {
  // 删除设备前先确认（破坏性操作）
  var confirmDelete by remember { mutableStateOf(false) }
  // 卡片里只放「设置行」（下拉 / 开关 / 删除）；输入框一律放在卡片外的 FormGroup，
  // 与其它页面一样是「卡片外边距 + 行内 16dp」，不再出现「输入框插在卡片里、下面又是整页宽」的混排。
  PreferenceGroup(if (edit.creating) "新增设备" else "编辑设备") {
    GlassDropdownPreference(
        backdrop = LocalGlassBackdrop.current,
        items = DEVICE_TYPE_LABELS,
        selectedIndex = typeIndex(edit.draft.deviceType),
        title = "设备类型",
        startAction = {
          AppIcon(
              R.drawable.ic_bluetooth,
              contentDescription = null,
              tint = MiuixTheme.colorScheme.onBackground,
          )
        },
        onSelectedIndexChange = { index ->
          edit.draft = edit.draft.copy(deviceType = typeOfIndex(index))
        },
    )
    SwitchPreference(
        title = "已配对",
        startAction = {
          AppIcon(
              R.drawable.ic_check,
              contentDescription = null,
              tint = MiuixTheme.colorScheme.onBackground,
          )
        },
        checked = edit.draft.bonded,
        onCheckedChange = { value -> edit.draft = edit.draft.copy(bonded = value) },
    )
    SwitchPreference(
        title = "可连接",
        startAction = {
          AppIcon(
              R.drawable.ic_bluetooth,
              contentDescription = null,
              tint = MiuixTheme.colorScheme.onBackground,
          )
        },
        checked = edit.draft.connectable,
        onCheckedChange = { value -> edit.draft = edit.draft.copy(connectable = value) },
    )
    if (onDelete != null) {
      BasicComponent(
          title = "删除这个设备",
          titleColor =
              BasicComponentColors(
                  color = MiuixTheme.colorScheme.error,
                  disabledColor = MiuixTheme.colorScheme.disabledOnSecondaryVariant,
              ),
          onClick = { confirmDelete = true },
      )
    }
  }
  if (confirmDelete && onDelete != null) {
    ConfirmDialog(
        title = "删除蓝牙设备",
        summary = "将从模板里移除「${edit.draft.name.ifBlank { "未命名设备" }}」，不可恢复。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDelete()
        },
    )
  }

  VerticalGap(8)
  FormGroup {
    LabeledField(
        label = "设备名称",
        value = edit.draft.name,
        onValueChange = { edit.draft = edit.draft.copy(name = it) },
    )
    LabeledField(
        label = "MAC 地址（AA:BB:CC:DD:EE:FF）",
        value = edit.draft.address,
        onValueChange = { edit.draft = edit.draft.copy(address = it) },
    )
    if (!isValidMac(edit.draft.address)) {
      Text(
          text = "MAC 格式不合法，保存时会被规范化；仍不合法则该设备的扫描结果会被跳过",
          fontSize = MiuixTheme.textStyles.footnote1.fontSize,
          color = MiuixTheme.colorScheme.error,
          modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
      )
    }
    LabeledField(
        label = "信号强度 RSSI（dBm，-100 ~ -20）",
        value = edit.rssiText,
        onValueChange = { edit.rssiText = it.filter { ch -> ch == '-' || ch.isDigit() } },
        keyboardType = KeyboardType.Number,
    )
    LabeledField(
        label = "设备类别（十六进制，如 00240404）",
        value = edit.classText,
        onValueChange = { edit.classText = it.filter { ch -> ch.isLetterOrDigit() } },
        keyboardType = KeyboardType.Ascii,
    )
    LabeledField(
        label = "厂商 ID（十六进制，如 004C）",
        value = edit.manufacturerIdText,
        onValueChange = { edit.manufacturerIdText = it.filter { ch -> ch.isLetterOrDigit() } },
        keyboardType = KeyboardType.Ascii,
    )
    LabeledField(
        label = "厂商数据（十六进制，可留空）",
        value = edit.draft.manufacturerData,
        onValueChange = { edit.draft = edit.draft.copy(manufacturerData = it) },
    )
    LabeledField(
        label = "发射功率 TX Power（dBm）",
        value = edit.txPowerText,
        onValueChange = { edit.txPowerText = it.filter { ch -> ch == '-' || ch.isDigit() } },
        keyboardType = KeyboardType.Number,
    )
    LabeledField(
        label = "服务 UUID（逗号分隔）",
        value = edit.uuidsText,
        onValueChange = { edit.uuidsText = it },
    )
  }

  Row(Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp)) {
    SecondaryButton(text = "取消", onClick = onCancel, modifier = Modifier.weight(1f))
    Spacer(Modifier.width(10.dp))
    PrimaryButton(text = "保存", onClick = onSave, modifier = Modifier.weight(1f))
  }
}

internal fun typeLabel(type: Int): String =
    when (type) {
      1 -> "经典蓝牙"
      3 -> "双模"
      else -> "低功耗"
    }

internal fun typeIndex(type: Int): Int =
    when (type) {
      1 -> 0
      3 -> 2
      else -> 1
    }

internal fun typeOfIndex(index: Int): Int =
    when (index) {
      0 -> 1
      2 -> 3
      else -> 2
    }

/** 规范化 MAC：大写、冒号分隔。 */
internal fun normalizeMac(raw: String): String {
  val hex = raw.filter { it.isLetterOrDigit() }.uppercase()
  if (hex.length != 12) return raw.trim().uppercase()
  return buildString(17) {
    for (i in 0 until 6) {
      if (i > 0) append(':')
      append(hex, i * 2, i * 2 + 2)
    }
  }
}

internal fun isValidMac(raw: String): Boolean =
    Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$").matches(raw.trim())
