package com.locationinfo.app.core.nfc

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.Tag
import android.os.Bundle
import com.locationinfo.app.core.model.NdefRecordSpec
import com.locationinfo.app.core.model.NfcProfile
import com.locationinfo.app.core.model.NfcTagSpec
import com.locationinfo.app.xposed.util.Reflect

/**
 * 伪造 NFC 对象（Tag / NdefMessage）的工厂。
 *
 * 这里记录几个 AOSP 事实，后面所有实现都建立在这几点上（android/nfc/Tag.java、tech/Ndef.java）：
 * 1. [Tag] 只有一个构造器： `Tag(byte[] id, int[] techList, Bundle[] techListExtras, int serviceHandle,
 *    INfcTag tagService)`。 它还有一个 `@hide public static Tag createMockTag(byte[] id, int[] techList,
 *    Bundle[] extras)`， 等价于 serviceHandle=0、tagService=null 的「mock tag」，正是模块需要的东西，所以作为首选路径。
 * 2. `techList` 必须是 TagTechnology 的 int 常量（NFC_A=1 … NDEF=6 …），字符串列表是由这些常量
 *    **反推**出来的（`generateTechStringList`），因此不能直接塞 String[]；而且未知常量会抛
 *    IllegalArgumentException。这里优先用系统自己的 `Tag.getTechCodesFromStrings(String[])` 做映射，保证和当前 ROM
 *    的常量表完全一致，失败才退回本地表。
 * 3. `Ndef.get(tag)` 依赖 techList 里有 NDEF=6，并且该技术位上的 Bundle extras 存在 （`ndefmaxlength` /
 *    `ndefcardstate` / `ndeftype` / `ndefmsg`），否则 `new Ndef(tag)` 直接 NPE("NDEF tech extras are
 *    null")。所以 extras 必须一起伪造——这样系统原生的 `Ndef.get()` 就能返回一个真正可用的 Ndef，而不用完全依赖 Hook 去兜。
 *
 * 所有隐藏 API 访问都经 [Reflect]（内部全部 try-catch），任何失败都返回 null / 默认值，绝不抛出。
 */
object NfcFactory {

  // ---------------------------------------------------------------- Tag

  /** 按模板构造一个系统 Tag 对象。全部路径失败返回 null（调用方负责降级）。 */
  fun buildTag(spec: NfcTagSpec): Tag? {
    val id = hexToBytes(spec.idHex)
    val codes = techCodes(spec.techList)
    val message = runCatching { buildNdefMessage(spec) }.getOrNull()
    val extras = techExtras(spec, codes, message)

    // 路径 1（首选）：系统自带的 @hide public static mock tag 入口。
    try {
      val mock =
          Reflect.callStatic(Tag::class.java, "createMockTag", *arrayOf<Any?>(id, codes, extras))
      if (mock is Tag) return mock
    } catch (_: Throwable) {
      // 继续走构造器路径
    }

    // 路径 2：反射遍历隐藏构造器，按参数类型填充；某个构造失败就换下一个。
    val constructors =
        try {
          Tag::class.java.declaredConstructors.sortedBy { it.parameterCount }
        } catch (_: Throwable) {
          return null
        }
    for (ctor in constructors) {
      val args = fillArguments(ctor.parameterTypes, id, codes, extras) ?: continue
      try {
        ctor.isAccessible = true
        val created = ctor.newInstance(*args)
        if (created is Tag) return created
      } catch (_: Throwable) {
        // 换下一个构造器
      }
    }
    return null
  }

  /** 本地 TagTechnology 常量表，仅当系统的 getTechCodesFromStrings 不可用时使用。 */
  private fun localCode(techName: String): Int? =
      when (techName) {
        "android.nfc.tech.NfcA" -> 1
        "android.nfc.tech.NfcB" -> 2
        "android.nfc.tech.IsoDep" -> 3
        "android.nfc.tech.NfcF" -> 4
        "android.nfc.tech.NfcV" -> 5
        "android.nfc.tech.Ndef" -> 6
        "android.nfc.tech.NdefFormatable" -> 7
        "android.nfc.tech.MifareClassic" -> 8
        "android.nfc.tech.MifareUltralight" -> 9
        "android.nfc.tech.NfcBarcode" -> 10
        else -> null
      }

  /** 把技术类名列表翻译成 TagTechnology 常量数组。 */
  fun techCodes(techList: List<String>): IntArray {
    val names = techList.map { normalizeTech(it) }.filter { it.isNotEmpty() }.toTypedArray()
    // 模板没配技术时给一个最常用的 NFC Forum Type 2（Ndef + NfcA）
    if (names.isEmpty()) return intArrayOf(TECH_NDEF, TECH_NFC_A)
    try {
      val systemCodes =
          Reflect.callStatic(Tag::class.java, "getTechCodesFromStrings", *arrayOf<Any?>(names))
              as? IntArray
      if (systemCodes != null && systemCodes.isNotEmpty()) return systemCodes
    } catch (_: Throwable) {
      // 退回本地表
    }
    val local = names.mapNotNull { localCode(it) }
    return if (local.isEmpty()) intArrayOf(TECH_NDEF) else local.toIntArray()
  }

  /**
   * 构造 Tag 的 extras 数组（每个技术位一个 Bundle）。
   *
   * NDEF 位必须带齐 4 个 key，其他技术位也不能是 null： `Tag` 构造器内部会 `Arrays.copyOf(techListExtras,
   * techList.length)`，传 null 会 NPE。
   */
  private fun techExtras(spec: NfcTagSpec, codes: IntArray, message: NdefMessage?): Array<Bundle?> {
    val extras = arrayOfNulls<Bundle>(codes.size)
    for (i in codes.indices) {
      val bundle = Bundle()
      if (codes[i] == TECH_NDEF) {
        bundle.putInt(EXTRA_NDEF_MAXLENGTH, spec.maxSize.coerceAtLeast(0))
        bundle.putInt(
            EXTRA_NDEF_CARDSTATE,
            if (spec.writable) CARD_STATE_READ_WRITE else CARD_STATE_READ_ONLY,
        )
        bundle.putInt(EXTRA_NDEF_TYPE, ndefTypeCode(spec))
        if (message != null) {
          try {
            bundle.putParcelable(EXTRA_NDEF_MSG, message)
          } catch (_: Throwable) {
            // 极端情况下 Parcelable 写入失败，Ndef 仍可构造（mNdefMsg 为 null）
          }
        }
      } else if (codes[i] == TECH_NFC_A) {
        try {
          bundle.putShort(EXTRA_ATQA, spec.atqa.toShort())
          bundle.putShort(EXTRA_SAK, spec.sak.toShort())
        } catch (_: Throwable) {}
      }
      extras[i] = bundle
    }
    return extras
  }

  /** 未识别的参数类型标记：表示这个构造器无法用模板数据填满。 */
  private val UNSUPPORTED = Any()

  /**
   * 按参数类型填构造器实参：
   * - `byte[]` → 标签 ID
   * - `int[]` → 技术常量
   * - `Bundle[]` → 技术 extras
   * - `String[]` → 技术类名（部分 ROM 的旧签名叫这个）
   * - `int` / `long` / `short` → 0（service handle）
   * - 引用类型（如 INfcTag）→ null（= mock tag，binder 为 null 正是我们想要的）
   *
   * 返回 null 表示这个构造器无法安全填充，调用方应换下一个。
   */
  private fun fillArguments(
      types: Array<Class<*>>,
      id: ByteArray,
      codes: IntArray,
      extras: Array<Bundle?>,
  ): Array<Any?>? {
    val args = arrayOfNulls<Any?>(types.size)
    for (i in types.indices) {
      val type = types[i]
      val value: Any? =
          when {
            type == ByteArray::class.java -> id
            type == IntArray::class.java -> codes
            type.isArray -> {
              val component = type.componentType
              when {
                component == Byte::class.javaPrimitiveType -> id
                component == Int::class.javaPrimitiveType -> codes
                component == Bundle::class.java -> extras
                component == String::class.java -> codes.map { techClassName(it) }.toTypedArray()
                else -> UNSUPPORTED
              }
            }
            type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType -> 0
            type == Long::class.javaPrimitiveType || type == Long::class.javaObjectType -> 0L
            type == Short::class.javaPrimitiveType || type == Short::class.javaObjectType ->
                0.toShort()
            type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType ->
                false
            type.isPrimitive -> UNSUPPORTED
            // 引用类型（INfcTag 等）传 null：Tag 构造器会按 mock tag 处理
            else -> null
          }
      if (value === UNSUPPORTED) return null
      args[i] = value
    }
    return args
  }

  /** int 技术常量 → 类名，只在遇到 String[] 构造器时用到。 */
  private fun techClassName(code: Int): String =
      when (code) {
        1 -> "android.nfc.tech.NfcA"
        2 -> "android.nfc.tech.NfcB"
        3 -> "android.nfc.tech.IsoDep"
        4 -> "android.nfc.tech.NfcF"
        5 -> "android.nfc.tech.NfcV"
        6 -> "android.nfc.tech.Ndef"
        7 -> "android.nfc.tech.NdefFormatable"
        8 -> "android.nfc.tech.MifareClassic"
        9 -> "android.nfc.tech.MifareUltralight"
        10 -> "android.nfc.tech.NfcBarcode"
        else -> ""
      }

  // ---------------------------------------------------------------- Ndef

  /**
   * 把模板转换成 NdefMessage。
   *
   * 记录为空时给一条 TNF_EMPTY 记录：`NdefMessage` 要求至少一条记录， 而且部分 App 会直接 `records[0]`，给空数组会崩，给 TNF_EMPTY 是合法
   * NDEF。
   */
  fun buildNdefMessage(spec: NfcTagSpec): NdefMessage {
    val records = spec.records.mapNotNull { toRecord(it) }
    val array = if (records.isEmpty()) arrayOf(emptyRecord()) else records.toTypedArray()
    return try {
      NdefMessage(array)
    } catch (t: Throwable) {
      // 模板里某条记录非法（如 TNF 越界）时兜底成空消息，绝不把异常抛给 Hook
      NdefMessage(arrayOf(emptyRecord()))
    }
  }

  private fun emptyRecord(): NdefRecord =
      NdefRecord(NdefRecord.TNF_EMPTY, ByteArray(0), ByteArray(0), ByteArray(0))

  /** 单条记录转换；非法记录返回 null（调用方丢弃）。 */
  private fun toRecord(spec: NdefRecordSpec): NdefRecord? =
      try {
        val payload =
            if (spec.payloadIsHex) hexToBytes(spec.payload)
            else spec.payload.toByteArray(Charsets.UTF_8)
        val wellKnown = spec.tnf == NdefRecord.TNF_WELL_KNOWN.toInt()
        when {
          wellKnown && spec.type.equals("T", ignoreCase = true) ->
              // 文本记录：createTextRecord 会自动加语言码，App 端 getPayload 解析才正常
              NdefRecord.createTextRecord("zh", String(payload, Charsets.UTF_8))
          wellKnown && spec.type.equals("U", ignoreCase = true) ->
              NdefRecord.createUri(String(payload, Charsets.UTF_8))
          else ->
              NdefRecord(
                  spec.tnf.toShort(),
                  spec.type.toByteArray(Charsets.UTF_8),
                  spec.id.toByteArray(Charsets.UTF_8),
                  payload,
              )
        }
      } catch (_: Throwable) {
        null
      }

  // ---------------------------------------------------------------- hex / tech helpers

  private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

  /** 宽松十六进制解码：忽略空格/冒号/连字符，奇数长度左补 0。 */
  fun hexToBytes(hex: String): ByteArray {
    val digits = hex.filter { isHexDigit(it) }
    if (digits.isEmpty()) return ByteArray(0)
    val padded = if (digits.length % 2 == 0) digits else "0$digits"
    val out = ByteArray(padded.length / 2)
    for (i in out.indices) {
      out[i] = padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
  }

  /** 大写、无分隔符的十六进制字符串。 */
  fun bytesToHex(bytes: ByteArray): String {
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
      val v = b.toInt() and 0xFF
      sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
    }
    return sb.toString()
  }

  /** UI 输入用：只保留十六进制字符并转大写。 */
  fun sanitizeHex(text: String): String = text.filter { isHexDigit(it) }.uppercase()

  /** 技术类名规范化：允许只写 `Ndef` 这种短名。 */
  fun normalizeTech(name: String): String {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.contains('.')) return trimmed
    val short =
        TECH_SHORT_NAMES.firstOrNull { it.equals(trimmed, ignoreCase = true) } ?: return trimmed
    return "android.nfc.tech.$short"
  }

  /** UI 输入用：逗号/中文逗号/分号分隔的技术列表。 */
  fun splitTechList(text: String): List<String> =
      text
          .split(',', '，', ';', '；', ' ')
          .map { normalizeTech(it) }
          .filter { it.isNotEmpty() }
          .distinct()

  /** NDEF 类型码（AOSP Ndef.TYPE_*）：决定 Ndef.getType() 返回的字符串。 */
  fun ndefTypeCode(spec: NfcTagSpec): Int {
    val names = spec.techList.map { normalizeTech(it) }
    return when {
      names.any { it == "android.nfc.tech.NfcF" } -> 3
      names.any { it == "android.nfc.tech.IsoDep" || it == "android.nfc.tech.NfcB" } -> 4
      names.any { it == "android.nfc.tech.MifareClassic" } -> 101
      names.any { it == "android.nfc.tech.NfcV" } -> 102
      else -> 2
    }
  }

  /** 与 Ndef.getType() 对齐的类型字符串，供 UI 展示 / Hook 兜底。 */
  fun ndefTypeName(spec: NfcTagSpec): String =
      when (ndefTypeCode(spec)) {
        1 -> "org.nfcforum.ndef.type1"
        3 -> "org.nfcforum.ndef.type3"
        4 -> "org.nfcforum.ndef.type4"
        101 -> "com.nxp.ndef.mifareclassic"
        102 -> "com.nxp.ndef.icodesli"
        else -> "org.nfcforum.ndef.type2"
      }

  // ---------------------------------------------------------------- defaults

  /** 默认模板：一条 NDEF 文本记录 + 一条 URI 记录，技术为 Ndef + NfcA（等价 NTAG213）。 */
  fun defaultProfile(id: String = "", name: String = "默认 NFC 标签"): NfcProfile =
      NfcProfile(
          id = id.ifEmpty { newId() },
          name = name,
          tag =
              NfcTagSpec(
                  idHex = "04A1B2C3D4E5F6",
                  techList = listOf("android.nfc.tech.Ndef", "android.nfc.tech.NfcA"),
                  records =
                      listOf(
                          NdefRecordSpec(tnf = 1, type = "T", payload = "LocationInfo NFC 模拟标签"),
                          NdefRecordSpec(
                              tnf = 1,
                              type = "U",
                              payload = "https://example.com/locationinfo",
                          ),
                      ),
                  writable = true,
                  maxSize = 512,
              ),
          repeatIntervalMs = 3000L,
      )

  fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(8)

  // ---------------------------------------------------------------- constants

  private const val TECH_NDEF = 6
  private const val TECH_NFC_A = 1

  /** AOSP Ndef 的 @hide extras key。 */
  private const val EXTRA_NDEF_MSG = "ndefmsg"
  private const val EXTRA_NDEF_MAXLENGTH = "ndefmaxlength"
  private const val EXTRA_NDEF_CARDSTATE = "ndefcardstate"
  private const val EXTRA_NDEF_TYPE = "ndeftype"

  /** AOSP NfcA 的 @hide extras key。 */
  private const val EXTRA_ATQA = "atqa"
  private const val EXTRA_SAK = "sak"

  /** AOSP Ndef.NDEF_MODE_READ_ONLY / READ_WRITE。 */
  private const val CARD_STATE_READ_ONLY = 1
  private const val CARD_STATE_READ_WRITE = 2

  private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

  private val TECH_SHORT_NAMES =
      listOf(
          "NfcA",
          "NfcB",
          "NfcF",
          "NfcV",
          "IsoDep",
          "Ndef",
          "NdefFormatable",
          "MifareClassic",
          "MifareUltralight",
          "NfcBarcode",
      )
}
