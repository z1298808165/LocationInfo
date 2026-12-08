@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // 开发者选项的 mock provider 只有这套老 API；回调签名也要跟着老接口写

package com.locationinfo.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.model.LocationFix
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.data.AppLog

/**
 * Drives the Android developer-options mock providers (mode
 * [com.locationinfo.app.core.model.RunMode.MOCK_PROVIDER]) and also provides the "follow real
 * location" source for route simulation.
 */
class MockLocationController(private val context: Context) {

  private val locationManager: LocationManager? =
      context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

  private var added = false
  private var followListener: LocationListener? = null

  @Volatile
  var lastRealFix: LocationFix? = null
    private set

  fun isMockApp(): Boolean =
      runCatching {
            val appOps =
                context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                    ?: return false
            val mode =
                appOps.unsafeCheckOpNoThrow(
                    android.app.AppOpsManager.OPSTR_MOCK_LOCATION,
                    android.os.Process.myUid(),
                    context.packageName,
                )
            mode == android.app.AppOpsManager.MODE_ALLOWED
          }
          .getOrDefault(false)

  fun startMockProvider(): Boolean {
    val lm = locationManager ?: return false
    if (added) return true
    return try {
      val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
      for (provider in providers) {
        quietly {
          lm.addTestProvider(
              provider,
              false,
              false,
              false,
              false,
              true,
              true,
              true,
              android.location.provider.ProviderProperties.POWER_USAGE_LOW,
              android.location.provider.ProviderProperties.ACCURACY_FINE,
          )
        }
        quietly { lm.setTestProviderEnabled(provider, true) }
      }
      added = true
      AppLog.add("Mock", "已注册模拟位置 Provider")
      true
    } catch (t: Throwable) {
      AppLog.add("Mock", "注册失败：${t.javaClass.simpleName}（请在开发者选项中选择本应用为模拟位置应用）")
      false
    }
  }

  @SuppressLint("MissingPermission")
  fun push(fix: LocationFix) {
    val lm = locationManager ?: return
    if (!added) return
    val now = SystemClock.elapsedRealtimeNanos()
    for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
      try {
        val location =
            Location(provider).apply {
              latitude = fix.latitude
              longitude = fix.longitude
              altitude = fix.altitude
              accuracy = fix.accuracy
              speed = fix.speed
              bearing = fix.bearing
              time = if (fix.timeMillis == 0L) System.currentTimeMillis() else fix.timeMillis
              elapsedRealtimeNanos =
                  if (fix.elapsedRealtimeNanos == 0L) now else fix.elapsedRealtimeNanos
              if (android.os.Build.VERSION.SDK_INT >= 26) {
                verticalAccuracyMeters = fix.verticalAccuracy
                speedAccuracyMetersPerSecond = fix.speedAccuracy
                bearingAccuracyDegrees = fix.bearingAccuracy
              }
              lm.setTestProviderLocation(provider, this)
            }
        @Suppress("UNUSED_VARIABLE") val unused = location
      } catch (_: Throwable) {}
    }
  }

  fun stopMockProvider() {
    val lm = locationManager ?: return
    if (!added) return
    for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
      quietly { lm.setTestProviderEnabled(provider, false) }
      quietly { lm.removeTestProvider(provider) }
    }
    added = false
    AppLog.add("Mock", "模拟位置 Provider 已移除")
  }

  /** Subscribes to the device's real location, used by the "follow" route mode. */
  @SuppressLint("MissingPermission")
  fun startFollow(): Boolean {
    val lm = locationManager ?: return false
    if (
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
    ) {
      AppLog.add("Follow", "缺少定位权限，无法跟随真实位置")
      return false
    }
    if (followListener != null) return true
    val listener =
        object : LocationListener {
          override fun onLocationChanged(location: Location) {
            lastRealFix =
                LocationFix(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    altitude = location.altitude,
                    accuracy = location.accuracy,
                    speed = location.speed,
                    bearing = location.bearing,
                    timeMillis = location.time,
                    elapsedRealtimeNanos = location.elapsedRealtimeNanos,
                )
          }

          override fun onProviderEnabled(provider: String) {}

          override fun onProviderDisabled(provider: String) {}

          override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
    return try {
      lm.requestLocationUpdates(
          LocationManager.GPS_PROVIDER,
          1000L,
          0f,
          listener,
          Looper.getMainLooper(),
      )
      lm.requestLocationUpdates(
          LocationManager.NETWORK_PROVIDER,
          1000L,
          0f,
          listener,
          Looper.getMainLooper(),
      )
      followListener = listener
      AppLog.add("Follow", "开始跟随真实定位")
      true
    } catch (t: Throwable) {
      AppLog.add("Follow", "跟随失败：${t.javaClass.simpleName}")
      false
    }
  }

  @SuppressLint("MissingPermission")
  fun stopFollow() {
    val lm = locationManager ?: return
    followListener?.let { quietly { lm.removeUpdates(it) } }
    followListener = null
    lastRealFix = null
  }

  fun realPointOrNull(): GeoPoint? = lastRealFix?.let { GeoPoint(it.latitude, it.longitude) }
}
