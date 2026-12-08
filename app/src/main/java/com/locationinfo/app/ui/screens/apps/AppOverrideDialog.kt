package com.locationinfo.app.ui.screens.apps

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.AppOverride
import com.locationinfo.app.core.model.CoordSysOption
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.components.AppDialog
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 按应用配置弹窗。
 *
 * 结构：每项能力一行官方 `SwitchPreference`（标题 + 跟随状态），**开关打开后**紧跟它自己的二级设置项 （`ArrowPreference` 展开候选，选中项用主色
 * `BasicComponent` 标出），一级/二级一一对应， 不会出现「一堆开关 + 一堆下拉，不知道哪个配哪个」。 弹窗内行内边距收窄到 4dp/6dp：对话框本身已经很窄，用页面那套
 * 16dp 会把标题挤成两行。
 */
@Composable
internal fun AppOverrideDialog(
    packageName: String,
    label: String,
    config: AppConfig,
    onDismiss: () -> Unit,
) {
  val override = config.scope.overrides[packageName]
  val rowMargin = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
  // 哪一项能力刚被用户打开：它自己的二级设置项要自动滚进视野（否则会被弹窗滚动区裁掉，
  // 表现为「打开了开关却看不到素材/模板选择，只能看到跟随全局」，见 docs/CONTRACTS.md 的弹窗约定）
  var revealFeature by remember { mutableStateOf<SimFeature?>(null) }

  fun setOverride(transform: (AppOverride) -> AppOverride) {
    AppStore.update { current ->
      val existing = current.scope.overrides[packageName] ?: AppOverride(packageName = packageName)
      current.copy(
          scope =
              current.scope.copy(
                  overrides = current.scope.overrides + (packageName to transform(existing))
              )
      )
    }
  }

  AppDialog(
      title = label,
      summary = "单独配置这个应用的模拟能力；不设置就跟随全局",
      onDismiss = onDismiss,
  ) {
    Column(Modifier.fillMaxWidth()) {
      // 内容超过一屏时在弹窗内部滚动，避免底部按钮压在系统导航区上
      val scrollState = rememberScrollState()

      // 高度按屏幕给：写死 460dp 时「摄像头」这一项（最后一行 + 它自己的素材选择）正好被裁在可视区外，
      // 打开开关后看不到任何二级选项。取值夹在 360~560dp，矮屏上仍然整体可滚。
      val screenHeight = LocalConfiguration.current.screenHeightDp.dp
      val listMaxHeight = (screenHeight * 0.62f).coerceIn(360.dp, 560.dp)
      Column(Modifier.fillMaxWidth().heightIn(max = listMaxHeight).verticalScroll(scrollState)) {
        SimFeature.entries.forEachIndexed { index, feature ->
          val value = override?.feature(feature)
          val effective = value ?: config.globalFeatureEnabled(feature)
          // 这一行自己展开的二级设置项要能被滚进视野：弹窗内容限高 460dp，
          // 最后一项（摄像头）的二级项正好落在可视区边界外，不滚过去就等于「没有这个选项」
          val revealRequester = remember(feature) { BringIntoViewRequester() }
          LaunchedEffect(revealFeature, effective) {
            if (effective && revealFeature == feature) revealRequester.bringIntoView()
          }

          SwitchPreference(
              title = feature.label,
              summary =
                  when (value) {
                    null -> "跟随全局（当前${if (effective) "开" else "关"}）"
                    true -> "单独开启"
                    false -> "单独关闭"
                  },
              checked = effective,
              insideMargin = rowMargin,
              onCheckedChange = { checked ->
                setOverride { it.withFeature(feature, checked) }
                revealFeature = if (checked) feature else null
              },
              bottomAction =
                  if (value != null) {
                    {
                      Text(
                          text = "跟随全局",
                          fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                          color = MiuixTheme.colorScheme.primary,
                          modifier =
                              Modifier.clickable { setOverride { it.withFeature(feature, null) } }
                                  .padding(top = 4.dp),
                      )
                    }
                  } else {
                    null
                  },
          )

          // 开关打开后，紧跟着显示它自己的设置项（二级）
          if (effective) {
            Column(Modifier.bringIntoViewRequester(revealRequester)) {
              when (feature) {
                SimFeature.LOCATION -> {
                  SubPicker(
                      title = "定位点",
                      current =
                          if (override?.hasPoint() == true) {
                            "%.5f, %.5f".format(override.latitude, override.longitude)
                          } else {
                            "跟随全局"
                          },
                      options =
                          listOf(
                              "跟随全局（${"%.4f".format(config.location.latitude)}, " +
                                  "${"%.4f".format(config.location.longitude)}）" to null
                          ) +
                              config.favorites.map {
                                "${it.name}（${"%.4f".format(it.latitude)}, " +
                                    "${"%.4f".format(it.longitude)}）" to it.id
                              },
                      selected = if (override?.hasPoint() == true) "custom" else null,
                      rowMargin = rowMargin,
                      onPick = { id ->
                        val favorite = config.favorites.firstOrNull { it.id == id }
                        setOverride {
                          if (favorite == null) it.copy(latitude = null, longitude = null)
                          else it.copy(latitude = favorite.latitude, longitude = favorite.longitude)
                        }
                      },
                  )
                  SubPicker(
                      title = "坐标系",
                      current = override?.coordinateSystem?.label ?: "跟随全局",
                      options =
                          listOf("跟随全局（${config.location.coordinateSystem.label}）" to null) +
                              CoordSysOption.entries.map { it.label to it.name },
                      selected = override?.coordinateSystem?.name,
                      rowMargin = rowMargin,
                      onPick = { name ->
                        setOverride {
                          it.copy(coordinateSystem = name?.let { n -> CoordSysOption.valueOf(n) })
                        }
                      },
                  )
                }

                SimFeature.CELLULAR ->
                    SubPicker(
                        title = "基站模板",
                        current =
                            config.cellularProfiles
                                .firstOrNull { it.id == override?.cellularProfileId }
                                ?.name ?: "跟随全局",
                        options =
                            listOf("跟随全局" to null) +
                                config.cellularProfiles.map { it.name to it.id },
                        selected = override?.cellularProfileId,
                        rowMargin = rowMargin,
                        onPick = { id -> setOverride { it.copy(cellularProfileId = id) } },
                    )

                SimFeature.WIFI ->
                    SubPicker(
                        title = "Wi-Fi 场景",
                        current =
                            config.wifiProfiles
                                .firstOrNull { it.id == override?.wifiProfileId }
                                ?.name ?: "跟随全局",
                        options =
                            listOf("跟随全局" to null) + config.wifiProfiles.map { it.name to it.id },
                        selected = override?.wifiProfileId,
                        rowMargin = rowMargin,
                        onPick = { id -> setOverride { it.copy(wifiProfileId = id) } },
                    )

                SimFeature.BLE ->
                    SubPicker(
                        title = "蓝牙场景",
                        current =
                            config.bleProfiles.firstOrNull { it.id == override?.bleProfileId }?.name
                                ?: "跟随全局",
                        options =
                            listOf("跟随全局" to null) + config.bleProfiles.map { it.name to it.id },
                        selected = override?.bleProfileId,
                        rowMargin = rowMargin,
                        onPick = { id -> setOverride { it.copy(bleProfileId = id) } },
                    )

                SimFeature.NFC ->
                    SubPicker(
                        title = "NFC 标签",
                        current =
                            config.nfcProfiles.firstOrNull { it.id == override?.nfcProfileId }?.name
                                ?: "跟随全局",
                        options =
                            listOf("跟随全局" to null) + config.nfcProfiles.map { it.name to it.id },
                        selected = override?.nfcProfileId,
                        rowMargin = rowMargin,
                        onPick = { id -> setOverride { it.copy(nfcProfileId = id) } },
                    )

                SimFeature.CAMERA ->
                    if (config.camera.media.isEmpty()) {
                      // 没有素材时给一句明确的话，而不是只显示「跟随全局」让用户以为没得选
                      BasicComponent(
                          title = "还没有素材",
                          summary = "先在「虚拟摄像头」页导入视频或图片，这里才能按应用指定",
                          insideMargin = rowMargin,
                      )
                    } else {
                      SubPicker(
                          title = "摄像头素材",
                          current =
                              config.camera.media
                                  .firstOrNull { it.id == override?.cameraMediaId }
                                  ?.name ?: "跟随全局",
                          options =
                              listOf("跟随全局" to null) + config.camera.media.map { it.name to it.id },
                          selected = override?.cameraMediaId,
                          rowMargin = rowMargin,
                          onPick = { id -> setOverride { it.copy(cameraMediaId = id) } },
                      )
                    }
              }
            }
          }

          if (index != SimFeature.entries.lastIndex) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
          }
        }
      }

      Spacer(Modifier.height(14.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassDialogButton(
            onClick = {
              AppStore.update { current ->
                val cleaned =
                    current.scope.overrides[packageName]?.copy(
                        location = null,
                        cellular = null,
                        wifi = null,
                        ble = null,
                        nfc = null,
                        camera = null,
                        latitude = null,
                        longitude = null,
                        coordinateSystem = null,
                        wifiProfileId = null,
                        cellularProfileId = null,
                        bleProfileId = null,
                        nfcProfileId = null,
                        cameraMediaId = null,
                    )
                current.copy(
                    scope =
                        current.scope.copy(
                            overrides =
                                if (cleaned == null) current.scope.overrides
                                else current.scope.overrides + (packageName to cleaned)
                        )
                )
              }
            },
            modifier = Modifier.weight(1f),
            // 清空该应用的全部单独配置 = 破坏性操作，用官方 Destructive 语义（错误色）
            role = GlassDialogButtonRole.Destructive,
        ) {
          Text("全部跟随全局", style = MiuixTheme.textStyles.button)
        }
        GlassDialogButton(
            onClick = onDismiss,
            modifier = Modifier.weight(1f),
            role = GlassDialogButtonRole.Primary,
        ) {
          Text("完成", style = MiuixTheme.textStyles.button)
        }
      }
    }
  }
}

/**
 * 二级设置项（弹窗内）：`ArrowPreference` 显示当前值，点按**就地展开**官方 `BasicComponent` 候选，选中项主色。
 *
 * 为什么不用官方 `OverlayDropdownPreference`：在 `GlassDialog` 里点它不会弹出任何东西 （0.9.5-rc04 实测候选项没有进入 UI 树、也没有创建
 * popup 窗口；`renderInRootScaffold = false` 同样无效）， 而页面级的下拉是正常的。0.9.5-rc05
 * 复核时承载弹层的库侧代码一行未改，限制仍在，所以「弹窗内」保留就地展开， 页面级继续走官方组件；等库修好后再切。
 */
@Composable
private fun SubPicker(
    title: String,
    current: String,
    options: List<Pair<String, String?>>,
    selected: String?,
    rowMargin: PaddingValues,
    onPick: (String?) -> Unit,
) {
  var expanded by remember { mutableStateOf(false) }
  // 展开的候选项同样要滚进视野：候选列表可能很长（素材 / 模板），底部展开时会被裁掉
  val requester = remember { BringIntoViewRequester() }
  LaunchedEffect(expanded) { if (expanded) requester.bringIntoView() }
  ArrowPreference(
      title = title,
      summary = current,
      insideMargin = rowMargin,
      onClick = { expanded = !expanded },
  )
  if (expanded) {
    Column(Modifier.bringIntoViewRequester(requester)) {
      options.forEach { (label, value) ->
        BasicComponent(
            title = label,
            titleColor =
                BasicComponentColors(
                    color =
                        if (value == selected) MiuixTheme.colorScheme.primary
                        else MiuixTheme.colorScheme.onSurface,
                    disabledColor = MiuixTheme.colorScheme.disabledOnSecondaryVariant,
                ),
            insideMargin = PaddingValues(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            onClick = {
              onPick(value)
              expanded = false
            },
        )
      }
    }
  }
}
