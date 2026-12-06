package com.locationinfo.app.ui.screens.route

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.geo.format
import com.locationinfo.app.core.model.RouteMode
import com.locationinfo.app.core.model.RoutePlan
import com.locationinfo.app.core.model.Waypoint
import com.locationinfo.app.core.route.RouteEngine
import com.locationinfo.app.core.route.RunwayGenerator
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.JoystickInput
import com.locationinfo.app.service.SimulationService
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.DividerRow
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.InlineTextField
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.SectionTitle
import com.locationinfo.app.ui.components.StatusPill
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

// ---------------------------------------------------------------------------
// 通用格式化（两个文件共用）
// ---------------------------------------------------------------------------

/** 距离：不足 1 km 显示米，超过显示公里。 */
internal fun formatDistance(meters: Double): String =
    if (meters >= 1000.0) "%.2f km".format(meters / 1000.0) else "%.0f m".format(meters)

/** 秒数 -> mm:ss / h:mm:ss。 */
internal fun formatClock(seconds: Double): String {
  val total = seconds.coerceAtLeast(0.0).toLong()
  val h = total / 3600
  val m = (total % 3600) / 60
  val s = total % 60
  return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 配速 min/km，例如 1.4 m/s ≈ 11'54"/km。 */
internal fun formatPace(speedMps: Double): String {
  if (speedMps <= 0.05) return "--'--\""
  val secondsPerKm = 1000.0 / speedMps
  val minutes = (secondsPerKm / 60.0).toInt()
  val seconds = (secondsPerKm % 60.0).toInt()
  return "%d'%02d\"".format(minutes, seconds)
}

internal fun formatSpeed(speedMps: Double): String = "%.1f m/s".format(speedMps)

internal fun formatKmh(speedMps: Double): String = "%.1f km/h".format(speedMps * 3.6)

// ---------------------------------------------------------------------------
// 模型扩展：起点归一化 / 路点编辑
// ---------------------------------------------------------------------------

/**
 * 把 [RoutePlan.startIndex] 归一化成「点表顺序」。
 *
 * 为什么需要：`SimulationService` 创建 [RouteEngine] 时固定 `startDistanceMeters = 0`，没有调用
 * `RouteEngine.seekToWaypoint(plan.startIndex)`，所以 `startIndex` 单纯放在配置里不会生效。 这里在开始模拟 /
 * 载入收藏时把点表重排，让目标路点物理上排在第一位：
 * - 环线（loop）：旋转点表，起点之后的点绕回尾部，闭环形状保持不变；
 * - 直线：丢弃起点之前的路点（从该点往后走）。 归一化后 startIndex 归零，服务即可从正确的路点出发。
 */
internal fun RoutePlan.normalizedStart(): RoutePlan {
  val index = startIndex.coerceIn(0, maxOf(0, points.size - 1))
  if (index <= 0) return if (startIndex == 0) this else copy(startIndex = 0)
  val reordered = if (loop) points.drop(index) + points.take(index) else points.drop(index)
  return copy(points = reordered, startIndex = 0)
}

/** 修改配置里的 routePlan（UI 唯一的写入口）。 */
private fun editPlan(transform: (RoutePlan) -> RoutePlan) {
  AppStore.update { config -> config.copy(routePlan = transform(config.routePlan)) }
}

/**
 * 切换模拟模式。
 *
 * 同时写 `routePlan.mode`（UI 数据）与 `route.mode`（服务端实际读取的运行时字段）， 否则 `SimulationService.tick()` 仍然按旧模式推进。
 */
internal fun switchMode(mode: RouteMode) {
  AppStore.update { config ->
    config.copy(
        route = config.route.copy(mode = mode),
        routePlan = config.routePlan.copy(mode = mode),
    )
  }
  if (mode != RouteMode.JOYSTICK) {
    // 离开摇杆模式后把输入复位，避免服务继续按上一次的摇杆方向移动
    AppStore.setJoystick(JoystickInput())
  }
  AppLog.add("Route", "模拟模式切换为 ${mode.label}")
}

/** 开始模拟：同步 playing 状态 + 启动前台服务。 */
internal fun startSimulation(context: Context, mode: RouteMode) {
  runCatching {
        AppStore.update { config ->
          // AUTO 模式下先把 startIndex 归一化，服务端才能从指定路点出发
          val plan =
              if (mode == RouteMode.AUTO) config.routePlan.normalizedStart() else config.routePlan
          config.copy(
              playing = true,
              route = config.route.copy(mode = mode, playing = true, paused = false),
              routePlan = plan.copy(mode = mode),
          )
        }
        SimulationService.start(context)
        AppLog.add("Route", "开始模拟（${mode.label}）")
      }
      .onFailure { AppLog.add("Route", "启动模拟失败：${it.javaClass.simpleName}") }
}

internal fun pauseSimulation(context: Context) {
  runCatching {
        SimulationService.pause(context)
        // 暂停时保持 playing=true：Hook 继续输出"冻结"的模拟位置，而不是回落到真实定位。
        AppStore.update { it.copy(route = it.route.copy(paused = true)) }
        AppLog.add("Route", "已暂停")
      }
      .onFailure { AppLog.add("Route", "暂停失败：${it.javaClass.simpleName}") }
}

internal fun resumeSimulation(context: Context) {
  runCatching {
        SimulationService.resume(context)
        AppStore.setPlaying(true)
        AppStore.update { it.copy(route = it.route.copy(paused = false)) }
        AppLog.add("Route", "已继续")
      }
      .onFailure { AppLog.add("Route", "继续失败：${it.javaClass.simpleName}") }
}

internal fun stopSimulation(context: Context) {
  runCatching {
        SimulationService.stop(context)
        AppStore.setPlaying(false)
        AppStore.setJoystick(JoystickInput())
        AppLog.add("Route", "已停止")
      }
      .onFailure { AppLog.add("Route", "停止失败：${it.javaClass.simpleName}") }
}

// ---------------------------------------------------------------------------
// 控制页签：速度 / 模式 / 行为开关 / 路线信息
// ---------------------------------------------------------------------------

@Composable
internal fun RouteControlSection(
    plan: RoutePlan,
    playing: Boolean,
    paused: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onStartFollow: () -> Unit,
) {
  val totalMeters = remember(plan.points) { RouteEngine.totalMeters(plan.points) }
  val estimated = remember(plan) { RouteEngine.estimatedSeconds(plan) }
  val primary = MiuixTheme.colorScheme.primary
  val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary

  Column(Modifier.fillMaxWidth()) {
    // -------- 运行控制（开始 / 暂停 / 继续 / 停止） --------
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      SecondaryButton(
          text = "开始",
          onClick = onStart,
          modifier = Modifier.weight(1f),
          enabled = canStart && !playing && !paused,
      )
      SecondaryButton(
          text = "暂停",
          onClick = onPause,
          modifier = Modifier.weight(1f),
          enabled = playing,
      )
      SecondaryButton(
          text = "继续",
          onClick = onResume,
          modifier = Modifier.weight(1f),
          enabled = paused,
      )
      SecondaryButton(
          text = "停止",
          onClick = onStop,
          modifier = Modifier.weight(1f),
          enabled = playing || paused,
      )
    }

    // -------- 速度 --------
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(
          "速度",
          fontSize = MiuixTheme.textStyles.footnote1.fontSize,
          fontWeight = FontWeight.SemiBold,
      )
      Spacer(Modifier.weight(1f))
      Text(
          text = formatSpeed(plan.speedMps),
          fontSize = MiuixTheme.textStyles.footnote1.fontSize,
          fontWeight = FontWeight.SemiBold,
          color = primary,
      )
    }
    Text(
        text = "${formatKmh(plan.speedMps)} · 配速 ${formatPace(plan.speedMps)}/km",
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = summary,
        modifier = Modifier.padding(start = 1.dp, top = 1.dp),
    )
    var pendingSpeed by remember { mutableStateOf(plan.speedMps) }
    Slider(
        value = plan.speedMps.toFloat().coerceIn(0.3f, 12f),
        onValueChange = { value ->
          pendingSpeed = value.toDouble()
          // 拖动过程中只改内存：避免每一帧都写 SharedPreferences + remote prefs
          AppStore.preview { config ->
            config.copy(routePlan = config.routePlan.copy(speedMps = value.toDouble()))
          }
        },
        onValueChangeFinished = {
          // 松手时一次性落盘 / 发布，服务端下一 tick 就能读到
          AppStore.update { config ->
            config.copy(routePlan = config.routePlan.copy(speedMps = pendingSpeed))
          }
        },
        valueRange = 0.3f..12f,
        modifier = Modifier.fillMaxWidth(),
    )

    // -------- 模式 --------
    GlassDropdownPreference(
        backdrop = LocalGlassBackdrop.current,
        items = RouteMode.entries.map { it.label },
        selectedIndex = plan.mode.ordinal.coerceAtLeast(0),
        title = "模拟模式",
        onSelectedIndexChange = { index -> switchMode(RouteMode.entries[index]) },
    )
    Text(
        text = modeHint(plan.mode),
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = summary,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp, end = 4.dp),
    )
    if (plan.mode == RouteMode.FOLLOW) {
      Spacer(Modifier.height(12.dp))
      PrimaryButton(
          text = if (playing) "跟随中…" else "以当前位置为起点开始跟随",
          onClick = onStartFollow,
          modifier = Modifier.fillMaxWidth(),
          enabled = !playing,
      )
      Text(
          text = "跟随需要「定位权限」，未授予时只能拿到缓存位置；" + "起点使用设备当前真实位置，界面上的路点仅作参考。",
          fontSize = MiuixTheme.textStyles.footnote2.fontSize,
          color = summary,
          modifier = Modifier.padding(start = 4.dp, top = 4.dp, end = 4.dp),
      )
    }
    if (plan.mode == RouteMode.AUTO && plan.points.size < 2) {
      Text(
          text = "自动路径至少需要 2 个路点：点击地图即可添加。",
          fontSize = MiuixTheme.textStyles.footnote2.fontSize,
          color = MiuixTheme.colorScheme.error,
          modifier = Modifier.padding(start = 4.dp, top = 6.dp, end = 4.dp),
      )
    }

    // -------- 行为开关 --------
    SectionTitle("路线行为")
    SwitchPreference(
        title = "循环播放",
        checked = plan.loop,
        onCheckedChange = { value -> editPlan { it.copy(loop = value) } },
        summary = "到达终点后回到起点重新开始",
    )
    SwitchPreference(
        title = "自然速度变化",
        checked = plan.naturalSpeed,
        onCheckedChange = { value -> editPlan { it.copy(naturalSpeed = value) } },
        summary = "速度在 ±18% 内平滑浮动，轨迹更像真人",
    )
    SwitchPreference(
        title = "平滑启停",
        checked = plan.smoothing,
        onCheckedChange = { value -> editPlan { it.copy(smoothing = value) } },
        summary = "起步 2 秒内渐进加速，避免瞬移式起始",
    )

    // -------- 路线信息 --------
    SectionTitle("路线信息")
    InfoPreference("路点数量", "${plan.points.size} 个")
    InfoPreference("总里程", formatDistance(totalMeters))
    InfoPreference(
        title = "预计用时",
        value =
            formatClock(estimated) +
                (if (plan.loop && plan.loopCount > 0) "（${plan.loopCount} 圈）" else ""),
    )
    InfoPreference(
        title = "起点路点",
        value = "第 ${plan.startIndex.coerceIn(0, maxOf(0, plan.points.size - 1)) + 1} 个",
        valueColor = if (plan.startIndex > 0) primary else MiuixTheme.colorScheme.onBackground,
    )
    if (paused) {
      Text(
          text = "已暂停：点顶部圆形按钮继续，或直接停止。",
          fontSize = MiuixTheme.textStyles.footnote2.fontSize,
          color = summary,
          modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
      )
    }
  }
}

private fun modeHint(mode: RouteMode): String =
    when (mode) {
      RouteMode.AUTO -> "按路点顺序匀速前进，支持循环、自然速度变化与平滑启停。"
      RouteMode.JOYSTICK -> "开始后地图左下角出现摇杆，拖动即可改变方向与速度。"
      RouteMode.FOLLOW -> "需要定位权限：以真实位置为起点，1 Hz 读取实况并做指数平滑。"
    }

// ---------------------------------------------------------------------------
// 路点页签
// ---------------------------------------------------------------------------

@Composable
internal fun WaypointSection(plan: RoutePlan, activeWaypoint: Int) {
  var editingIndex by remember { mutableStateOf(-1) }
  var confirmClear by remember { mutableStateOf(false) }
  // 删除路点前确认（列表里的操作也是破坏性的）
  var pendingDelete by remember { mutableStateOf<Int?>(null) }
  val totalMeters = remember(plan.points) { RouteEngine.totalMeters(plan.points) }
  val primary = MiuixTheme.colorScheme.primary
  val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary

  Column(Modifier.fillMaxWidth()) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        Text(
            text = "共 ${plan.points.size} 个路点 · ${formatDistance(totalMeters)}",
            fontSize = MiuixTheme.textStyles.footnote1.fontSize,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "点击地图追加路点，长按地图把该点插到起点前",
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = summary,
        )
      }
      SecondaryButton(
          text = "清空",
          onClick = { confirmClear = true },
          enabled = plan.points.isNotEmpty(),
      )
    }
    if (confirmClear) {
      ConfirmDialog(
          title = "清空路点",
          summary = "将移除全部 ${plan.points.size} 个路点，起点也会一起重置，不可撤销。",
          confirmText = "清空",
          onDismiss = { confirmClear = false },
          onConfirm = {
            confirmClear = false
            editingIndex = -1
            editPlan { it.copy(points = emptyList(), startIndex = 0) }
            AppLog.add("Route", "已清空路点")
          },
      )
    }
    Spacer(Modifier.height(4.dp))
    if (plan.points.isEmpty()) {
      EmptyHint("还没有路点，点击地图任意位置开始规划")
    }
    plan.points.forEachIndexed { index, waypoint ->
      // key(index) 让每一行的编辑态/移动动画各自独立，不会串行
      key(index) {
        WaypointRow(
            index = index,
            waypoint = waypoint,
            isStart = index == plan.startIndex.coerceIn(0, maxOf(0, plan.points.size - 1)),
            isActive = index == activeWaypoint,
            canMoveUp = index > 0,
            canMoveDown = index < plan.points.lastIndex,
            editing = editingIndex == index,
            onToggleEdit = { editingIndex = if (editingIndex == index) -1 else index },
            onEditDone = { editingIndex = -1 },
            onDwellChange = { seconds ->
              editPlan { current ->
                current.copy(
                    points =
                        current.points.mapIndexed { i, point ->
                          if (i == index) point.copy(dwellSeconds = seconds) else point
                        }
                )
              }
            },
            onMoveUp = {
              moveWaypoint(index, index - 1)
              editingIndex = -1
            },
            onMoveDown = {
              moveWaypoint(index, index + 1)
              editingIndex = -1
            },
            onSetStart = {
              editPlan { it.copy(startIndex = index) }
              AppLog.add("Route", "起点设为第 ${index + 1} 个路点（开始模拟时生效）")
            },
            onDelete = { pendingDelete = index },
        )
      }
      if (index < plan.points.lastIndex) DividerRow()
    }
    Spacer(Modifier.height(12.dp))
    Text(
        text = "循环路线会把起点之后的点绕到尾部；直线路线则丢弃起点之前的点。",
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = if (plan.startIndex > 0) primary else summary,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
    )
  }
  pendingDelete?.let { index ->
    ConfirmDialog(
        title = "删除路点",
        summary = "将移除第 ${index + 1} 个路点。",
        onDismiss = { pendingDelete = null },
        onConfirm = {
          deleteWaypoint(index)
          editingIndex = -1
          pendingDelete = null
        },
    )
  }
}

@Composable
private fun WaypointRow(
    index: Int,
    waypoint: Waypoint,
    isStart: Boolean,
    isActive: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    editing: Boolean,
    onToggleEdit: () -> Unit,
    onEditDone: () -> Unit,
    onDwellChange: (Double) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onSetStart: () -> Unit,
    onDelete: () -> Unit,
) {
  val colors = MiuixTheme.colorScheme
  Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      // 序号圆点：当前段用 error 色，起点用主题色，其余灰底
      val badgeColor =
          when {
            isActive -> colors.error
            isStart -> colors.primary
            else -> colors.secondaryContainerVariant
          }
      val badgeText =
          when {
            isActive || isStart -> colors.onPrimary
            else -> colors.onBackgroundVariant
          }
      Box(
          modifier = Modifier.size(22.dp).clip(CircleShape).background(badgeColor),
          contentAlignment = Alignment.Center,
      ) {
        Text(
            text = "${index + 1}",
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = badgeText,
        )
      }
      Spacer(Modifier.width(8.dp))
      Column(Modifier.weight(1f)) {
        Text(
            text = waypoint.point().format(5),
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            maxLines = 1,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
          if (isStart) {
            StatusPill("起点", colors.primary)
            Spacer(Modifier.width(4.dp))
          }
          Text(
              text = "停留 %.1f 秒".format(waypoint.dwellSeconds),
              fontSize = MiuixTheme.textStyles.footnote2.fontSize,
              color = colors.onSurfaceVariantSummary,
              modifier =
                  Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                      .clickable { onToggleEdit() }
                      .padding(horizontal = 3.dp, vertical = 2.dp),
          )
        }
      }
      CompactIcon(R.drawable.ic_arrow_up, "上移", enabled = canMoveUp, onClick = onMoveUp)
      CompactIcon(
          icon = R.drawable.ic_arrow_up,
          description = "下移",
          enabled = canMoveDown,
          rotate = 180f,
          onClick = onMoveDown,
      )
      CompactIcon(
          icon = R.drawable.ic_location,
          description = "设为起点",
          tint = if (isStart) colors.primary else colors.onBackgroundVariant,
          onClick = onSetStart,
      )
      CompactIcon(
          icon = R.drawable.ic_delete,
          description = "删除该路点",
          tint = colors.error,
          onClick = onDelete,
      )
    }
    if (editing) {
      DwellEditor(
          index = index,
          initialSeconds = waypoint.dwellSeconds,
          onValueChange = onDwellChange,
          onDone = onEditDone,
      )
    }
  }
}

/** 停留时间编辑行（秒，允许 0~3600）。 */
@Composable
private fun DwellEditor(
    index: Int,
    initialSeconds: Double,
    onValueChange: (Double) -> Unit,
    onDone: () -> Unit,
) {
  // remember(index)：切换到别的路点时重新用该路点的值初始化输入框
  var text by remember(index) { mutableStateOf("%.1f".format(initialSeconds)) }
  Row(
      modifier = Modifier.fillMaxWidth().padding(start = 30.dp, top = 4.dp, bottom = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    InlineTextField(
        value = text,
        onValueChange = { raw ->
          // 只接受数字与一个小数点，避免输入法产生非法字符
          val filtered = raw.filter { it.isDigit() || it == '.' }.take(6)
          text = filtered
          filtered.toDoubleOrNull()?.let { onValueChange(it.coerceIn(0.0, 3600.0)) }
        },
        modifier = Modifier.weight(1f),
        label = "停留（秒）",
    )
    Spacer(Modifier.width(8.dp))
    SecondaryButton(text = "完成", onClick = onDone)
  }
}

@Composable
private fun CompactIcon(
    @DrawableRes icon: Int,
    description: String,
    enabled: Boolean = true,
    tint: Color = MiuixTheme.colorScheme.onBackgroundVariant,
    rotate: Float = 0f,
    onClick: () -> Unit,
) {
  Box(
      modifier = Modifier.size(30.dp).clip(CircleShape).clickable(enabled = enabled) { onClick() },
      contentAlignment = Alignment.Center,
  ) {
    AppIcon(
        icon = icon,
        contentDescription = description,
        tint = if (enabled) tint else MiuixTheme.colorScheme.disabledOnSurface,
        modifier = Modifier.size(16.dp).graphicsLayer(rotationZ = rotate),
    )
  }
}

/** 交换两个路点，并让 startIndex 跟随移动。 */
private fun moveWaypoint(from: Int, to: Int) {
  editPlan { plan ->
    if (from !in plan.points.indices || to !in plan.points.indices) return@editPlan plan
    val list = plan.points.toMutableList()
    val item = list.removeAt(from)
    list.add(to, item)
    val newStart =
        when (plan.startIndex) {
          from -> to
          to -> from
          else -> plan.startIndex
        }
    plan.copy(points = list, startIndex = newStart.coerceIn(0, maxOf(0, list.size - 1)))
  }
}

private fun deleteWaypoint(index: Int) {
  editPlan { plan ->
    if (index !in plan.points.indices) return@editPlan plan
    val list = plan.points.filterIndexed { i, _ -> i != index }
    val newStart =
        when {
          plan.startIndex > index -> plan.startIndex - 1
          plan.startIndex == index -> 0
          else -> plan.startIndex
        }
    plan.copy(points = list, startIndex = newStart.coerceIn(0, maxOf(0, list.size - 1)))
  }
}

// ---------------------------------------------------------------------------
// 跑道生成器
// ---------------------------------------------------------------------------

@Composable
internal fun RunwaySection(centre: GeoPoint, onGenerated: (GeoPoint) -> Unit) {
  var radius by remember { mutableStateOf(150f) }
  var rotation by remember { mutableStateOf(0f) }
  var laps by remember { mutableStateOf(3f) }
  var irregularity by remember { mutableStateOf(0.15f) }
  val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary

  Column(Modifier.fillMaxWidth()) {
    Spacer(Modifier.height(10.dp))
    Text(
        text = "跑道生成器",
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = "中心点 ${centre.format(5)}（默认取当前模拟位置，可移动位置后重新生成）",
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = summary,
    )
    LabeledSlider(
        label = "半径",
        valueText = "%.0f m".format(radius),
        value = radius,
        range = 50f..400f,
        onValueChange = { radius = it },
    )
    LabeledSlider(
        label = "方向角",
        valueText = "%.0f°".format(rotation),
        value = rotation,
        range = 0f..360f,
        onValueChange = { rotation = it },
    )
    LabeledSlider(
        label = "圈数",
        valueText = "${laps.toInt()} 圈",
        value = laps,
        range = 1f..10f,
        steps = 8,
        onValueChange = { laps = it },
    )
    LabeledSlider(
        label = "不规则度",
        valueText = "%.2f".format(irregularity),
        value = irregularity,
        range = 0f..0.4f,
        onValueChange = { irregularity = it },
    )
    Spacer(Modifier.height(4.dp))
    PrimaryButton(
        text = "生成跑道（49 个路点）",
        onClick = {
          // RunwayGenerator 用椭圆 + 两次正弦扰动生成近似真实跑道的形状，
          // 首尾同点保证闭环；圈数写入 loopCount，跑到设定圈数后自动结束。
          val points =
              RunwayGenerator.generate(
                  centre = centre,
                  radiusMeters = radius.toDouble(),
                  rotationDegrees = rotation.toDouble(),
                  laps = laps.toInt(),
                  irregularity = irregularity.toDouble(),
              )
          editPlan { plan ->
            plan.copy(
                id = AppStore.newId(),
                name = "跑道 %.0fm".format(radius),
                points = points,
                loop = true,
                loopCount = laps.toInt(),
                startIndex = 0,
            )
          }
          AppLog.add(
              "Route",
              "生成跑道：${points.size} 点 / 半径 %.0f m / %d 圈".format(radius, laps.toInt()),
          )
          onGenerated(centre)
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text = "生成后地图会以中心点、缩放 15 显示整圈跑道。",
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = summary,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
    )
  }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChange: (Float) -> Unit,
) {
  Row(
      modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
        label,
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        color = MiuixTheme.colorScheme.onBackgroundVariant,
    )
    Spacer(Modifier.weight(1f))
    Text(
        text = valueText,
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        fontWeight = FontWeight.SemiBold,
    )
  }
  Slider(
      value = value.coerceIn(range.start, range.endInclusive),
      onValueChange = onValueChange,
      valueRange = range,
      steps = steps,
      modifier = Modifier.fillMaxWidth(),
  )
}

// ---------------------------------------------------------------------------
// 收藏路线
// ---------------------------------------------------------------------------

@Composable
internal fun SavedRoutesSection(
    currentPlan: RoutePlan,
    saved: List<RoutePlan>,
    onLoaded: (RoutePlan) -> Unit,
) {
  var name by remember { mutableStateOf("") }
  var renamingIndex by remember { mutableStateOf(-1) }
  // 删除收藏路线前确认
  var pendingDelete by remember { mutableStateOf<Int?>(null) }
  val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary

  Column(Modifier.fillMaxWidth()) {
    Spacer(Modifier.height(10.dp))
    Text(
        text = "路线库（${saved.size}）",
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = "保存后会写入 config.savedRoutes，载入时覆盖当前路线。",
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = summary,
    )
    Spacer(Modifier.height(12.dp))
    LabeledField(
        label = "路线名称",
        value = name,
        onValueChange = { name = it },
        placeholder = "留空将自动命名为「路线 N」",
    )
    Spacer(Modifier.height(12.dp))
    PrimaryButton(
        text = "保存当前路线",
        onClick = {
          val routeName = name.trim().ifBlank { "路线 ${saved.size + 1}" }
          val snapshot = currentPlan.copy(id = AppStore.newId(), name = routeName)
          AppStore.update { config -> config.copy(savedRoutes = config.savedRoutes + snapshot) }
          AppLog.add("Route", "已收藏路线「$routeName」，${snapshot.points.size} 个路点")
          name = ""
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = currentPlan.points.isNotEmpty(),
    )
    if (saved.isEmpty()) {
      EmptyHint("还没有收藏的路线")
      return@Column
    }
    Spacer(Modifier.height(10.dp))
    saved.forEachIndexed { index, route ->
      SavedRouteRow(
          route = route,
          renaming = renamingIndex == index,
          onLoad = {
            // 换一个新 id，让 SimulationService 重新创建 RouteEngine（它只在 planId 变化时重建）
            val copy = route.copy(id = AppStore.newId())
            AppStore.update { config ->
              config.copy(routePlan = copy, route = config.route.copy(mode = copy.mode))
            }
            AppLog.add("Route", "载入路线「${route.name}」")
            onLoaded(copy)
          },
          onRenameStart = { renamingIndex = index },
          onRenameCommit = { newName ->
            val finalName = newName.trim().ifBlank { route.name }
            AppStore.update { config ->
              config.copy(
                  savedRoutes =
                      config.savedRoutes.mapIndexed { i, item ->
                        if (i == index) item.copy(name = finalName) else item
                      }
              )
            }
            renamingIndex = -1
          },
          onDelete = { pendingDelete = index },
      )
      if (index < saved.lastIndex) DividerRow()
    }
    Spacer(Modifier.height(12.dp))
  }
  pendingDelete?.let { index ->
    val route = saved.getOrNull(index)
    if (route != null) {
      ConfirmDialog(
          title = "删除收藏路线",
          summary = "将删除「${route.name}」（${route.points.size} 个路点），不可恢复。",
          onDismiss = { pendingDelete = null },
          onConfirm = {
            AppStore.update { config ->
              config.copy(savedRoutes = config.savedRoutes.filterIndexed { i, _ -> i != index })
            }
            if (renamingIndex == index) renamingIndex = -1
            AppLog.add("Route", "删除收藏路线「${route.name}」")
            pendingDelete = null
          },
      )
    }
  }
}

@Composable
private fun SavedRouteRow(
    route: RoutePlan,
    renaming: Boolean,
    onLoad: () -> Unit,
    onRenameStart: () -> Unit,
    onRenameCommit: (String) -> Unit,
    onDelete: () -> Unit,
) {
  var text by remember(route.id) { mutableStateOf(route.name) }
  val total = remember(route.points) { RouteEngine.totalMeters(route.points) }
  val colors = MiuixTheme.colorScheme
  Row(
      modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
        modifier =
            Modifier.size(28.dp).clip(CircleShape).background(colors.secondaryContainerVariant),
        contentAlignment = Alignment.Center,
    ) {
      AppIcon(
          R.drawable.ic_route,
          "路线",
          tint = colors.onBackgroundVariant,
          modifier = Modifier.size(16.dp),
      )
    }
    Spacer(Modifier.width(8.dp))
    Column(Modifier.weight(1f)) {
      if (renaming) {
        InlineTextField(
            value = text,
            onValueChange = { text = it },
            label = "路线名称",
            modifier = Modifier.fillMaxWidth(),
        )
      } else {
        Text(text = route.name, fontSize = MiuixTheme.textStyles.footnote1.fontSize, maxLines = 1)
        Text(
            text =
                "${route.points.size} 点 · ${formatDistance(total)} · ${RouteMode.entries.getOrElse(route.mode.ordinal) { RouteMode.AUTO }.label}",
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            color = colors.onSurfaceVariantSummary,
            maxLines = 1,
        )
      }
    }
    if (renaming) {
      CompactIcon(R.drawable.ic_check, "完成重命名", tint = colors.primary) { onRenameCommit(text) }
    } else {
      CompactIcon(R.drawable.ic_import, "载入路线", tint = colors.primary, onClick = onLoad)
      CompactIcon(R.drawable.ic_edit, "重命名", onClick = onRenameStart)
      CompactIcon(R.drawable.ic_delete, "删除", tint = colors.error, onClick = onDelete)
    }
  }
}
