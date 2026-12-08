@file:Suppress("DEPRECATION") // 要模拟的正是系统已废弃、但目标应用仍在读的那套 API

package com.locationinfo.app.core.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.SystemClock
import com.locationinfo.app.core.model.BleDevice
import com.locationinfo.app.core.model.BleProfile
import com.locationinfo.app.xposed.util.Reflect
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * 纯数据工厂：把模板（[BleDevice]）转换成系统对象（[ScanRecord] / [ScanResult] / [BluetoothDevice] /
 * [BluetoothClass]）。
 *
 * 关键点（都在 [buildScanRecord] 的注释里展开）：
 * - `ScanRecord.parseFromBytes(byte[])` 是 public static，但不在 SDK 桩里（@UnsupportedAppUsage）， 所以只能反射调用；
 * - `ScanResult(BluetoothDevice, ScanRecord, int, long)` 是公开构造，可以直接 new；
 * - `BluetoothAdapter.getRemoteDevice(String)` 是公开 API，不需要配对、不需要蓝牙开启， 只校验 MAC 格式，是拿到
 *   `BluetoothDevice` 最省事的办法。
 */
object BleFactory {

  /** 传统广播（legacy advertising）单个包的硬上限。 */
  private const val MAX_LEGACY_ADV_BYTES = 31

  // BLE 广播 AD 结构类型（Bluetooth Core Spec, Supplement to the Bluetooth Core Spec, Part A）
  private const val AD_FLAGS = 0x01
  private const val AD_SERVICE_UUID16_COMPLETE = 0x03
  private const val AD_SERVICE_UUID128_COMPLETE = 0x07
  private const val AD_LOCAL_NAME_COMPLETE = 0x09
  private const val AD_TX_POWER = 0x0A
  private const val AD_MANUFACTURER_SPECIFIC = 0xFF

  /** LE 通用可发现（bit1）+ 不支持 BR/EDR（bit2），BLE 外设最常见的 flags 值。 */
  private const val FLAGS_LE_GENERAL_DISCOVERABLE = 0x06

  /** 蓝牙 SIG 基础 UUID 的后半段，用来把 16/32-bit UUID 认出来。 */
  private const val BLUETOOTH_BASE_UUID_SUFFIX = "-0000-1000-8000-00805F9B34FB"

  // -----------------------------------------------------------------------
  // ScanRecord
  // -----------------------------------------------------------------------

  /**
   * 拼装广播字节并解析成 [ScanRecord]。
   *
   * 字节构造策略：按「重要程度」依次写入 AD 结构，写满 31 字节就停：
   * 1. Flags（0x01，1 字节 0x06）
   * 2. Complete Local Name（0x09，UTF-8，超长按 26 字节截断）
   * 3. TX Power Level（0x0A，1 字节有符号）
   * 4. Manufacturer Specific Data（0xFF，2 字节小端 company id + 数据）
   * 5. 16-bit Service UUIDs（0x03，每个 2 字节，小端）
   * 6. 128-bit Service UUIDs（0x07，每个 16 字节，小端 = 文本顺序反转）
   *
   * 每个 AD 结构都是 `[长度][类型][数据…]`，长度字段包含类型字节本身。 `parseFromBytes` 内部对畸形数据有
   * try-catch，会退化成「只有原始字节」的记录，不会抛异常。
   */
  fun buildScanRecord(device: BleDevice): ScanRecord? {
    val bytes = buildAdvertisingBytes(device)
    if (bytes.isEmpty()) return null
    // parseFromBytes 不在 SDK 桩里，必须反射；失败时只能降级为「无广播内容」
    return try {
      val parsed = Reflect.callStatic(ScanRecord::class.java, "parseFromBytes", bytes)
      parsed as? ScanRecord
    } catch (t: Throwable) {
      null
    }
  }

  /** 生成符合 BLE 传统广播格式的字节数组（≤31 字节）。 */
  fun buildAdvertisingBytes(device: BleDevice): ByteArray {
    val writer = AdWriter()

    writer.add(AD_FLAGS, byteArrayOf(FLAGS_LE_GENERAL_DISCOVERABLE.toByte()))

    val nameBytes = device.name.toByteArray(StandardCharsets.UTF_8)
    if (nameBytes.isNotEmpty()) {
      // 名称太长会挤掉后面的厂商数据，26 字节是常见设备的惯例
      writer.add(
          AD_LOCAL_NAME_COMPLETE,
          if (nameBytes.size > 26) nameBytes.copyOf(26) else nameBytes,
      )
    }

    writer.add(AD_TX_POWER, byteArrayOf(device.txPower.toByte()))

    // 厂商自定义数据：company id 小端 + 数据体
    val manufacturer = ByteArrayOutputStream(16)
    manufacturer.write(device.manufacturerId and 0xFF)
    manufacturer.write((device.manufacturerId shr 8) and 0xFF)
    val payload = device.manufacturerData.hexToBytes()
    if (payload.isEmpty()) {
      // 没有提供数据时补两字节占位，避免出现「只有 company id」的空厂商字段
      manufacturer.write(0x02)
      manufacturer.write(0x15)
    } else {
      manufacturer.write(payload)
    }
    writer.add(AD_MANUFACTURER_SPECIFIC, manufacturer.toByteArray())

    // 服务 UUID：16-bit 与 128-bit 分开成两个 AD 结构
    val uuid16 = ByteArrayOutputStream(8)
    val uuid128 = ByteArrayOutputStream(32)
    for (raw in device.serviceUuids) {
      val uuid = parseUuid(raw) ?: continue
      val asShort = shortUuidValue(uuid)
      if (asShort != null) {
        uuid16.write(asShort and 0xFF)
        uuid16.write((asShort shr 8) and 0xFF)
      } else {
        uuid128.write(uuidToLittleEndian(uuid))
      }
    }
    if (uuid16.size() > 0) writer.add(AD_SERVICE_UUID16_COMPLETE, uuid16.toByteArray())
    if (uuid128.size() > 0) writer.add(AD_SERVICE_UUID128_COMPLETE, uuid128.toByteArray())

    return writer.toByteArray()
  }

  /** 逐个 AD 结构写入，超出 31 字节预算后丢弃剩余内容。 */
  private class AdWriter {
    private val buffer = ByteArrayOutputStream(MAX_LEGACY_ADV_BYTES)
    private var overflowed = false

    fun add(type: Int, payload: ByteArray) {
      if (overflowed || payload.isEmpty()) return
      val lengthField = payload.size + 1 // 长度字段本身包含 AD Type
      if (lengthField > 0xFF) return
      if (buffer.size() + lengthField + 1 > MAX_LEGACY_ADV_BYTES) {
        overflowed = true
        return
      }
      buffer.write(lengthField)
      buffer.write(type)
      buffer.write(payload)
    }

    fun toByteArray(): ByteArray = buffer.toByteArray()
  }

  /** 解析 UUID 文本，非法则返回 null。 */
  fun parseUuid(raw: String): UUID? =
      try {
        val text = raw.trim()
        if (text.isEmpty()) null else UUID.fromString(text)
      } catch (t: Throwable) {
        null
      }

  /**
   * 16-bit UUID 判定：形如 `0000FFF0-0000-1000-8000-00805F9B34FB` 的蓝牙基础 UUID， 返回其 16 位值（0xFFF0）；否则返回
   * null（按 128-bit 处理）。 用字符串比较而不是位运算，避免基础 UUID 常量的符号问题。
   */
  fun shortUuidValue(uuid: UUID): Int? {
    val text = uuid.toString()
    if (!text.endsWith(BLUETOOTH_BASE_UUID_SUFFIX, ignoreCase = true)) return null
    val head = text.substring(0, 8)
    if (!head.startsWith("0000")) return null
    return head.substring(4, 8).toIntOrNull(16)
  }

  /** 蓝牙广播里的 128-bit UUID 是小端（相对 UUID 文本顺序反转）。 */
  fun uuidToLittleEndian(uuid: UUID): ByteArray {
    val out = ByteArray(16)
    val lsb = uuid.leastSignificantBits
    val msb = uuid.mostSignificantBits
    for (i in 0 until 8) out[i] = (lsb ushr (8 * i)).toByte()
    for (i in 0 until 8) out[8 + i] = (msb ushr (8 * i)).toByte()
    return out
  }

  // -----------------------------------------------------------------------
  // ScanResult
  // -----------------------------------------------------------------------

  /**
   * 构造一条 BLE 扫描结果。
   *
   * `context` 只用于取 [BluetoothManager]（部分 ROM 在无 Context 时拿不到 adapter）， 拿不到 adapter 时直接返回 null，由
   * Hook 侧放行真实数据。
   */
  fun buildScanResult(context: Context, device: BleDevice): ScanResult? =
      buildScanResult(adapterOf(context), device)

  /** 无 Context 版本：Hook 侧没有 Context，用 [BluetoothAdapter.getDefaultAdapter] 兜底。 */
  fun buildScanResult(device: BleDevice): ScanResult? = buildScanResult(adapterOrNull(), device)

  private fun buildScanResult(adapter: BluetoothAdapter?, device: BleDevice): ScanResult? {
    if (adapter == null) return null
    return try {
      // MAC 非法（比如少了冒号）会抛 IllegalArgumentException，必须吞掉
      val btDevice = adapter.getRemoteDevice(device.address)
      val record = buildScanRecord(device)
      val timestamp = SystemClock.elapsedRealtimeNanos()
      // 公开构造：ScanResult(BluetoothDevice, ScanRecord, int rssi, long timestampNanos)
      val result =
          try {
            ScanResult(btDevice, record, device.rssi, timestamp)
          } catch (t: Throwable) {
            Reflect.newReflectiveInstance(
                ScanResult::class.java,
                btDevice,
                record,
                device.rssi,
                timestamp,
            ) as? ScanResult
          }
      if (result != null) applyDeviceFlags(result, device)
      result
    } catch (t: Throwable) {
      null
    }
  }

  /** 把模板里的可连接属性写进 ScanResult 的私有字段（失败忽略）。 */
  private fun applyDeviceFlags(result: ScanResult, device: BleDevice) {
    Reflect.setField(result, "mConnectable", device.connectable)
    Reflect.setField(result, "mLegacy", true)
  }

  /** 批量构造扫描结果，构造失败的设备直接跳过。 */
  fun buildScanResults(context: Context?, profile: BleProfile): List<ScanResult> {
    val adapter = adapterOf(context)
    if (adapter == null) return emptyList()
    val out = ArrayList<ScanResult>(profile.devices.size)
    for (device in profile.devices) {
      buildScanResult(adapter, device)?.let { out += it }
    }
    return out
  }

  // -----------------------------------------------------------------------
  // BluetoothDevice / BluetoothClass
  // -----------------------------------------------------------------------

  /** 由 MAC 地址构造 [BluetoothDevice]（不需要配对、不需要蓝牙开启）。 */
  fun buildBluetoothDevice(device: BleDevice): BluetoothDevice? =
      try {
        adapterOrNull()?.getRemoteDevice(device.address)
      } catch (t: Throwable) {
        null
      }

  /**
   * 构造合成的 [BluetoothClass]。
   *
   * `BluetoothClass` 没有公开构造（`BluetoothClass(int)` 是包私有），只能反射； 构造成功后再补写一次 `mClass`，兼容「getter 直接读字段」的
   * ROM 实现。
   */
  fun buildBluetoothClass(device: BleDevice): BluetoothClass? {
    val clazz = BluetoothClass::class.java
    val instance =
        try {
          Reflect.newReflectiveInstance(clazz, device.deviceClass) as? BluetoothClass
        } catch (t: Throwable) {
          null
        } ?: return null
    Reflect.setField(instance, "mClass", device.deviceClass)
    return instance
  }

  fun adapterOrNull(): BluetoothAdapter? =
      try {
        BluetoothAdapter.getDefaultAdapter()
      } catch (t: Throwable) {
        null
      }

  fun adapterOf(context: Context?): BluetoothAdapter? =
      try {
        context?.getSystemService(BluetoothManager::class.java)?.adapter ?: adapterOrNull()
      } catch (t: Throwable) {
        adapterOrNull()
      }

  // -----------------------------------------------------------------------
  // 默认模板
  // -----------------------------------------------------------------------

  /** 默认蓝牙环境：耳机 / 手环 / 车机 / 信标 / 鼠标 / 音箱 共 6 个设备， 覆盖经典蓝牙（type=1）、低功耗（2）、双模（3），其中耳机与手环标记为已配对。 */
  fun defaultProfile(): BleProfile =
      BleProfile(
          id = "ble-default",
          name = "默认蓝牙环境",
          advertising = false,
          advertiseName = "LocationInfo",
          advertiseServiceUuid = "0000FFF0-0000-1000-8000-00805F9B34FB",
          devices =
              listOf(
                  BleDevice(
                      name = "AirPods Pro",
                      address = "7C:8D:9A:11:22:01",
                      rssi = -58,
                      deviceType = 2,
                      deviceClass = 0x00240404,
                      bonded = true,
                      connectable = true,
                      serviceUuids =
                          listOf(
                              "0000180F-0000-1000-8000-00805F9B34FB",
                              "0000180A-0000-1000-8000-00805F9B34FB",
                          ),
                      manufacturerId = 0x004C,
                      manufacturerData = "0215",
                      txPower = -6,
                  ),
                  BleDevice(
                      name = "Xiaomi Smart Band 8",
                      address = "C8:0F:10:00:00:02",
                      rssi = -66,
                      deviceType = 2,
                      deviceClass = 0x000000,
                      bonded = true,
                      connectable = true,
                      serviceUuids =
                          listOf(
                              "0000180D-0000-1000-8000-00805F9B34FB",
                              "0000FEE0-0000-1000-8000-00805F9B34FB",
                          ),
                      manufacturerId = 0x0157,
                      manufacturerData = "57010102",
                      txPower = -12,
                  ),
                  BleDevice(
                      name = "Tesla Model 3",
                      address = "3C:2E:F5:AA:BB:01",
                      rssi = -72,
                      deviceType = 3,
                      deviceClass = 0x00240400,
                      bonded = false,
                      connectable = true,
                      serviceUuids = listOf("0000FFF0-0000-1000-8000-00805F9B34FB"),
                      manufacturerId = 0x0059,
                      manufacturerData = "",
                      txPower = -8,
                  ),
                  BleDevice(
                      name = "iBeacon-3F2A",
                      address = "02:11:22:33:44:01",
                      rssi = -84,
                      deviceType = 2,
                      deviceClass = 0x000000,
                      bonded = false,
                      connectable = false,
                      serviceUuids = listOf("0000FE9A-0000-1000-8000-00805F9B34FB"),
                      manufacturerId = 0x004C,
                      manufacturerData = "0215AABBCCDD",
                      txPower = -20,
                  ),
                  BleDevice(
                      name = "MX Master 3S",
                      address = "5A:9B:22:33:44:02",
                      rssi = -63,
                      deviceType = 2,
                      deviceClass = 0x000580,
                      bonded = false,
                      connectable = true,
                      serviceUuids = listOf("00001812-0000-1000-8000-00805F9B34FB"),
                      manufacturerId = 0x046D,
                      manufacturerData = "0120",
                      txPower = -4,
                  ),
                  BleDevice(
                      name = "JBL Flip 6",
                      address = "00:1F:20:AA:BB:CC",
                      rssi = -70,
                      deviceType = 1,
                      deviceClass = 0x00240408,
                      bonded = false,
                      connectable = true,
                      serviceUuids = emptyList(),
                      manufacturerId = 0x000F,
                      manufacturerData = "0A0B",
                      txPower = 0,
                  ),
              ),
      )

  // -----------------------------------------------------------------------
  // 工具
  // -----------------------------------------------------------------------

  /** 十六进制字符串 → 字节数组；非法输入返回空数组（不抛异常）。 */
  fun String.hexToBytes(): ByteArray {
    val clean = filter { it.isLetterOrDigit() }
    if (clean.isEmpty() || clean.length % 2 != 0) return ByteArray(0)
    return ByteArray(clean.length / 2) { index ->
      clean.substring(index * 2, index * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
    }
  }
}
