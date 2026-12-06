package com.locationinfo.app.data

import android.content.Context
import android.content.SharedPreferences
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.AppJson
import com.locationinfo.app.core.model.LocationParams
import com.locationinfo.app.core.model.RunMode
import com.locationinfo.app.core.model.SimTick
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for the manager UI.
 *
 * Every mutation is persisted locally (so the UI survives restarts) and mirrored into the remote
 * preference group consumed by the hooks.
 */
object AppStore {

  private const val LOCAL_PREFS = "locationinfo_config"
  private const val KEY_CONFIG = "config"

  private lateinit var prefs: SharedPreferences

  private val _config = MutableStateFlow(AppConfig())
  val config: StateFlow<AppConfig> = _config.asStateFlow()

  private val _joystick = MutableStateFlow(JoystickInput())
  val joystick: StateFlow<JoystickInput> = _joystick.asStateFlow()

  private val _running = MutableStateFlow(false)
  val running: StateFlow<Boolean> = _running.asStateFlow()

  @Volatile
  var initialized: Boolean = false
    private set

  fun init(context: Context) {
    if (initialized) return
    prefs = context.applicationContext.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
    val loaded =
        prefs.getString(KEY_CONFIG, null)?.let { raw ->
          runCatching { AppJson.decodeFromString(AppConfig.serializer(), raw) }.getOrNull()
        } ?: AppConfig()
    _config.value = loaded
    initialized = true
    RemoteBridge.init(context)
    publish()
    AppLog.add("Store", "配置已加载：模式=${loaded.mode.label} 作用域=${loaded.scope.packages.size}")
  }

  fun update(transform: (AppConfig) -> AppConfig) {
    val newValue = transform(_config.value).copy(updatedAt = System.currentTimeMillis())
    _config.value = newValue
    persist(newValue)
    publish()
  }

  /** Updates the in-memory value without publishing (used while dragging sliders). */
  fun preview(transform: (AppConfig) -> AppConfig) {
    _config.value = transform(_config.value)
  }

  fun setLocationParams(params: LocationParams) = update { it.copy(location = params) }

  fun setMode(mode: RunMode) = update { it.copy(mode = mode) }

  fun setPlaying(playing: Boolean) = update { it.copy(playing = playing) }

  fun setJoystick(input: JoystickInput) {
    _joystick.value = input
  }

  fun setRunning(running: Boolean) {
    _running.value = running
  }

  fun publish() {
    val json =
        runCatching { AppJson.encodeToString(AppConfig.serializer(), _config.value) }.getOrNull()
            ?: return
    RemoteBridge.publishConfig(json)
  }

  fun publishTick(tick: SimTick) {
    val json =
        runCatching { AppJson.encodeToString(SimTick.serializer(), tick) }.getOrNull() ?: return
    RemoteBridge.publishTick(json)
    AppLog.updateTick(tick)
  }

  fun persistNow() = persist(_config.value)

  private fun persist(config: AppConfig) {
    if (!::prefs.isInitialized) return
    runCatching {
      prefs
          .edit()
          .putString(KEY_CONFIG, AppJson.encodeToString(AppConfig.serializer(), config))
          .apply()
    }
  }

  fun newId(): String = UUID.randomUUID().toString().take(8)
}

/** Live joystick input produced by the map screen. */
data class JoystickInput(
    val active: Boolean = false,
    val bearing: Float = 0f,
    val speedMps: Double = 1.4,
)
