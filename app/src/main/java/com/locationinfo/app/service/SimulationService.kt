package com.locationinfo.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.locationinfo.app.R
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.model.RouteMode
import com.locationinfo.app.core.model.RouteRuntime
import com.locationinfo.app.core.model.RunMode
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.route.JoystickMover
import com.locationinfo.app.core.route.RouteEngine
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the simulation clock.
 *
 * Every second it computes the current fake location (static point, planned route, joystick or
 * follow mode), publishes it into the shared preference tick that hooks read and, in Mock Provider
 * mode, pushes it into the system test providers.
 */
class SimulationService : Service() {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private var loopJob: Job? = null

  private lateinit var mock: MockLocationController
  private var engine: RouteEngine? = null
  private var enginePlanId: String = ""
  private var mover: JoystickMover? = null
  private var smoother = com.locationinfo.app.core.route.FollowSmoother(0.4)
  private var currentPoint = GeoPoint(39.9087, 116.3975)
  private var currentBearing = 0f
  private var currentSpeed = 0.0
  private var lastTickAt = 0L
  private var routePaused = false
  private var routeFinished = false
  private var lastNotificationUpdate = 0L

  override fun onCreate() {
    super.onCreate()
    mock = MockLocationController(this)
    createChannel()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        shutdown()
        return START_NOT_STICKY
      }
      ACTION_PAUSE -> {
        routePaused = true
        AppLog.add("Service", "已暂停")
        refreshNotification()
      }
      ACTION_RESUME -> {
        routePaused = false
        AppLog.add("Service", "已继续")
        refreshNotification()
      }
      else -> Unit
    }
    startForegroundCompat()
    if (loopJob == null) {
      AppStore.setRunning(true)
      beginLoop()
    }
    return START_STICKY
  }

  override fun onDestroy() {
    loopJob?.cancel()
    loopJob = null
    mock.stopFollow()
    mock.stopMockProvider()
    AppStore.setRunning(false)
    super.onDestroy()
  }

  private fun beginLoop() {
    val config = AppStore.config.value
    currentPoint = config.location.point()
    currentBearing = config.location.bearing
    lastTickAt = SystemClock.elapsedRealtime()
    if (config.mode == RunMode.MOCK_PROVIDER) {
      mock.startMockProvider()
    }
    if (config.route.mode == RouteMode.FOLLOW) {
      mock.startFollow()
    }
    loopJob =
        scope.launch {
          while (isActive) {
            val now = SystemClock.elapsedRealtime()
            val dt = ((now - lastTickAt).coerceIn(200L, 3000L)) / 1000.0
            lastTickAt = now
            runCatching { tick(dt) }
                .onFailure {
                  AppLog.add("Service", "tick 异常: ${it.javaClass.simpleName} ${it.message}")
                }
            delay(1000L)
          }
        }
  }

  private fun tick(dt: Double) {
    val config = AppStore.config.value
    // 路径模拟有自己的开关；只开定位时不能顺带把路线跑起来
    val routeActiveEarly = config.route.playing || AppStore.joystick.value.active
    if (!config.playing && !routeActiveEarly) {
      // Keep publishing a non-playing tick so hooks fall through to the real values and the
      // UI keeps a fresh timestamp even after the user stopped the simulation.
      val idle =
          LocationFix(
              latitude = currentPoint.latitude,
              longitude = currentPoint.longitude,
              altitude = config.location.altitude,
              accuracy = config.location.accuracy,
              provider = config.location.provider,
              coordinateSystem = config.location.coordinateSystem,
          )
      AppStore.publishTick(
          SimTick(timestamp = System.currentTimeMillis(), playing = false, fix = idle)
      )
      return
    }

    var speed = 0.0
    var bearing = currentBearing
    var runtime = config.route
    var finished = false

    // 「只开定位」和「路径模拟」是两个独立功能：只有用户显式开启路径（或摇杆激活）时才推进路线。
    // 否则定位固定为配置坐标，不会因为存在路线模板就自己跑起来。
    val routeActive = config.route.playing || AppStore.joystick.value.active
    if (!routeActive) {
      currentPoint = config.location.point()
      currentBearing = config.location.bearing
      val fixedFix =
          LocationFix(
              latitude = config.location.latitude,
              longitude = config.location.longitude,
              altitude = config.location.altitude,
              accuracy = config.location.accuracy,
              speed = 0f,
              bearing = config.location.bearing,
              timeMillis = System.currentTimeMillis(),
              elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
              provider = config.location.provider,
              coordinateSystem = config.location.coordinateSystem,
              verticalAccuracy = 3f,
              speedAccuracy = 1.2f,
              bearingAccuracy = 5f,
          )
      AppStore.publishTick(
          SimTick(
              timestamp = System.currentTimeMillis(),
              playing = true,
              fix = fixedFix,
              route =
                  config.route.copy(
                      planId = "",
                      playing = false,
                      paused = true,
                      distanceMeters = 0.0,
                      segmentIndex = 0,
                      speedMps = 0.0,
                  ),
          )
      )
      if (config.mode == RunMode.MOCK_PROVIDER) mock.push(fixedFix)
      return
    }

    when (config.route.mode) {
      RouteMode.AUTO -> {
        val plan = config.routePlan
        if (plan.points.size >= 2) {
          if (engine == null || enginePlanId != plan.id) {
            val created = RouteEngine(plan, startDistanceMeters = 0.0)
            if (plan.startIndex in plan.points.indices) {
              created.seekToWaypoint(plan.startIndex)
            }
            engine = created
            enginePlanId = plan.id
            AppLog.add("Route", "加载路线 ${plan.name}，共 ${plan.points.size} 点，起点 ${plan.startIndex}")
          }
          val activeEngine = engine!!
          activeEngine.paused = routePaused
          if (!routePaused) {
            val sample = activeEngine.stepOnce(dt)
            currentPoint = sample.point
            currentBearing = sample.bearing
            speed = sample.speedMps
            finished = sample.finished
            if (sample.finished) {
              routeFinished = true
              routePaused = true
              AppLog.add("Route", "路线完成，已自动暂停")
            }
          }
          runtime =
              RouteRuntime(
                  planId = plan.id,
                  playing = true,
                  paused = routePaused,
                  distanceMeters = activeEngine.distanceMeters,
                  totalMeters = activeEngine.geometry.totalMeters,
                  segmentIndex = activeEngine.current().segmentIndex,
                  laps = activeEngine.laps,
                  speedMps = activeEngine.speedMps,
                  mode = RouteMode.AUTO,
              )
        }
      }

      RouteMode.JOYSTICK -> {
        val input = AppStore.joystick.value
        val js = mover ?: JoystickMover(currentPoint).also { mover = it }
        val targetSpeed = if (routePaused || !input.active) 0.0 else input.speedMps
        currentPoint =
            js.update(dt, targetSpeed, if (input.active) input.bearing else currentBearing)
        currentBearing = js.bearing
        speed = js.currentSpeed()
        runtime =
            RouteRuntime(
                playing = true,
                paused = routePaused,
                speedMps = speed,
                mode = RouteMode.JOYSTICK,
            )
      }

      RouteMode.FOLLOW -> {
        val real = mock.realPointOrNull()
        if (real != null) {
          val smoothed = smoother.push(real)
          val distance = currentPoint.distanceTo(smoothed)
          if (distance > 0.3) {
            currentBearing = currentPoint.bearingTo(smoothed).toFloat()
            speed = (distance / dt).coerceIn(0.0, 12.0)
            currentPoint = smoothed
          }
        }
        runtime =
            RouteRuntime(
                playing = true,
                paused = routePaused,
                speedMps = speed,
                mode = RouteMode.FOLLOW,
            )
      }
    }

    val fix =
        LocationFix(
            latitude = currentPoint.latitude,
            longitude = currentPoint.longitude,
            altitude = config.location.altitude,
            accuracy = config.location.accuracy,
            speed = speed.toFloat(),
            bearing = currentBearing,
            timeMillis = System.currentTimeMillis(),
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
            provider = config.location.provider,
            coordinateSystem = config.location.coordinateSystem,
            verticalAccuracy = 3f,
            speedAccuracy = 1.2f,
            bearingAccuracy = 5f,
        )

    val simTick =
        SimTick(
            timestamp = System.currentTimeMillis(),
            playing = true,
            fix = fix,
            route = runtime,
            address = "",
        )
    AppStore.publishTick(simTick)

    if (config.mode == RunMode.MOCK_PROVIDER) {
      mock.push(fix)
    }

    val now = SystemClock.elapsedRealtime()
    if (now - lastNotificationUpdate > 2000) {
      lastNotificationUpdate = now
      refreshNotification(speed, runtime)
    }
    @Suppress("UNUSED_VARIABLE") val unusedFinished = finished
  }

  private fun shutdown() {
    loopJob?.cancel()
    loopJob = null
    mock.stopFollow()
    mock.stopMockProvider()
    // 注意：这里**不**清 playing。playing 代表「用户想模拟」，服务被系统杀掉时不该被重置，
    // 否则目标应用会立刻退回真实定位（微信「又没生效」就是这个原因）。
    // 只有用户点「停止模拟」才清（MapScreen）。
    AppStore.setRunning(false)
    val config = AppStore.config.value
    val fix =
        LocationFix(
            latitude = currentPoint.latitude,
            longitude = currentPoint.longitude,
            altitude = config.location.altitude,
            accuracy = config.location.accuracy,
            provider = config.location.provider,
            coordinateSystem = config.location.coordinateSystem,
        )
    AppStore.publishTick(
        SimTick(timestamp = System.currentTimeMillis(), playing = false, fix = fix)
    )
    AppLog.add("Service", "模拟已停止")
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun startForegroundCompat() {
    val notification = buildNotification(null, null)
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun refreshNotification(speed: Double = currentSpeed, runtime: RouteRuntime? = null) {
    quietly {
      val manager = getSystemService(NotificationManager::class.java)
      manager?.notify(NOTIFICATION_ID, buildNotification(speed, runtime))
    }
  }

  private fun buildNotification(speed: Double?, runtime: RouteRuntime?): Notification {
    val config = AppStore.config.value
    val openIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    val stopIntent =
        PendingIntent.getService(
            this,
            1,
            Intent(this, SimulationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    val pauseAction = if (routePaused) ACTION_RESUME else ACTION_PAUSE
    val pauseIntent =
        PendingIntent.getService(
            this,
            2,
            Intent(this, SimulationService::class.java).setAction(pauseAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    val text = buildString {
      append(config.mode.label)
      append(" · ")
      if (speed != null && speed > 0.0) {
        append("%.1f m/s".format(speed))
      } else {
        append("静止")
      }
      runtime?.let {
        if (it.totalMeters > 0.0) {
          append(" · ")
          append("%.0f/%.0f m".format(it.distanceMeters, it.totalMeters))
        }
      }
    }
    return NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_launcher)
        .setContentTitle("LocationInfo 正在模拟")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openIntent)
        .addAction(0, if (routePaused) "继续" else "暂停", pauseIntent)
        .addAction(0, "停止", stopIntent)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
  }

  private fun createChannel() {
    val manager = getSystemService(NotificationManager::class.java) ?: return
    if (manager.getNotificationChannel(CHANNEL_ID) != null) return
    val channel =
        NotificationChannel(CHANNEL_ID, "位置模拟", NotificationManager.IMPORTANCE_LOW).apply {
          description = "位置 / 基站 / Wi-Fi / 蓝牙 / NFC 模拟运行状态"
          setShowBadge(false)
        }
    manager.createNotificationChannel(channel)
  }

  companion object {
    const val CHANNEL_ID = "locationinfo.simulation"
    const val NOTIFICATION_ID = 1024

    const val ACTION_START = "com.locationinfo.app.action.START"
    const val ACTION_STOP = "com.locationinfo.app.action.STOP"
    const val ACTION_PAUSE = "com.locationinfo.app.action.PAUSE"
    const val ACTION_RESUME = "com.locationinfo.app.action.RESUME"

    fun start(context: Context) {
      val intent = Intent(context, SimulationService::class.java).setAction(ACTION_START)
      ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
      val intent = Intent(context, SimulationService::class.java).setAction(ACTION_STOP)
      quietly { context.startService(intent) }
    }

    fun pause(context: Context) {
      val intent = Intent(context, SimulationService::class.java).setAction(ACTION_PAUSE)
      quietly { context.startService(intent) }
    }

    fun resume(context: Context) {
      val intent = Intent(context, SimulationService::class.java).setAction(ACTION_RESUME)
      quietly { context.startService(intent) }
    }

    fun speedText(speed: Double): String = "%.1f".format(speed)
  }
}
