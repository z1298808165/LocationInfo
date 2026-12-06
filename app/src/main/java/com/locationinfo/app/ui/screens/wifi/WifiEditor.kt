package com.locationinfo.app.ui.screens.wifi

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
import com.locationinfo.app.core.model.WifiAp
import com.locationinfo.app.core.wifi.WifiFactory
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.VerticalGap
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 接入点编辑面板的状态。
 *
 * 数值字段（信号强度 / 频率 / 速率）单独用字符串保存：直接绑 Int 的话， 用户把输入框清空的瞬间就会被回填成 0（`toIntOrNull()` 失败），表现为「删不掉数字」。
 */
internal class WifiEditState {
  var index by mutableStateOf(-1)
  var draft by mutableStateOf(WifiAp())
  var levelText by mutableStateOf("")
  var freqText by mutableStateOf("")
  var speedText by mutableStateOf("")

  /** -1 未在编辑，-2 表示新增。 */
  val editing: Boolean
    get() = index != -1

  val creating: Boolean
    get() = index == -2

  fun start(index: Int, ap: WifiAp) {
    this.index = index
    draft = ap
    levelText = ap.level.toString()
    freqText = ap.frequency.toString()
    speedText = ap.linkSpeed.toString()
  }

  fun cancel() {
    index = -1
  }
}

/**
 * 接入点编辑分组。
 *
 * 行全部换成了官方 Preference 组件（[SwitchPreference] / [BasicComponent]）， 输入仍然走项目统一的 [LabeledField]（内部是官方
 * TextField，带光标位置修正）。
 */
@Composable
internal fun WifiApEditor(
    edit: WifiEditState,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onDelete: (() -> Unit)?,
) {
  // 删除接入点是破坏性操作：先弹确认，避免误触
  var confirmDelete by remember { mutableStateOf(false) }
  PreferenceGroup(if (edit.creating) "新增接入点" else "编辑接入点") {
    SwitchPreference(
        title = "已连接该热点",
        startAction = {
          AppIcon(
              R.drawable.ic_check,
              contentDescription = null,
              tint = MiuixTheme.colorScheme.onBackground,
          )
        },
        checked = edit.draft.connected,
        onCheckedChange = { value -> edit.draft = edit.draft.copy(connected = value) },
    )
    SwitchPreference(
        title = "隐藏 SSID",
        startAction = {
          AppIcon(
              R.drawable.ic_close,
              contentDescription = null,
              tint = MiuixTheme.colorScheme.onBackground,
          )
        },
        checked = edit.draft.hidden,
        onCheckedChange = { value -> edit.draft = edit.draft.copy(hidden = value) },
    )
    if (onDelete != null) {
      BasicComponent(
          title = "删除这个接入点",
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
        title = "删除接入点",
        summary = "将从模板里移除「${edit.draft.ssid.ifBlank { "未命名热点" }}」，不可恢复。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDelete()
        },
    )
  }

  VerticalGap(8)
  // 表单字段与卡片对齐（pageMargin），间距由 LabeledField 自带的 10dp 提供
  FormGroup {
    LabeledField(
        label = "SSID（热点名称）",
        value = edit.draft.ssid,
        onValueChange = { edit.draft = edit.draft.copy(ssid = it) },
    )
    LabeledField(
        label = "BSSID（MAC，02 开头的本地管理地址）",
        value = edit.draft.bssid,
        onValueChange = { edit.draft = edit.draft.copy(bssid = it) },
    )
    if (!WifiFactory.isValidBssid(edit.draft.bssid)) {
      Text(
          text = "MAC 格式不合法，保存时会自动按 SSID 生成一个 02 开头的地址",
          fontSize = MiuixTheme.textStyles.footnote1.fontSize,
          color = MiuixTheme.colorScheme.error,
          modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
      )
    }
    LabeledField(
        label = "信号强度（dBm，-100 ~ -20）",
        value = edit.levelText,
        onValueChange = { edit.levelText = it.filter { ch -> ch == '-' || ch.isDigit() } },
        keyboardType = KeyboardType.Number,
    )
    LabeledField(
        label = "频率（MHz，2412 / 5180 …）",
        value = edit.freqText,
        onValueChange = { edit.freqText = it.filter { ch -> ch.isDigit() } },
        keyboardType = KeyboardType.Number,
    )
    LabeledField(
        label = "加密能力（capabilities）",
        value = edit.draft.capabilities,
        onValueChange = { edit.draft = edit.draft.copy(capabilities = it) },
    )
    LabeledField(
        label = "链路速率（Mbps，0 表示自动）",
        value = edit.speedText,
        onValueChange = { edit.speedText = it.filter { ch -> ch.isDigit() } },
        keyboardType = KeyboardType.Number,
    )
    LabeledField(
        label = "IP 地址（留空则 192.168.1.100）",
        value = edit.draft.ipAddress,
        onValueChange = { edit.draft = edit.draft.copy(ipAddress = it) },
    )
  }

  Row(Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp)) {
    SecondaryButton(text = "取消", onClick = onCancel, modifier = Modifier.weight(1f))
    Spacer(Modifier.width(10.dp))
    PrimaryButton(text = "保存", onClick = onSave, modifier = Modifier.weight(1f))
  }
}

/** 把编辑态收敛成可保存的 [WifiAp]：空值 / 非法值按模型约束兜底，不让脏数据进配置。 */
internal fun WifiEditState.toAp(): WifiAp {
  val fallbackBssid = WifiFactory.bssidFor(draft.ssid)
  return draft.copy(
      ssid = draft.ssid.trim().ifBlank { "FreeWiFi" },
      bssid =
          WifiFactory.normalizeBssid(
              if (WifiFactory.isValidBssid(draft.bssid)) draft.bssid else fallbackBssid
          ),
      level = (levelText.toIntOrNull() ?: draft.level).coerceIn(-100, -20),
      frequency = (freqText.toIntOrNull() ?: draft.frequency).coerceIn(2400, 7125),
      linkSpeed = (speedText.toIntOrNull() ?: draft.linkSpeed).coerceIn(0, 9600),
      capabilities = draft.capabilities.ifBlank { "[WPA2-PSK-CCMP][ESS]" },
  )
}
