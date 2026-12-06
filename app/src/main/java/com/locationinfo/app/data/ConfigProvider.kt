package com.locationinfo.app.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.AppJson
import com.locationinfo.app.core.model.ConfigKeys
import com.locationinfo.app.core.model.SimTick

/**
 * Read-only bridge for injected processes.
 *
 * LSPosed remote preferences are only read once when a target process starts; already running
 * processes do not receive later changes on every ROM. Hooks therefore pull a snapshot from this
 * provider (at most once per second per process) so that toggling Wi-Fi / cellular / NFC or moving
 * the fake position takes effect immediately, without restarting the target app.
 *
 * The exposed data is exactly what the hooks need and contains nothing sensitive: the fake
 * location, the simulation profiles and the scope list.
 */
class ConfigProvider : ContentProvider() {

  override fun onCreate(): Boolean = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
      when (method) {
        METHOD_SNAPSHOT -> snapshot()
        else -> super.call(method, arg, extras)
      }

  private fun snapshot(): Bundle {
    val config = AppStore.config.value
    val tick = AppLog.tick.value
    return Bundle().apply {
      putString(
          KEY_CONFIG,
          runCatching { AppJson.encodeToString(AppConfig.serializer(), config) }.getOrDefault(""),
      )
      putString(
          KEY_TICK,
          runCatching { AppJson.encodeToString(SimTick.serializer(), tick) }.getOrDefault(""),
      )
      putLong("timestamp", System.currentTimeMillis())
    }
  }

  override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

  override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
  ): Int = 0

  companion object {
    const val AUTHORITY = "com.locationinfo.app.config"
    const val METHOD_SNAPSHOT = "snapshot"
    const val KEY_CONFIG = "config"
    const val KEY_TICK = "tick"

    val URI: Uri = Uri.parse("content://$AUTHORITY")

    @Suppress("unused") private val group = ConfigKeys.GROUP
  }
}
