package com.locationinfo.app.ui.screens.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.geo.format
import com.locationinfo.app.core.model.CoordSysOption
import com.locationinfo.app.core.model.RunMode
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.MapGeocoder
import com.locationinfo.app.data.PlaceResult
import com.locationinfo.app.data.RemoteBridge
import com.locationinfo.app.service.SimulationService
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.DividerRow
import com.locationinfo.app.ui.components.Dot
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.LocalBottomBarInset
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.StatusPill
import com.locationinfo.app.ui.components.floatingSurface
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.safeAreaHorizontal
import com.locationinfo.app.ui.components.safeAreaTopBar
import com.locationinfo.app.ui.map.MapCamera
import com.locationinfo.app.ui.map.MapMarker
import com.locationinfo.app.ui.map.MapView
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Main map page: pick a point, tune parameters and start / stop the simulation. */
@Composable
fun MapScreen(onOpenSettings: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val tick by AppLog.tick.collectAsState()
  val bridge by RemoteBridge.status.collectAsState()
  val context = androidx.compose.ui.platform.LocalContext.current
  val scope = rememberCoroutineScope()
  val messenger = rememberMessenger()

  val playing = config.playing
  var selected by remember {
    mutableStateOf(GeoPoint(config.location.latitude, config.location.longitude))
  }
  var camera by remember { mutableStateOf(MapCamera(selected, 16, false)) }
  // 每次「主动移动相机」都递增序号：用户手动拖动过地图后，相机状态还是旧值，
  // 再点「我的位置」如果点位一样就不会触发重组（表现为点了地图不动）。
  var cameraSeq by remember { mutableStateOf(0) }
  fun moveCamera(point: GeoPoint, zoom: Int, animate: Boolean) {
    cameraSeq += 1
    camera = MapCamera(point, zoom, animate, cameraSeq)
  }
  var showSearch by remember { mutableStateOf(false) }
  var showParams by remember { mutableStateOf(false) }
  var showFavorites by remember { mutableStateOf(false) }
  var showQuick by remember { mutableStateOf(false) }
  var results by remember { mutableStateOf<List<PlaceResult>>(emptyList()) }
  var searching by remember { mutableStateOf(false) }
  var searchHint by remember { mutableStateOf("") }
  var query by remember { mutableStateOf("") }
  var address by remember { mutableStateOf("") }

  // 进入页面：模拟中就把相机放在模拟点上；没在模拟才定位到「我当前位置」。
  // 两种情况都**只移动相机**，不改写模拟坐标（否则「当前位置」会把模拟点改成真实位置）。
  LaunchedEffect(Unit) {
    if (playing) {
      moveCamera(selected, 17, false)
      return@LaunchedEffect
    }
    queryRealLocation(
        context = context,
        onResult = { point, source ->
          moveCamera(point, 17, false)
          AppLog.add("Map", "已定位到当前位置（$source）")
        },
        onFail = { AppLog.add("Map", "无法获取当前位置：请确认已授予定位权限并打开 GPS") },
    )
  }

  // 跟随模拟位置：只有位置真的动了（>20m）才移动相机，避免每秒都把用户拖回来的视角顶回去。
  LaunchedEffect(tick.timestamp, playing) {
    if (playing && tick.fix.latitude != 0.0) {
      val next = GeoPoint(tick.fix.latitude, tick.fix.longitude)
      selected = next
      val distance = camera.point.distanceTo(next)
      if (distance > 20.0) {
        moveCamera(next, camera.zoom, false)
      }
    }
  }

  LaunchedEffect(selected) {
    if (address.isBlank()) {
      address = MapGeocoder.reverse(AppStore.config.value.map, selected) ?: ""
    }
  }

  Box(Modifier.fillMaxSize()) {
    MapView(
        modifier = Modifier.fillMaxSize(),
        camera = camera,
        tileSource = config.map.tileSource.jsName,
        amapAppKey = config.map.amapAppKey,
        markers =
            buildList {
              add(
                  MapMarker(
                      id = "fake",
                      point = selected,
                      color = if (playing) "#e8453c" else "#2e6be6",
                      label = if (playing) "模拟位置" else "选中位置",
                  )
              )
              config.favorites.take(30).forEachIndexed { index, favorite ->
                add(
                    MapMarker(
                        id = "fav:$index",
                        point = GeoPoint(favorite.latitude, favorite.longitude),
                        color = "#f2a33c",
                        label = favorite.name,
                        kind = "dot",
                    )
                )
              }
            },
        accuracyMeters = if (playing) config.location.accuracy else null,
        onMapClick = { point ->
          selected = point
          address = ""
          AppStore.update {
            it.copy(
                location = it.location.copy(latitude = point.latitude, longitude = point.longitude)
            )
          }
        },
        onMarkerClick = { id ->
          if (id.startsWith("fav:")) {
            val index = id.substringAfter(':').toIntOrNull() ?: -1
            config.favorites.getOrNull(index)?.let { favorite ->
              val point = GeoPoint(favorite.latitude, favorite.longitude)
              selected = point
              moveCamera(point, 16, true)
              AppStore.update {
                it.copy(
                    location =
                        it.location.copy(latitude = point.latitude, longitude = point.longitude)
                )
              }
            }
          }
        },
    )

    // ---------------- top status bar ----------------
    Row(
        modifier =
            Modifier.align(Alignment.TopCenter)
                .safeAreaTopBar()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .fillMaxWidth()
                .floatingSurface(18.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Dot(if (playing) Color(0xFF31C48D) else MiuixTheme.colorScheme.onSurfaceVariantSummary)
      Spacer(Modifier.width(8.dp))
      Column(Modifier.weight(1f)) {
        Text(
            text = if (playing) "正在模拟" else "未开始模拟",
            fontSize = MiuixTheme.textStyles.subtitle.fontSize,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
        )
        Text(
            text =
                buildString {
                  append(config.mode.label)
                  append(" · ")
                  append(
                      if (bridge == RemoteBridge.Status.CONNECTED) "LSPosed 已连接" else "LSPosed 未连接"
                  )
                },
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
      }
      StatusPill(
          text = config.location.coordinateSystem.label,
          color = MiuixTheme.colorScheme.primary,
      )
      Spacer(Modifier.width(8.dp))
      Box(
          modifier =
              Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).clickable {
                val sources = com.locationinfo.app.core.model.MapTileSource.entries
                val index = sources.indexOf(config.map.tileSource)
                val next = sources[(index + 1) % sources.size]
                AppStore.update { it.copy(map = it.map.copy(tileSource = next)) }
                AppLog.add("Map", "图层切换为 ${next.label}")
              },
          contentAlignment = Alignment.Center,
      ) {
        AppIcon(R.drawable.ic_map, "切换图层")
      }
      Spacer(Modifier.width(4.dp))
      Box(
          modifier =
              Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).clickable { onOpenSettings() },
          contentAlignment = Alignment.Center,
      ) {
        AppIcon(R.drawable.ic_settings, "设置")
      }
    }

    // ---------------- bottom control card ----------------
    Column(
        modifier =
            Modifier.align(Alignment.BottomCenter)
                // 悬浮玻璃导航栏盖在页面之上，控制卡整体上移让出它的高度
                .safeAreaHorizontal()
                .padding(bottom = LocalBottomBarInset.current)
                // 键盘弹出时控制卡整体抬起，别把参数输入框压在 IME 下面
                .imePadding()
                .padding(12.dp)
                .fillMaxWidth()
                .floatingSurface(22.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          // 主标题放地点（更好读），坐标退成副标题
          Text(
              text = address.ifBlank { "当前位置" },
              fontSize = MiuixTheme.textStyles.main.fontSize,
              fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
              maxLines = 2,
          )
          Text(
              text = selected.format(),
              fontSize = MiuixTheme.textStyles.footnote2.fontSize,
              maxLines = 1,
              color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          )
        }
        Column(horizontalAlignment = Alignment.End) {
          Text(
              text = "±${"%.0f".format(config.location.accuracy)} m",
              fontSize = MiuixTheme.textStyles.footnote1.fontSize,
          )
          Text(
              text = "海拔 ${"%.0f".format(config.location.altitude)} m",
              fontSize = MiuixTheme.textStyles.footnote2.fontSize,
              color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          )
        }
      }

      Spacer(Modifier.height(14.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        QuickAction(R.drawable.ic_search, "搜索", Modifier.weight(1f)) { showSearch = true }
        QuickAction(R.drawable.ic_star, "收藏夹", Modifier.weight(1f)) { showFavorites = true }
        QuickAction(R.drawable.ic_location, "我的位置", Modifier.weight(1f)) {
          // 之前的实现只读 lastKnownLocation：室内没定位记录时点了完全没反应。
          // 现在依次尝试 GPS / 网络 / 被动 的 lastKnown，再退化到一次实时定位请求。
          queryRealLocation(
              context = context,
              onResult = { point, source ->
                // 只看不写：真实位置只用来移动相机，不改模拟坐标。
                // （之前这里会把真实坐标写回 config.location，等于把模拟点改成真实位置，
                //   注入出去的就是真坐标，看起来就是「模拟没生效」。）
                moveCamera(point, 17, true)
                AppLog.add("Map", "我的位置：${point.format()}（$source）")
              },
              onFail = {
                AppLog.add("Map", "无法获取当前位置：请确认已授予定位权限并打开 GPS")
                messenger.show("无法获取当前位置：请确认定位权限与 GPS 已打开")
              },
          )
        }
      }

      if (showParams) {
        Spacer(Modifier.height(12.dp))
        Column(Modifier.verticalScroll(rememberScrollState())) {
          LabeledField(
              label = "纬度",
              value = config.location.latitude.toString(),
              keyboardType = KeyboardType.Decimal,
              onValueChange = { raw ->
                raw.toDoubleOrNull()?.let { value ->
                  AppStore.update { it.copy(location = it.location.copy(latitude = value)) }
                }
              },
          )
          LabeledField(
              label = "经度",
              value = config.location.longitude.toString(),
              keyboardType = KeyboardType.Decimal,
              onValueChange = { raw ->
                raw.toDoubleOrNull()?.let { value ->
                  AppStore.update { it.copy(location = it.location.copy(longitude = value)) }
                }
              },
          )
          LabeledField(
              label = "精度 (米)",
              value = config.location.accuracy.toString(),
              keyboardType = KeyboardType.Decimal,
              onValueChange = { raw ->
                raw.toFloatOrNull()?.let { value ->
                  AppStore.update { it.copy(location = it.location.copy(accuracy = value)) }
                }
              },
          )
          LabeledField(
              label = "海拔 (米)",
              value = config.location.altitude.toString(),
              keyboardType = KeyboardType.Decimal,
              onValueChange = { raw ->
                raw.toDoubleOrNull()?.let { value ->
                  AppStore.update { it.copy(location = it.location.copy(altitude = value)) }
                }
              },
          )
          DividerRow()
          GlassDropdownPreference(
              backdrop = LocalGlassBackdrop.current,
              items = CoordSysOption.entries.map { it.label },
              selectedIndex =
                  CoordSysOption.entries.indexOf(config.location.coordinateSystem).coerceAtLeast(0),
              title = "坐标系",
              onSelectedIndexChange = { index ->
                AppStore.update {
                  it.copy(
                      location = it.location.copy(coordinateSystem = CoordSysOption.entries[index])
                  )
                }
              },
          )
          Spacer(Modifier.height(10.dp))
          SwitchPreference(
              title = "随机偏移",
              summary = "在设定范围内随机抖动，模拟真实 GPS 噪声",
              checked = config.location.randomOffset,
              onCheckedChange = { checked ->
                AppStore.update {
                  it.copy(
                      location =
                          it.location.copy(
                              randomOffset = checked,
                              randomOffsetMeters =
                                  if (checked && it.location.randomOffsetMeters <= 0.0) 2.0
                                  else it.location.randomOffsetMeters,
                          )
                  )
                }
              },
          )
          if (config.location.randomOffset) {
            LabeledField(
                label = "偏移半径 (米)",
                value = config.location.randomOffsetMeters.toString(),
                keyboardType = KeyboardType.Decimal,
                onValueChange = { raw ->
                  raw.toDoubleOrNull()?.let { value ->
                    AppStore.update {
                      it.copy(location = it.location.copy(randomOffsetMeters = value))
                    }
                  }
                },
            )
          }
          // 海拔也支持随机抖动：hook 侧一直有读这个字段（ModuleState 里），但之前没有入口
          SwitchPreference(
              title = "海拔随机抖动",
              summary = "按 ±3 米幅度抖动海拔，避免高度恒定",
              checked = config.location.altitudeRandom,
              onCheckedChange = { checked ->
                AppStore.update { it.copy(location = it.location.copy(altitudeRandom = checked)) }
              },
          )
        }
      }

      Spacer(Modifier.height(14.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!playing) {
          PrimaryButton(
              text = "开始模拟",
              modifier = Modifier.weight(1f),
              onClick = {
                AppStore.update { it.copy(simulationEnabled = true, playing = true) }
                SimulationService.start(context)
                AppLog.add("Map", "开始模拟 ${selected.format()}")
              },
          )
        } else {
          SecondaryButton(
              text = "停止模拟",
              modifier = Modifier.weight(1f),
              onClick = {
                SimulationService.stop(context)
                AppStore.update { it.copy(simulationEnabled = false, playing = false) }
                AppLog.add("Map", "停止模拟")
              },
          )
          SecondaryButton(
              text = "重新定位",
              modifier = Modifier.weight(1f),
              onClick = {
                AppStore.update {
                  it.copy(
                      location =
                          it.location.copy(
                              latitude = selected.latitude,
                              longitude = selected.longitude,
                          )
                  )
                }
                SimulationService.start(context)
              },
          )
        }
      }
      Spacer(Modifier.height(10.dp))
      Text(
          text = "图层：${config.map.tileSource.label} · 搜索：${config.map.provider.label}",
          fontSize = MiuixTheme.textStyles.footnote2.fontSize,
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
      )

      Spacer(Modifier.height(12.dp))
      Row(
          modifier =
              Modifier.fillMaxWidth()
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { showQuick = !showQuick }
                  .padding(vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
            "快捷设置",
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text =
                listOfNotNull(
                        "基站".takeIf { config.cellular.enabled },
                        "Wi-Fi".takeIf { config.wifi.enabled },
                        "蓝牙".takeIf { config.ble.enabled },
                        "NFC".takeIf { config.nfc.enabled },
                    )
                    .joinToString(" · ")
                    .ifBlank { "全部关闭" },
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        AppIcon(
            R.drawable.ic_chevron_right,
            "展开",
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
      }
      if (showQuick) {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            items = RunMode.entries.map { it.label },
            selectedIndex = RunMode.entries.indexOf(config.mode).coerceAtLeast(0),
            title = "运行模式",
            onSelectedIndexChange = { index -> AppStore.setMode(RunMode.entries[index]) },
        )
        SwitchPreference(
            title = "基站模拟",
            summary = "合成服务小区与邻区",
            checked = config.cellular.enabled,
            onCheckedChange = { on ->
              AppStore.update { it.copy(cellular = it.cellular.copy(enabled = on)) }
            },
        )
        SwitchPreference(
            title = "Wi-Fi 模拟",
            summary = "扫描结果与连接信息",
            checked = config.wifi.enabled,
            onCheckedChange = { on ->
              AppStore.update { it.copy(wifi = it.wifi.copy(enabled = on)) }
            },
        )
        SwitchPreference(
            title = "蓝牙模拟",
            summary = "已配对设备与 BLE 广播",
            checked = config.ble.enabled,
            onCheckedChange = { on ->
              AppStore.update { it.copy(ble = it.ble.copy(enabled = on)) }
            },
        )
        SwitchPreference(
            title = "NFC 模拟",
            summary = "Reader Mode 标签注入",
            checked = config.nfc.enabled,
            onCheckedChange = { on ->
              AppStore.update { it.copy(nfc = it.nfc.copy(enabled = on)) }
            },
        )
      }

      if (config.mode == RunMode.MOCK_PROVIDER) {
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Mock Provider 模式需要在开发者选项中将本应用设为模拟位置信息应用，位置会被系统标记为模拟。",
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
      }
    }
  }

  if (showFavorites) {
    FavoritesDialog(
        favorites = config.favorites,
        current = selected,
        onAddCurrent = {
          val favorite =
              com.locationinfo.app.core.model.FavoriteLocation(
                  id = AppStore.newId(),
                  name = "收藏 ${config.favorites.size + 1}",
                  latitude = selected.latitude,
                  longitude = selected.longitude,
              )
          AppStore.update { it.copy(favorites = it.favorites + favorite) }
          AppLog.add("Map", "已收藏 ${selected.format()}")
        },
        onJump = { favorite ->
          showFavorites = false
          val point = GeoPoint(favorite.latitude, favorite.longitude)
          selected = point
          moveCamera(point, 16, true)
          AppStore.update {
            it.copy(
                location = it.location.copy(latitude = point.latitude, longitude = point.longitude)
            )
          }
        },
        onRename = { favorite, name ->
          AppStore.update { cfg ->
            cfg.copy(
                favorites =
                    cfg.favorites.map { if (it.id == favorite.id) it.copy(name = name) else it }
            )
          }
        },
        onDelete = { favorite ->
          AppStore.update { cfg -> cfg.copy(favorites = cfg.favorites - favorite) }
        },
        onDismiss = { showFavorites = false },
    )
  }

  if (showSearch) {
    // 搜索逻辑抽出来，输入框搜索和「常用地标」快捷键共用同一条链路
    fun runSearch(text: String) {
      if (text.isBlank() || searching) return
      scope.launch {
        searching = true
        searchHint = ""
        results = MapGeocoder.search(AppStore.config.value.map, text)
        searching = false
        if (results.isEmpty()) {
          searchHint = "没有找到结果。检查「地图服务」里的 Key 与网络；" + "国内网络访问不了 OSM 时会自动改走 Photon。"
        }
      }
    }
    SearchDialog(
        query = query,
        onQueryChange = { query = it },
        results = results,
        searching = searching,
        hint =
            searchHint.ifBlank {
              "搜索通道：${config.map.provider.label} · ${if (config.map.isReady()) "已就绪" else "缺少 Key"}"
            },
        onSearch = { runSearch(query) },
        onQuickSearch = { place ->
          query = place
          runSearch(place)
        },
        onPick = { place ->
          showSearch = false
          selected = place.point
          moveCamera(place.point, 16, true)
          address = place.address
          AppStore.update {
            it.copy(
                location =
                    it.location.copy(
                        latitude = place.point.latitude,
                        longitude = place.point.longitude,
                    )
            )
          }
        },
        onDismiss = { showSearch = false },
    )
  }
}
