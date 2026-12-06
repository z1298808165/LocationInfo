package com.locationinfo.app.ui.screens.route

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.geo.format
import com.locationinfo.app.core.model.RouteMode
import com.locationinfo.app.core.model.RoutePlan
import com.locationinfo.app.core.model.Waypoint
import com.locationinfo.app.core.route.RouteEngine
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.JoystickInput
import com.locationinfo.app.data.RemoteBridge
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.SectionTitle
import com.locationinfo.app.ui.components.StatusPill
import com.locationinfo.app.ui.components.floatingSurface
import com.locationinfo.app.ui.components.safeAreaHorizontal
import com.locationinfo.app.ui.components.safeAreaTopBar
import com.locationinfo.app.ui.map.MapCamera
import com.locationinfo.app.ui.map.MapMarker
import com.locationinfo.app.ui.map.MapView
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 路径 / 路线模拟页面。
 *
 * 结构：全屏 [MapView] + 顶部悬浮信息条 + 底部悬浮控制卡片。 所有状态来自 [AppStore.config] 与 [AppLog.tick]（服务每秒发布一次）， 写入统一走
 * `AppStore.update { }`，运行控制统一走 `SimulationService`。
 */
@Composable
fun RouteScreen(onBack: () -> Unit) {
  val context = LocalContext.current
  val config by AppStore.config.collectAsState()
  val tick by AppLog.tick.collectAsState()
  val bridge by RemoteBridge.status.collectAsState()

  val plan = config.routePlan
  val playing = config.playing
  val mode = plan.mode
  val connected = bridge == RemoteBridge.Status.CONNECTED

  // 当前模拟位置：服务发布过 tick 就用它的 fix（WGS-84），否则回落到用户设定的坐标
  val livePoint = if (tick.timestamp > 0L) tick.fix.point() else config.location.point()

  val totalMeters = remember(plan.points) { RouteEngine.totalMeters(plan.points) }
  // 已规划路径：按 8 m 采样成折线交给地图绘制
  val previewPath =
      remember(plan.points) {
        if (plan.points.size >= 2) RouteEngine.preview(plan, 8.0) else emptyList()
      }
  val waypointPoints = remember(plan.points) { plan.points.map { it.point() } }
  val markers =
      remember(livePoint) {
        listOf(
            MapMarker(
                id = "current",
                point = livePoint,
                color = "#e8453c",
                label = "当前模拟位置",
                draggable = false,
                kind = "dot",
            )
        )
      }

  var camera by remember { mutableStateOf(MapCamera(livePoint, 16, animate = false)) }
  var paused by remember { mutableStateOf(false) }
  var elapsedMs by remember { mutableStateOf(0L) }
  // 横屏（可用高度小）时默认收起面板：展开的面板本身就有 700+ px 高，会把顶部「返回 / 回到当前位置」整块盖住。
  val compactHeight = LocalConfiguration.current.screenHeightDp < 600
  var panelExpanded by remember { mutableStateOf(!compactHeight) }
  var tab by remember { mutableStateOf(0) }
  var showRunway by remember { mutableStateOf(false) }

  // ---- 本地计时：从按下「开始」起累计，服务内部暂停（路线跑完）时不再增加 ----
  val routePaused by rememberUpdatedState(tick.route.paused)
  LaunchedEffect(playing) {
    if (!playing) return@LaunchedEffect
    var last = SystemClock.elapsedRealtime()
    while (true) {
      delay(250L)
      val now = SystemClock.elapsedRealtime()
      if (!routePaused) elapsedMs += now - last
      last = now
    }
  }

  // 摇杆模式下自动收起面板，避免悬浮卡片挡住地图左下角的摇杆
  LaunchedEffect(mode, playing) { if (mode == RouteMode.JOYSTICK && playing) panelExpanded = false }

  val canStart =
      when (mode) {
        RouteMode.AUTO -> plan.points.size >= 2
        RouteMode.JOYSTICK,
        RouteMode.FOLLOW -> true
      }

  // Leaflet 在一次长按结束后还会补发一次 click，用时间戳互斥，避免一次长按加两个路点
  val lastLongPressAt = remember { longArrayOf(0L) }

  val onStart: () -> Unit = {
    paused = false
    elapsedMs = 0L
    startSimulation(context, plan.mode)
  }
  val onPause: () -> Unit = {
    paused = true
    pauseSimulation(context)
  }
  val onResume: () -> Unit = {
    paused = false
    resumeSimulation(context)
  }
  val onStop: () -> Unit = {
    paused = false
    elapsedMs = 0L
    stopSimulation(context)
  }

  Box(Modifier.fillMaxSize()) {
    MapView(
        modifier = Modifier.fillMaxSize(),
        camera = camera,
        tileSource = config.map.tileSource.jsName,
        amapAppKey = config.map.amapAppKey,
        markers = markers,
        path = previewPath,
        waypoints = waypointPoints,
        activeWaypoint =
            if (tick.route.mode == RouteMode.AUTO && tick.route.totalMeters > 0.0) {
              tick.route.segmentIndex
            } else {
              -1
            },
        accuracyMeters = if (playing) tick.fix.accuracy else config.location.accuracy,
        joystickVisible = mode == RouteMode.JOYSTICK && playing,
        onMapClick = { point ->
          if (SystemClock.elapsedRealtime() - lastLongPressAt[0] > 600L) addWaypoint(point)
        },
        onMapLongClick = { point ->
          lastLongPressAt[0] = SystemClock.elapsedRealtime()
          insertWaypointAtStart(point)
        },
        onMarkerClick = { id ->
          // 点序号路点：展开底部「路点」页签
          if (id.startsWith("wp:")) {
            tab = 1
            panelExpanded = true
          }
        },
        onJoystick = { bearing, speed ->
          // 摇杆输入写进 AppStore，服务每个 tick 读取 AppStore.joystick
          AppStore.setJoystick(JoystickInput(true, bearing, speed))
        },
    )

    RouteTopOverlay(
        modifier = Modifier.align(Alignment.TopCenter),
        subtitle =
            buildString {
              append("${plan.points.size} 个路点 · ${formatDistance(totalMeters)}")
              if (plan.loop) append(" · 循环")
            },
        modeLabel = mode.label,
        connected = connected,
        onBack = onBack,
        onLocate = { camera = MapCamera(livePoint, 17, animate = true) },
    )

    RouteBottomPanel(
        // 悬浮玻璃导航栏盖在页面之上，底部面板整体上移让出它的高度
        modifier =
            Modifier.align(Alignment.BottomCenter)
                .padding(bottom = com.locationinfo.app.ui.components.LocalBottomBarInset.current),
        plan = plan,
        saved = config.savedRoutes,
        playing = playing,
        paused = paused,
        routePaused = tick.route.paused,
        progressMeters = tick.route.distanceMeters,
        progressTotal = if (tick.route.totalMeters > 0.0) tick.route.totalMeters else totalMeters,
        speedMps =
            if (tick.route.speedMps > 0.0) tick.route.speedMps else tick.fix.speed.toDouble(),
        elapsedMs = elapsedMs,
        activeWaypoint =
            if (tick.route.mode == RouteMode.AUTO && tick.route.totalMeters > 0.0) {
              tick.route.segmentIndex
            } else {
              -1
            },
        canStart = canStart,
        connected = connected,
        expanded = panelExpanded,
        tab = tab,
        showRunway = showRunway,
        runwayCentre = livePoint,
        onExpandedChange = { panelExpanded = it },
        onTabChange = { tab = it },
        onShowRunwayChange = { showRunway = it },
        onStart = onStart,
        onPause = onPause,
        onResume = onResume,
        onStop = onStop,
        onStartFollow = {
          paused = false
          elapsedMs = 0L
          startSimulation(context, RouteMode.FOLLOW)
        },
        onRunwayGenerated = { centre -> camera = MapCamera(centre, 15, animate = true) },
        onRouteLoaded = { route ->
          val first = route.points.firstOrNull()?.point()
          if (first != null) camera = MapCamera(first, 16, animate = true)
          panelExpanded = false
        },
    )
  }
}

// ---------------------------------------------------------------------------
// 顶部悬浮信息条
// ---------------------------------------------------------------------------

@Composable
private fun RouteTopOverlay(
    modifier: Modifier = Modifier,
    subtitle: String,
    modeLabel: String,
    connected: Boolean,
    onBack: () -> Unit,
    onLocate: () -> Unit,
) {
  Column(
      modifier =
          modifier.fillMaxWidth().safeAreaTopBar().padding(horizontal = 16.dp, vertical = 8.dp)
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      RoundIconButton(icon = R.drawable.ic_back, description = "返回", onClick = onBack)
      Spacer(Modifier.width(8.dp))
      Column(
          modifier =
              Modifier.weight(1f)
                  .floatingSurface(12.dp)
                  .padding(horizontal = 16.dp, vertical = 6.dp)
      ) {
        Text(
            text = "路径模拟",
            fontSize = MiuixTheme.textStyles.body2.fontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            text = subtitle,
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
            maxLines = 1,
        )
      }
      Spacer(Modifier.width(8.dp))
      RoundIconButton(icon = R.drawable.ic_location, description = "回到当前位置", onClick = onLocate)
      Spacer(Modifier.width(6.dp))
      Box(modifier = Modifier.floatingSurface(50.dp)) {
        StatusPill(text = modeLabel, color = MiuixTheme.colorScheme.primary)
      }
    }
    if (!connected) {
      Spacer(Modifier.height(10.dp))
      // 未连接 LSPosed：明确告诉用户模拟只在本机生效
      Box(
          modifier =
              Modifier.fillMaxWidth()
                  .floatingSurface(12.dp)
                  .padding(horizontal = 10.dp, vertical = 7.dp)
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          AppIcon(
              icon = R.drawable.ic_info,
              contentDescription = null,
              tint = MiuixTheme.colorScheme.error,
              modifier = Modifier.size(14.dp),
          )
          Spacer(Modifier.width(6.dp))
          Text(
              text = "模块未激活，模拟仅在本机生效",
              fontSize = MiuixTheme.textStyles.footnote2.fontSize,
              color = MiuixTheme.colorScheme.error,
              maxLines = 1,
          )
        }
      }
    }
  }
}

@Composable
private fun RoundIconButton(@DrawableRes icon: Int, description: String, onClick: () -> Unit) {
  // 官方玻璃按钮：地图页没有 backdrop 时用它自己的回退材质（阴影 + 描边 + 填充），
  // 和顶栏按钮同一套，不用再手写圆形底。
  GlassIconButton(onClick = onClick, size = 38.dp) {
    AppIcon(
        icon = icon,
        contentDescription = description,
        tint = MiuixTheme.colorScheme.onSurface,
        modifier = Modifier.size(18.dp),
    )
  }
}

// ---------------------------------------------------------------------------
// 底部悬浮控制卡片
// ---------------------------------------------------------------------------

@Composable
private fun RouteBottomPanel(
    modifier: Modifier = Modifier,
    plan: RoutePlan,
    saved: List<RoutePlan>,
    playing: Boolean,
    paused: Boolean,
    routePaused: Boolean,
    progressMeters: Double,
    progressTotal: Double,
    speedMps: Double,
    elapsedMs: Long,
    activeWaypoint: Int,
    canStart: Boolean,
    connected: Boolean,
    expanded: Boolean,
    tab: Int,
    showRunway: Boolean,
    runwayCentre: GeoPoint,
    onExpandedChange: (Boolean) -> Unit,
    onTabChange: (Int) -> Unit,
    onShowRunwayChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onStartFollow: () -> Unit,
    onRunwayGenerated: (GeoPoint) -> Unit,
    onRouteLoaded: (RoutePlan) -> Unit,
) {
  val colors = MiuixTheme.colorScheme
  val running = playing || paused
  val fraction =
      if (progressTotal > 0.0) {
        (progressMeters / progressTotal).toFloat().coerceIn(0f, 1f)
      } else {
        0f
      }
  val elapsedSeconds = elapsedMs / 1000.0
  val distanceText =
      if (progressTotal > 0.0) {
        "${formatDistance(progressMeters)} / ${formatDistance(progressTotal)}"
      } else {
        "未规划路径"
      }
  val statusText =
      when {
        !canStart -> "自动路径至少需要 2 个路点（点击地图添加）"
        playing && routePaused -> "路线已完成 · 点「继续」可重新开始"
        playing ->
            "${formatSpeed(speedMps)} · ${formatKmh(speedMps)} · ${formatClock(elapsedSeconds)}"
        paused -> "已暂停 · ${formatClock(elapsedSeconds)}"
        else ->
            "${formatSpeed(plan.speedMps)} · 预计 ${formatClock(RouteEngine.estimatedSeconds(plan))}"
      }
  val panelScroll = rememberScrollState()

  Card(
      modifier =
          modifier
              .fillMaxWidth()
              // 注意：AppRoot 的底部导航栏已经处理了导航栏 inset，这里不要再加 navigationBarsPadding
              .safeAreaHorizontal()
              // 键盘弹出时面板整体抬起（官方要求：输入框不能被 IME 盖住）
              .imePadding()
              .padding(horizontal = 10.dp)
              .padding(bottom = 8.dp),
      cornerRadius = 22.dp,
      insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
      // onClick = null 显式选择「不处理输入」的 Card 重载，避免与可点击重载产生歧义
      onClick = null,
  ) {
    // ---- 第一行：播放控制 + 里程 + 展开 ----
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      val playEnabled = canStart || running
      Box(
          modifier =
              Modifier.size(40.dp)
                  .clip(CircleShape)
                  .background(if (playEnabled) colors.primary else colors.secondaryContainerVariant)
                  .clickable(enabled = playEnabled) {
                    when {
                      playing -> onPause()
                      paused -> onResume()
                      else -> onStart()
                    }
                  },
          contentAlignment = Alignment.Center,
      ) {
        AppIcon(
            icon = if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            contentDescription =
                when {
                  playing -> "暂停"
                  paused -> "继续"
                  else -> "开始"
                },
            tint = if (playEnabled) colors.onPrimary else colors.onSurfaceVariantSummary,
            modifier = Modifier.size(20.dp),
        )
      }
      if (running) {
        Spacer(Modifier.width(8.dp))
        Box(
            modifier =
                Modifier.size(36.dp)
                    .clip(CircleShape)
                    .background(colors.secondaryContainerVariant)
                    .clickable { onStop() },
            contentAlignment = Alignment.Center,
        ) {
          AppIcon(
              icon = R.drawable.ic_stop,
              contentDescription = "停止",
              tint = colors.onBackgroundVariant,
              modifier = Modifier.size(16.dp),
          )
        }
      }
      Spacer(Modifier.width(10.dp))
      Column(Modifier.weight(1f)) {
        Text(
            text = distanceText,
            fontSize = MiuixTheme.textStyles.footnote1.fontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            text = statusText,
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = if (!canStart) colors.error else colors.onSurfaceVariantSummary,
            maxLines = 2,
        )
      }
      Box(
          modifier =
              Modifier.size(30.dp).clip(CircleShape).clickable { onExpandedChange(!expanded) },
          contentAlignment = Alignment.Center,
      ) {
        AppIcon(
            icon = R.drawable.ic_chevron_right,
            contentDescription = if (expanded) "收起" else "展开",
            tint = colors.onBackgroundVariant,
            modifier = Modifier.size(18.dp).graphicsLayer(rotationZ = if (expanded) 90f else -90f),
        )
      }
    }

    Spacer(Modifier.height(12.dp))
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier.fillMaxWidth(),
        height = 5.dp,
    )

    if (expanded) {
      Spacer(Modifier.height(10.dp))
      TabRowWithContour(
          tabs = listOf("控制", "路点", "收藏"),
          selectedTabIndex = tab,
          onTabSelected = { index -> onTabChange(index) },
          modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
      )
      Spacer(Modifier.height(4.dp))
      Column(
          modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(panelScroll)
      ) {
        when (tab) {
          1 -> WaypointSection(plan = plan, activeWaypoint = activeWaypoint)
          2 -> SavedRoutesSection(currentPlan = plan, saved = saved, onLoaded = onRouteLoaded)
          else ->
              Column(Modifier.fillMaxWidth()) {
                RouteControlSection(
                    plan = plan,
                    playing = playing,
                    paused = paused,
                    canStart = canStart,
                    onStart = onStart,
                    onPause = onPause,
                    onResume = onResume,
                    onStop = onStop,
                    onStartFollow = onStartFollow,
                )
                SectionTitle("工具")
                ArrowPreference(
                    title = "跑道生成器",
                    summary = if (showRunway) "点击收起" else "一键生成田径场式环形跑道",
                    onClick = { onShowRunwayChange(!showRunway) },
                )
                if (showRunway) {
                  RunwaySection(centre = runwayCentre, onGenerated = onRunwayGenerated)
                }
                if (!connected) {
                  Text(
                      text = "提示：LSPosed 服务未连接，模拟结果只在本机可见。",
                      fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                      color = colors.error,
                      modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
                  )
                } else {
                  Spacer(Modifier.height(12.dp))
                }
              }
        }
      }
    }
  }
}

// ---------------------------------------------------------------------------
// 地图交互 -> 路点
// ---------------------------------------------------------------------------

/** 单击地图：把新路点追加到末尾。 */
private fun addWaypoint(point: GeoPoint) {
  AppStore.update { config ->
    val plan = config.routePlan
    val waypoint =
        Waypoint(
            latitude = point.latitude,
            longitude = point.longitude,
            name = "路点 ${plan.points.size + 1}",
            dwellSeconds = 0.0,
        )
    config.copy(routePlan = plan.copy(points = plan.points + waypoint))
  }
  AppLog.add("Route", "追加路点 ${point.format(5)}")
}

/** 长按地图：把该点插到点表最前面（简化版「设为起点 / 终点 / 插入」菜单）。 同时把 startIndex 归零，让新插入的点成为起点。 */
private fun insertWaypointAtStart(point: GeoPoint) {
  AppStore.update { config ->
    val plan = config.routePlan
    val waypoint =
        Waypoint(
            latitude = point.latitude,
            longitude = point.longitude,
            name = "起点",
            dwellSeconds = 0.0,
        )
    config.copy(routePlan = plan.copy(points = listOf(waypoint) + plan.points, startIndex = 0))
  }
  AppLog.add("Route", "长按插入起点 ${point.format(5)}")
}
