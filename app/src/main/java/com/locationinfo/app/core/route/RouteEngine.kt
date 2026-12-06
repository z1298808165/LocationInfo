package com.locationinfo.app.core.route

import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.RoutePlan
import com.locationinfo.app.core.model.Waypoint
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A straight-line segment of the planned path. */
data class RouteSegment(
    val index: Int,
    val start: GeoPoint,
    val end: GeoPoint,
    val lengthMeters: Double,
    val startDistance: Double,
    val dwellSeconds: Double,
) {
  val endDistance: Double
    get() = startDistance + lengthMeters
}

data class RouteSample(
    val point: GeoPoint,
    val bearing: Float,
    val speedMps: Double,
    val segmentIndex: Int,
    val distanceMeters: Double,
    val finished: Boolean,
    val waiting: Boolean,
)

/**
 * Geometry helper for a [RoutePlan]: converts waypoints into measurable segments and can resolve a
 * distance along the path back into a coordinate.
 */
class RouteGeometry(plan: RoutePlan) {

  val segments: List<RouteSegment>
  val totalMeters: Double
  private val dwellByWaypoint: List<Double>

  init {
    val points = plan.points
    dwellByWaypoint = points.map { it.dwellSeconds }
    val list = ArrayList<RouteSegment>(max(0, points.size - 1))
    var running = 0.0
    for (i in 0 until max(0, points.size - 1)) {
      val a = points[i].point()
      val b = points[i + 1].point()
      val len = a.distanceTo(b)
      list +=
          RouteSegment(
              index = i,
              start = a,
              end = b,
              lengthMeters = len,
              startDistance = running,
              dwellSeconds = dwellByWaypoint.getOrElse(i) { 0.0 },
          )
      running += len
    }
    segments = list
    totalMeters = running
  }

  fun sampleAt(distance: Double): RouteSample {
    if (segments.isEmpty()) {
      val p = segments.firstOrNull()?.start ?: GeoPoint.ZERO
      return RouteSample(p, 0f, 0.0, 0, 0.0, true, false)
    }
    val clamped = distance.coerceIn(0.0, totalMeters)
    var segment = segments.last()
    for (s in segments) {
      if (clamped <= s.endDistance || s === segments.last()) {
        segment = s
        break
      }
    }
    val ratio =
        if (segment.lengthMeters <= 0.0) 0.0
        else ((clamped - segment.startDistance) / segment.lengthMeters).coerceIn(0.0, 1.0)
    val point = interpolate(segment.start, segment.end, ratio)
    val bearing = segment.start.bearingTo(segment.end).toFloat()
    return RouteSample(
        point = point,
        bearing = bearing,
        speedMps = 0.0,
        segmentIndex = segment.index,
        distanceMeters = clamped,
        finished = clamped >= totalMeters - 0.01,
        waiting = false,
    )
  }

  /** Distance at the beginning of the waypoint with [index]. */
  fun distanceOfWaypoint(index: Int): Double =
      segments.getOrNull(index)?.startDistance ?: totalMeters

  fun nearestDistance(point: GeoPoint): Double {
    if (segments.isEmpty()) return 0.0
    var best = Double.MAX_VALUE
    var bestDistance = 0.0
    segments.forEach { s ->
      val projection = projectOnSegment(point, s.start, s.end)
      val candidate = s.startDistance + projection * s.lengthMeters
      val d = point.distanceTo(interpolate(s.start, s.end, projection))
      if (d < best) {
        best = d
        bestDistance = candidate
      }
    }
    return bestDistance
  }

  companion object {
    fun interpolate(a: GeoPoint, b: GeoPoint, ratio: Double): GeoPoint {
      if (ratio <= 0.0) return a
      if (ratio >= 1.0) return b
      // Metres are small relative to the earth radius, linear interpolation is accurate
      // to well under a centimetre at city scale.
      return GeoPoint(
          a.latitude + (b.latitude - a.latitude) * ratio,
          a.longitude + (b.longitude - a.longitude) * ratio,
      )
    }

    fun projectOnSegment(p: GeoPoint, a: GeoPoint, b: GeoPoint): Double {
      val ax = a.longitude
      val ay = a.latitude
      val bx = b.longitude
      val by = b.latitude
      val px = p.longitude
      val py = p.latitude
      val dx = bx - ax
      val dy = by - ay
      val lengthSq = dx * dx + dy * dy
      if (lengthSq <= 1e-18) return 0.0
      return (((px - ax) * dx + (py - ay) * dy) / lengthSq).coerceIn(0.0, 1.0)
    }
  }
}

/**
 * Advances a simulated walker / rider along a [RoutePlan].
 *
 * The engine is intentionally pure Kotlin: it is used by the foreground service, by route previews
 * in the UI, and by unit tests.
 */
class RouteEngine(private var plan: RoutePlan, startDistanceMeters: Double = 0.0) {
  var geometry: RouteGeometry = RouteGeometry(plan)
    private set

  var distanceMeters: Double = startDistanceMeters.coerceIn(0.0, geometry.totalMeters)
    private set

  var laps: Int = 0
    private set

  var finished: Boolean = false
    private set

  var paused: Boolean = false
    set(value) {
      field = value
      if (value) pausedSpeed = 0.0
    }

  var speedMps: Double = plan.speedMps
    private set

  private var pausedSpeed = 0.0
  private var dwellRemaining = 0.0
  private var lastWaypointIndex = -1
  private var noisePhase = 0.0
  private var elapsed = 0.0

  fun updatePlan(newPlan: RoutePlan) {
    val previousTotal = geometry.totalMeters
    plan = newPlan
    geometry = RouteGeometry(newPlan)
    distanceMeters =
        if (previousTotal > 0.0 && geometry.totalMeters > 0.0) {
          (distanceMeters / previousTotal) * geometry.totalMeters
        } else {
          distanceMeters.coerceIn(0.0, geometry.totalMeters)
        }
  }

  /**
   * Advances the simulation by [deltaSeconds].
   *
   * @return the sample describing the new position.
   */
  fun stepOnce(deltaSeconds: Double): RouteSample {
    val dt = deltaSeconds.coerceIn(0.0, 5.0)
    elapsed += dt
    if (finished || geometry.segments.isEmpty()) {
      return currentSample(waiting = false)
    }
    if (paused) {
      return currentSample(waiting = false)
    }
    if (dwellRemaining > 0.0) {
      dwellRemaining -= dt
      pausedSpeed = 0.0
      if (dwellRemaining > 0.0) return currentSample(waiting = true)
    }

    val target = plan.speedMps.coerceIn(0.2, 40.0)
    val natural = if (plan.naturalSpeed) naturalMultiplier(elapsed) else 1.0
    val desired = target * natural

    // Smooth acceleration / deceleration, roughly 1.1 m/s^2 which feels natural for walking.
    val accel = 1.1 * dt
    speedMps =
        when {
          speedMps < desired -> min(desired, speedMps + accel)
          speedMps > desired -> max(desired, speedMps - accel)
          else -> desired
        }
    if (plan.smoothing && speedMps > 0.05) {
      // Ease in during the first two seconds so that tracking apps do not see a jump.
      val ramp = min(1.0, elapsed / 2.0)
      speedMps *= (0.35 + 0.65 * ramp)
    }

    val step = speedMps * dt
    var next = distanceMeters + step

    // Waypoint dwell handling.
    val nextWaypoint =
        geometry.segments.indexOfFirst { next >= it.endDistance && it.index > lastWaypointIndex }
    if (nextWaypoint >= 0) {
      val seg = geometry.segments[nextWaypoint]
      if (seg.dwellSeconds > 0.0) {
        dwellRemaining = seg.dwellSeconds
        next = seg.endDistance
        lastWaypointIndex = seg.index
      }
    }

    if (next >= geometry.totalMeters) {
      if (plan.loop && (plan.loopCount <= 0 || laps + 1 < plan.loopCount)) {
        laps += 1
        lastWaypointIndex = -1
        distanceMeters = 0.0
      } else {
        distanceMeters = geometry.totalMeters
        finished = true
        return currentSample(waiting = false)
      }
    } else {
      distanceMeters = next
    }
    return currentSample(waiting = dwellRemaining > 0.0)
  }

  fun current(): RouteSample = currentSample(waiting = dwellRemaining > 0.0)

  fun seek(distance: Double) {
    distanceMeters = distance.coerceIn(0.0, geometry.totalMeters)
    finished = false
    lastWaypointIndex = geometry.segments.indexOfFirst { distanceMeters < it.endDistance } - 1
    dwellRemaining = 0.0
  }

  fun seekToWaypoint(index: Int) {
    seek(geometry.distanceOfWaypoint(index))
  }

  private fun currentSample(waiting: Boolean): RouteSample {
    val sample = geometry.sampleAt(distanceMeters)
    return sample.copy(
        speedMps = if (paused || waiting) 0.0 else speedMps,
        waiting = waiting,
        finished = finished,
    )
  }

  /** Smooth pseudo random speed variation in [-12%, +12%]. */
  private fun naturalMultiplier(time: Double): Double {
    noisePhase += 0.01
    val a = sin(time * 0.21 + noisePhase) * 0.06
    val b = sin(time * 0.07 + 1.7) * 0.045
    val c = sin(time * 0.53 + 3.1) * 0.02
    return (1.0 + a + b + c).coerceIn(0.82, 1.18)
  }

  companion object {
    /** Builds a dense polyline for map preview / total length. */
    fun preview(plan: RoutePlan, stepMeters: Double = 5.0): List<GeoPoint> {
      val geometry = RouteGeometry(plan)
      if (geometry.segments.isEmpty()) return plan.points.map { it.point() }
      val out = ArrayList<GeoPoint>()
      var d = 0.0
      while (d <= geometry.totalMeters) {
        out += geometry.sampleAt(d).point
        d += stepMeters
      }
      geometry.sampleAt(geometry.totalMeters).let { out += it.point }
      return out
    }

    fun totalMeters(points: List<Waypoint>): Double {
      var total = 0.0
      for (i in 0 until max(0, points.size - 1)) {
        total += points[i].point().distanceTo(points[i + 1].point())
      }
      return total
    }

    /** Estimated duration for the plan in seconds (excluding dwell). */
    fun estimatedSeconds(plan: RoutePlan): Double {
      val geometry = RouteGeometry(plan)
      val dwell = plan.points.sumOf { it.dwellSeconds }
      val travel = if (plan.speedMps > 0.1) geometry.totalMeters / plan.speedMps else 0.0
      val perLap = travel + dwell
      val laps = if (plan.loop && plan.loopCount > 0) plan.loopCount else 1
      return perLap * laps
    }
  }
}

/** Smoothly interpolated "joystick" movement used by the joystick route mode. */
class JoystickMover(start: GeoPoint) {
  var position: GeoPoint = start
    private set

  var bearing: Float = 0f
    private set

  private var speed = 0.0

  fun update(dt: Double, targetSpeed: Double, targetBearing: Float): GeoPoint {
    val maxAccel = 2.4
    speed =
        when {
          speed < targetSpeed -> min(targetSpeed, speed + maxAccel * dt)
          speed > targetSpeed -> max(targetSpeed, speed - maxAccel * dt)
          else -> targetSpeed
        }
    bearing = lerpAngle(bearing, targetBearing, (dt * 3.0).coerceIn(0.0, 1.0))
    if (speed > 0.01) {
      position = position.offset(speed * dt, bearing.toDouble())
    }
    return position
  }

  fun relocate(point: GeoPoint) {
    position = point
    speed = 0.0
  }

  fun currentSpeed(): Double = speed

  private fun lerpAngle(from: Float, to: Float, ratio: Double): Float {
    var delta = (to - from + 540f) % 360f - 180f
    delta *= ratio.toFloat()
    return (from + delta + 360f) % 360f
  }
}

/**
 * Generates a running track (stadium / oval) around a centre point, with optional irregularity so
 * that successive laps do not look machine made.
 */
object RunwayGenerator {

  fun generate(
      centre: GeoPoint,
      radiusMeters: Double,
      rotationDegrees: Double,
      laps: Int,
      irregularity: Double = 0.15,
      points: Int = 48,
      seed: Long = System.nanoTime(),
  ): List<Waypoint> {
    val random = java.util.Random(seed)
    val wobble = DoubleArray(4) { (random.nextDouble() - 0.5) * irregularity }
    val result = ArrayList<Waypoint>(points + 1)
    val rot = Math.toRadians(rotationDegrees)
    for (i in 0 until points) {
      val t = i.toDouble() / points * Math.PI * 2
      // Ellipse with a slight "kink" so it resembles a real running track.
      val r =
          radiusMeters *
              (1.0 + 0.25 * cos(2 * t)) *
              (1.0 + wobble[0] * sin(3 * t + wobble[1]) + wobble[2] * sin(5 * t))
      val x = r * cos(t)
      val y = r * sin(t)
      val rx = x * cos(rot) - y * sin(rot)
      val ry = x * sin(rot) + y * cos(rot)
      val point = centre.offset(Math.hypot(rx, ry), Math.toDegrees(Math.atan2(ry, rx)))
      result += Waypoint(point.latitude, point.longitude, "跑道 $i", 0.0)
    }
    result += result.first().copy(name = "终点")
    @Suppress("UNUSED_VARIABLE") val unused = laps
    return result
  }
}

/** Simple exponential smoothing used for live "follow" mode. */
class FollowSmoother(private val alpha: Double = 0.35) {
  private var current: GeoPoint? = null

  fun push(point: GeoPoint): GeoPoint {
    val prev = current
    current =
        if (prev == null) point
        else
            GeoPoint(
                prev.latitude + (point.latitude - prev.latitude) * alpha,
                prev.longitude + (point.longitude - prev.longitude) * alpha,
            )
    return current!!
  }

  fun reset() {
    current = null
  }
}

/** Cheap deterministic jitter generator for realistic signal / location noise. */
class Jitter(seed: Long = 0L) {
  private val random = java.util.Random(seed)

  fun nextGaussian(scale: Double): Double = random.nextGaussian() * scale

  fun offsetMeters(point: GeoPoint, radiusMeters: Double): GeoPoint {
    if (radiusMeters <= 0.0) return point
    val distance = Math.sqrt(random.nextDouble()) * radiusMeters
    val bearing = random.nextDouble() * 360.0
    return point.offset(distance, bearing)
  }

  fun signalDbm(base: Int, amplitude: Int = 3): Int =
      base + (random.nextGaussian() * amplitude).toInt().coerceIn(-2, 2)

  fun stableDouble(base: Double, amplitude: Double): Double =
      base + random.nextGaussian() * amplitude * exp(-random.nextDouble())
}
