package com.locationinfo.app.data

import com.locationinfo.app.core.model.ConfigKeys
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.util.quietly
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** In-app runtime log shown in the `运行日志` screen and dumped by `导出日志`. */
object AppLog {

  private const val MAX_LINES = 400
  private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

  /**
   * 单行日志：`id` 是单调递增的稳定标识。
   *
   * 列表按 id 做 key 后，新行插到最前面时旧行不会被当成"内容变了"而重建 （纯字符串列表只能按 index 复用，每加一行所有可见行都会换一遍，滚动位置和动画都会抖）。
   */
  data class Line(val id: Long, val text: String)

  private val nextId = AtomicLong(1)
  private val _lines = MutableStateFlow<List<Line>>(emptyList())
  val lines: StateFlow<List<Line>> = _lines.asStateFlow()

  private val _tick = MutableStateFlow(SimTick())
  val tick: StateFlow<SimTick> = _tick.asStateFlow()

  fun add(tag: String, message: String) {
    val line = "${formatter.format(Date())} [$tag] $message"
    // 同时写 logcat，便于用 adb 排查（应用内日志仍保留）
    quietly { android.util.Log.i("LocationInfoApp", line) }
    _lines.value = (_lines.value + Line(nextId.getAndIncrement(), line)).takeLast(MAX_LINES)
  }

  fun updateTick(tick: SimTick) {
    _tick.value = tick
  }

  fun clear() {
    _lines.value = emptyList()
  }

  fun export(): String =
      _lines.value.joinToString("\n") { it.text } +
          "\n\n--- tick ---\n" +
          AppJsonCompat.encodeTick(_tick.value)

  /** Keeps JSON encoding in one place without leaking kotlinx types into the log module. */
  private object AppJsonCompat {
    fun encodeTick(tick: SimTick): String =
        runCatching {
              com.locationinfo.app.core.model.AppJson.encodeToString(SimTick.serializer(), tick)
            }
            .getOrDefault("")
  }

  @Suppress("unused") private val configKey = ConfigKeys.LOG
}
