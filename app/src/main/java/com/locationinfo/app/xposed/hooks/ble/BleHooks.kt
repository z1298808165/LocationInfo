package com.locationinfo.app.xposed.hooks.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.os.Handler
import android.os.Looper
import com.locationinfo.app.core.ble.BleFactory
import com.locationinfo.app.core.model.BleDevice
import com.locationinfo.app.core.model.BleProfile
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.core.route.Jitter
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.engine.HookEngine
import com.locationinfo.app.xposed.engine.HookPlan
import com.locationinfo.app.xposed.engine.HookSurface
import com.locationinfo.app.xposed.util.Reflect
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 蓝牙 / BLE 模拟 Hook。
 *
 * 生效条件：`config.ble.enabled && ModuleState.isPlaying() && ModuleState.isTargetProcess()`， 每个 hook
 * 第一行判断，未生效时立即 `chain.proceed()`。
 *
 * 覆盖范围：
 * - `BluetoothAdapter.isEnabled()` → true；`getState()` → STATE_ON
 * - `BluetoothAdapter.getBondedDevices()` → 合成「已配对」集合
 * - `BluetoothDevice.getName()/getAlias()/getBluetoothClass()/getType()/getBondState()` → 按 MAC
 *   地址匹配模板（MAC 本身不改，`getAddress()` 返回真实值）
 * - `BluetoothLeScanner.startScan(...)` → 接管扫描，每 1.5s 向 ScanCallback 投递合成结果； `stopScan(...)` 停止投递
 *
 * 为什么 `getAddress()` 不 Hook：模板匹配需要「原值」做 key。如果连地址都改了，就再也无法把 真实的 BluetoothDevice 对象映射回模板了；而且应用侧对 MAC
 * 的校验最严格，保持原值最安全。
 */
object BleHooks {

  /** 合成扫描结果的投递间隔（毫秒）。 */
  private const val SCAN_INTERVAL_MS = 1500L

  private val sessions = ConcurrentHashMap<Any, ScanSession>()

  private val deviceGetterLogged = AtomicBoolean(false)

  // -----------------------------------------------------------------------
  // 安装
  // -----------------------------------------------------------------------

  fun install(ctx: HookContext) {
    try {
      ctx.ensureHiddenApi()
      val report = HookEngine.install(ctx, listOf(plan(ctx)))
      ctx.log("BleHooks: ${report.installed} 个方法（adapter/device getter/scanner）")
    } catch (t: Throwable) {
      ctx.warn("BleHooks 安装异常", t)
    }
  }

  /** 声明本 Surface 的所有 Hook；安装由 [HookEngine] 统一完成。 */
  fun plan(ctx: HookContext): HookPlan {
    val deviceGetters: List<Pair<String, (BleDevice) -> Any?>> =
        listOf(
            "getName" to { device -> device.name },
            "getAlias" to { device -> device.name.takeIf { it.isNotBlank() } },
            "getBluetoothClass" to { device -> BleFactory.buildBluetoothClass(device) },
            "getType" to { device -> device.deviceType },
            "getBondState" to
                { device ->
                  if (device.bonded) BluetoothDevice.BOND_BONDED else BluetoothDevice.BOND_NONE
                },
        )
    return HookPlan(HookSurface.BLE, ctx).apply {
      on("android.bluetooth.BluetoothAdapter", "isEnabled", "adapter.isEnabled") { chain ->
        if (!bleActive()) chain.proceed() else true
      }
      on("android.bluetooth.BluetoothAdapter", "getState", "adapter.getState") { chain ->
        if (!bleActive()) chain.proceed() else BluetoothAdapter.STATE_ON
      }
      on("android.bluetooth.BluetoothAdapter", "getBondedDevices", "adapter.bondedDevices") { chain
        ->
        onBondedDevices(chain)
      }
      for ((name, producer) in deviceGetters) {
        on("android.bluetooth.BluetoothDevice", name, "device.$name") { chain ->
          if (!bleActive()) {
            chain.proceed()
          } else {
            val template = templateOf(chain)
            val value = if (template == null) null else producer(template)
            if (value != null) value else chain.proceed()
          }
        }
      }
      // 只有带 ScanCallback 的重载能投递合成结果，PendingIntent 变体放行
      val hasCallback: (java.lang.reflect.Method) -> Boolean = { m ->
        m.parameterTypes.any { ScanCallback::class.java.isAssignableFrom(it) }
      }
      on(
          "android.bluetooth.le.BluetoothLeScanner",
          "startScan",
          "scanner.startScan",
          accept = hasCallback,
      ) { chain ->
        onStartScan(chain)
      }
      on(
          "android.bluetooth.le.BluetoothLeScanner",
          "stopScan",
          "scanner.stopScan",
          accept = hasCallback,
      ) { chain ->
        onStopScan(chain)
      }
    }
  }

  // -----------------------------------------------------------------------
  // 模板读取
  // -----------------------------------------------------------------------

  private fun profile(): BleProfile? = ModuleState.config.activeBleProfile(ModuleState.packageName)

  private fun deviceFor(address: String?): BleDevice? {
    if (address.isNullOrEmpty()) return null
    val devices = profile()?.devices ?: return null
    return devices.firstOrNull { it.address.equals(address, ignoreCase = true) }
  }

  /**
   * 取 [BluetoothDevice] 的真实 MAC 地址。
   *
   * 优先读私有字段 `mAddress`（不经过任何 Hook，最干净）；读不到再调用 getAddress() ——因为我们没有 Hook getAddress()，这里不会递归。
   */
  private fun addressOf(device: BluetoothDevice): String? {
    val field = Reflect.getField(device, "mAddress") as? String
    if (!field.isNullOrEmpty()) return field
    return try {
      device.address
    } catch (t: Throwable) {
      null
    }
  }

  // -----------------------------------------------------------------------
  // BluetoothAdapter
  // -----------------------------------------------------------------------

  /**
   * 合成「已配对设备」集合。
   *
   * 模板里存在 bonded 设备时完全替换真实集合（这就是模拟的目的）；构造失败 / 模板为空时 返回真实值，保证不会出现「一个设备都看不到」的异常状态。
   */
  private fun onBondedDevices(chain: XposedInterface.Chain): Any? {
    if (!bleActive()) return chain.proceed()
    val devices = profile()?.devices?.filter { it.bonded } ?: return chain.proceed()
    if (devices.isEmpty()) return chain.proceed()

    val synthetic = ArrayList<BluetoothDevice>(devices.size)
    for (device in devices) {
      BleFactory.buildBluetoothDevice(device)?.let { synthetic += it }
    }
    if (synthetic.isEmpty()) return chain.proceed()

    val out = LinkedHashSet<BluetoothDevice>(synthetic.size)
    out.addAll(synthetic)
    return out
  }

  // -----------------------------------------------------------------------
  // BluetoothDevice getter
  // -----------------------------------------------------------------------

  /** 从 hook 的 this 对象反查模板；不做任何接管时返回 null。 */
  private fun templateOf(chain: XposedInterface.Chain): BleDevice? {
    if (!bleActive()) return null
    val device =
        try {
          chain.thisObject as? BluetoothDevice
        } catch (t: Throwable) {
          null
        } ?: return null
    return deviceFor(addressOf(device))
  }

  // -----------------------------------------------------------------------
  // BluetoothLeScanner
  // -----------------------------------------------------------------------

  private fun onStartScan(chain: XposedInterface.Chain): Any? {
    // 第一行判断生效条件，未生效时立即放行真实实现
    if (!bleActive()) return proceedSafely(chain)
    // 没有回调对象（PendingIntent 变体）无法投递合成结果，原样放行
    val callback = callbackOf(chain) ?: return proceedSafely(chain)

    // 保留真实扫描时调用原方法，真实设备继续由系统回调送达；
    // 不保留时故意不调用 —— 阻断真实硬件扫描，只投递合成设备。
    if (ModuleState.config.ble.keepRealScanResults) proceedSafely(chain)

    if (!hasScanResultCallback(callback)) {
      XLog.w("ble", "ScanCallback 没有 onScanResult(int, ScanResult)，跳过投递")
      return null
    }

    // 同一个 callback 重复 startScan 时先停旧的，避免定时器叠加
    sessions.remove(callback)?.stop()
    val session = ScanSession(callback) { stoppedCallback -> sessions.remove(stoppedCallback) }
    sessions[callback] = session
    session.start()
    return null
  }

  private fun onStopScan(chain: XposedInterface.Chain): Any? {
    val callback = callbackOf(chain)
    if (callback != null) sessions.remove(callback)?.stop()
    return proceedSafely(chain)
  }

  private fun callbackOf(chain: XposedInterface.Chain): Any? =
      try {
        chain.args.firstOrNull { it is ScanCallback }
      } catch (t: Throwable) {
        null
      }

  private fun hasScanResultCallback(callback: Any): Boolean =
      Reflect.allMethods(callback.javaClass).any {
        it.name == "onScanResult" && it.parameterTypes.size == 2
      }

  private fun proceedSafely(chain: XposedInterface.Chain): Any? =
      try {
        chain.proceed()
      } catch (t: Throwable) {
        XLog.w("ble", "proceed 失败：${t.javaClass.simpleName}")
        null
      }

  /**
   * 一个 startScan 会话：主线程 Handler 每 [SCAN_INTERVAL_MS] 毫秒把当前模板里的设备 重新构造成
   * [android.bluetooth.le.ScanResult] 投递给回调（RSSI 每次微抖）。
   *
   * 停止条件：stopScan 被调用，或配置不再生效（停止播放 / 关闭开关 / 切出作用域）。
   */
  private class ScanSession(private val callback: Any, private val onFinished: (Any) -> Unit) {
    private val jitter = Jitter(System.nanoTime())
    private val handler: Handler? =
        try {
          Handler(Looper.getMainLooper())
        } catch (t: Throwable) {
          null
        }

    @Volatile private var stopped = false

    private val tick =
        object : Runnable {
          override fun run() {
            if (stopped) return
            if (!bleActive()) {
              stop()
              return
            }
            deliver()
            if (!stopped) handler?.postDelayed(this, SCAN_INTERVAL_MS)
          }
        }

    fun start() {
      if (handler == null) {
        XLog.w("ble", "无法创建主线程 Handler，BLE 扫描结果不会被投递")
        return
      }
      handler.post(tick)
    }

    fun stop() {
      if (stopped) return
      stopped = true
      try {
        handler?.removeCallbacks(tick)
      } catch (t: Throwable) {}
      onFinished(callback)
    }

    private fun deliver() {
      val devices = ModuleState.config.activeBleProfile(ModuleState.packageName)?.devices ?: return
      for (device in devices) {
        if (stopped) return
        val jittered = device.copy(rssi = jitter.signalDbm(device.rssi, 3))
        val result = BleFactory.buildScanResult(jittered) ?: continue
        // ScanCallback.onScanResult(int callbackType, ScanResult result)
        Reflect.callByName(callback, "onScanResult", ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result)
      }
    }
  }
}

/** 蓝牙模拟的生效条件，Hook 与定时投递共用。 */
private fun bleActive(): Boolean = ModuleState.featureEnabled(SimFeature.BLE)
