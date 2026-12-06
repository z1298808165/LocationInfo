package com.locationinfo.app.ui.screens.ble

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.ble.BleFactory
import com.locationinfo.app.core.model.BleConfig
import com.locationinfo.app.core.model.BleDevice
import com.locationinfo.app.core.model.BleProfile
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.topBarScroll
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 蓝牙 / BLE 模拟页面。
 *
 * 结构按 MIUIX 官方设置页重排：`SmallTitle` 分组 + 卡片 + 官方 Preference 行。 所有修改都通过 [AppStore.update] 写回
 * `AppConfig.ble` / `AppConfig.bleProfiles`。
 */
@Composable
fun BleScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val ble = config.ble
  val profile = config.activeBleProfile()
  val devices = profile?.devices.orEmpty()

  val edit = remember { BleEditState() }
  // 编辑器是页面内的「二级页」：系统返回先收起它，否则会直接退回地图页
  BackHandler(enabled = edit.editing) { edit.cancel() }
  val scrollState = rememberScrollState()

  // 广播参数用独立草稿，避免每敲一个字符就写一次配置
  var advName by
      remember(profile?.advertiseName) { mutableStateOf(profile?.advertiseName ?: "LocationInfo") }
  var advUuid by
      remember(profile?.advertiseServiceUuid) {
        mutableStateOf(profile?.advertiseServiceUuid ?: "0000FFF0-0000-1000-8000-00805F9B34FB")
      }

  fun updateBle(transform: (BleConfig) -> BleConfig) {
    AppStore.update { it.copy(ble = transform(it.ble)) }
  }

  /** 修改当前生效的模板；没有模板时先落一份默认模板再改。 */
  fun updateProfile(transform: (BleProfile) -> BleProfile) {
    AppStore.update { cfg ->
      val list = cfg.bleProfiles.toMutableList()
      if (list.isEmpty()) {
        val created = transform(BleFactory.defaultProfile())
        return@update cfg.copy(
            bleProfiles = listOf(created),
            ble = cfg.ble.copy(profileId = created.id),
        )
      }
      val index = list.indexOfFirst { it.id == cfg.ble.profileId }.takeIf { it >= 0 } ?: 0
      val updated = transform(list[index])
      list[index] = updated
      cfg.copy(bleProfiles = list, ble = cfg.ble.copy(profileId = updated.id))
    }
  }

  fun deleteAt(index: Int) {
    updateProfile { p -> p.copy(devices = p.devices.filterIndexed { i, _ -> i != index }) }
    edit.cancel()
  }

  fun saveDraft() {
    val item = edit.toDevice()
    val target = edit.index
    updateProfile { p ->
      val list = p.devices.toMutableList()
      if (target !in list.indices) list.add(item) else list[target] = item
      p.copy(devices = list)
    }
    edit.cancel()
  }

  fun generateDefault() {
    val preset = BleFactory.defaultProfile()
    AppStore.update { cfg ->
      val others = cfg.bleProfiles.filter { it.id != preset.id }
      cfg.copy(
          bleProfiles = others + preset,
          ble = cfg.ble.copy(enabled = true, profileId = preset.id),
      )
    }
    edit.cancel()
  }

  fun saveAdvertise() {
    updateProfile { p ->
      p.copy(
          advertiseName = advName.trim().ifBlank { "LocationInfo" },
          advertiseServiceUuid = advUuid.trim().ifBlank { "0000FFF0-0000-1000-8000-00805F9B34FB" },
      )
    }
  }

  ScreenScaffold(
      title =
          if (edit.editing) {
            if (edit.creating) "新增蓝牙设备" else "编辑蓝牙设备"
          } else {
            "蓝牙模拟"
          },
      subtitle = if (edit.editing) "改完点保存写回模板" else "虚拟 BLE 扫描结果与配对列表",
      // 编辑态用同一套顶栏：返回键先收起编辑器（系统返回也走同一个 BackHandler）
      onBack = if (edit.editing) ({ edit.cancel() }) else onBack,
  ) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                // 先滚动、再让出顶栏/导航栏高度：内容从玻璃栏下面穿过
                .topBarScroll()
                .verticalScroll(scrollState, overscrollEffect = null)
                .padding(padding)
    ) {
      // 编辑态只显示编辑器：之前把它插在「设备列表」和「快捷操作」之间，页面被切成三段
      if (edit.editing) {
        BleDeviceEditor(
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
            title = "启用蓝牙模拟",
            startAction = {
              AppIcon(
                  R.drawable.ic_bluetooth,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = ble.enabled,
            onCheckedChange = { value -> updateBle { it.copy(enabled = value) } },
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
            checked = ble.keepRealScanResults,
            onCheckedChange = { value -> updateBle { it.copy(keepRealScanResults = value) } },
        )
      }

      VerticalGap()
      PreferenceGroup("当前环境") {
        InfoPreference(
            "模拟状态",
            if (ble.enabled) "已开启" else "已关闭",
            valueColor =
                if (ble.enabled) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        InfoPreference("模板", profile?.name ?: "未创建（将自动生成）")
        InfoPreference("设备数量", "${devices.size} 个")
        InfoPreference("已配对", "${devices.count { it.bonded }} 个")
        InfoPreference("广播名称", profile?.advertiseName ?: "LocationInfo")
      }

      VerticalGap()
      PreferenceGroup("设备列表") {
        if (devices.isEmpty()) {
          EmptyHint("还没有设备，点下面「新增设备」或「一键生成默认环境」")
        } else {
          devices.forEachIndexed { index, device ->
            BleDeviceRow(device = device, onClick = { edit.start(index, device) })
          }
        }
        // 「添加」和列表同卡片（列表 → 添加），不用滚到另一个分组去找
        ArrowPreference(
            title = "新增设备",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = {
              edit.start(
                  -2,
                  BleDevice(
                      name = "新设备",
                      address = "02:00:00:00:00:01",
                      rssi = -60,
                      deviceType = 2,
                  ),
              )
            },
        )
      }

      VerticalGap()
      PreferenceGroup("快捷操作") {
        ArrowPreference(
            startAction = {
              AppIcon(
                  R.drawable.ic_star,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            title = "一键生成默认环境",
            onClick = { generateDefault() },
        )
      }

      VerticalGap()
      // 输入框不再塞进卡片：卡片只放设置行，字段统一在卡片外的 FormGroup（与其它页面同宽）
      PreferenceGroup("广播参数（仅保存意图）") { InfoPreference("说明", "只保存到配置，不会真的发起广播") }
      VerticalGap(8)
      FormGroup {
        LabeledField(label = "广播名称", value = advName, onValueChange = { advName = it })
        LabeledField(label = "广播服务 UUID", value = advUuid, onValueChange = { advUuid = it })
      }
      PrimaryButton(
          text = "保存广播参数",
          onClick = { saveAdvertise() },
          modifier =
              Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin, vertical = 8.dp),
      )

      PreferenceHint("模拟只在「开始模拟」后、且当前应用在作用域内时生效。")
      VerticalGap(24)
    }
  }
}

@Composable
private fun BleDeviceRow(device: BleDevice, onClick: () -> Unit) {
  ArrowPreference(
      title = device.name.ifBlank { "未知设备" },
      summary =
          buildString {
            if (device.bonded) append("已配对 · ")
            append("${device.address} · ${device.rssi} dBm · ${typeLabel(device.deviceType)}")
            if (device.connectable) append(" · 可连接")
          },
      startAction = {
        AppIcon(
            icon = R.drawable.ic_bluetooth,
            tint =
                if (device.bonded) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
      },
      onClick = onClick,
  )
}
