package com.locationinfo.app.core.cellular

import com.locationinfo.app.core.model.CellTower
import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.RadioType
import java.util.Locale

/**
 * 基站数据库的 CSV 解析 / 导出（纯字符串处理，方便单测）。
 *
 * ## 支持的表头（大小写、空格、下划线都不敏感；`#` 与 `//` 开头的行为注释）
 * 1. 本项目导出格式（[toCsv] 生成）： ``` mcc,mnc,area,cell_id,lat,lon,radio,pci,dbm
 *    460,0,1234,5678901,39.908700,116.397500,lte,123,-85 ```
 * 2. OpenCellID 导出： ```
 *    radio,mcc,net,area,cell,unit,lon,lat,range,samples,changeable,created,updated,averageSignal ```
 *    其中 `net` = MNC，`cell` = Cell ID，`unit` 列忽略。
 * 3. 没有表头时按位置猜：第一列是 `gsm/wcdma/lte/nr` 就当成 OpenCellID，否则当成 `mcc,mnc,area,cell,lat,lon[,radio]`。
 *
 * ## 为什么数据库要放进 CellularProfile
 * `CellularConfig` 只有 `databaseId` / `databasePath` 两个字符串字段（Models.kt 不允许改）， 而 Hook
 * 进程读不到管理端的私有文件。所以导入时把解析结果整体塞进一个 `source = "database"` 的模板里（`serving` + `neighbors` 转成表的全部行），
 * 这样配置同步一次，Hook 侧就能按当前位置做动态匹配。
 */
object CellDatabase {

  /** 标记「这条模板其实是基站数据库」。 */
  const val SOURCE_DATABASE: String = "database"

  /** 数据库最多保留多少条记录：配置文件会整份同步给目标进程，太大不合适。 */
  const val MAX_TOWERS: Int = 500

  /** 导出时的表头，[parseCsv] 能原样读回来（round-trip）。 */
  const val HEADER: String = "mcc,mnc,area,cell_id,lat,lon,radio,pci,dbm"

  private const val DEFAULT_MCC = 460

  // -----------------------------------------------------------------------
  // 解析
  // -----------------------------------------------------------------------

  /** 列下标；-1 表示这一列不存在。 */
  private class Columns(
      val mcc: Int = -1,
      val mnc: Int = -1,
      val area: Int = -1,
      val cell: Int = -1,
      val lat: Int = -1,
      val lon: Int = -1,
      val radio: Int = -1,
      val pci: Int = -1,
      val dbm: Int = -1,
  )

  /** 解析 CSV 文本。无法识别的行（缺坐标、缺 mcc）会被跳过，绝不抛异常。 结果已按 `CellTower.key()` 去重。 */
  fun parseCsv(text: String): List<CellTower> {
    if (text.isBlank()) return emptyList()

    val rows = ArrayList<List<String>>()
    for (raw in text.split('\n')) {
      val line = raw.trim().trimEnd('\r')
      if (line.isEmpty()) continue
      if (line.startsWith("#") || line.startsWith("//")) continue
      rows += splitCsvLine(line)
    }
    if (rows.isEmpty()) return emptyList()

    var columns = headerColumns(rows.first())
    var start = 0
    if (columns != null) {
      start = 1
    } else {
      columns = positionalColumns(rows.first())
    }

    val out = ArrayList<CellTower>(rows.size)
    val seen = HashSet<String>(rows.size)
    for (index in start until rows.size) {
      val tower = rowToTower(rows[index], columns) ?: continue
      if (!seen.add(tower.key())) continue
      out += tower
    }
    return out
  }

  /** 按逗号切分，支持 `"a,b"` 这种带引号字段（OpenCellID 里偶尔会出现）。 */
  private fun splitCsvLine(line: String): List<String> {
    val out = ArrayList<String>(12)
    val buffer = StringBuilder()
    var quoted = false
    for (ch in line) {
      when {
        ch == '"' -> quoted = !quoted
        ch == ',' && !quoted -> {
          out += buffer.toString().trim()
          buffer.setLength(0)
        }

        else -> buffer.append(ch)
      }
    }
    out += buffer.toString().trim()
    return out
  }

  /** 表头列名归一化：小写、去引号、去空格与下划线。 */
  private fun normalize(value: String): String =
      value.trim().trim('"').lowercase(Locale.US).replace("_", "").replace(" ", "")

  private fun columnIndex(header: List<String>, vararg aliases: String): Int {
    for (alias in aliases) {
      val index = header.indexOf(alias)
      if (index >= 0) return index
    }
    return -1
  }

  /** 认出表头返回列映射，认不出返回 null（调用方按位置猜）。 */
  private fun headerColumns(cells: List<String>): Columns? {
    val header = cells.map { normalize(it) }
    val mcc = columnIndex(header, "mcc")
    val cell = columnIndex(header, "cell", "cellid", "cid", "ci")
    val lat = columnIndex(header, "lat", "latitude")
    val lon = columnIndex(header, "lon", "lng", "long", "longitude")
    // 四要素缺一不可，否则当数据行处理
    if (mcc < 0 || cell < 0 || lat < 0 || lon < 0) return null
    return Columns(
        mcc = mcc,
        // OpenCellID 的 net 列就是 MNC
        mnc = columnIndex(header, "mnc", "net"),
        area = columnIndex(header, "area", "lac", "tac", "locationareacode"),
        cell = cell,
        lat = lat,
        lon = lon,
        radio = columnIndex(header, "radio", "rat", "type", "nettype", "networktype"),
        pci = columnIndex(header, "pci", "psc", "bsic"),
        dbm = columnIndex(header, "dbm", "rssi", "signal", "averagesignal"),
    )
  }

  /** 无表头时按位置猜。 */
  private fun positionalColumns(first: List<String>): Columns {
    val firstColumn = normalize(first.getOrNull(0) ?: "")
    return if (isRadioName(firstColumn)) {
      // OpenCellID：radio,mcc,net,area,cell,unit,lon,lat,...
      Columns(mcc = 1, mnc = 2, area = 3, cell = 4, lon = 6, lat = 7, radio = 0)
    } else {
      // 本项目：mcc,mnc,area,cell,lat,lon[,radio[,pci[,dbm]]]
      Columns(mcc = 0, mnc = 1, area = 2, cell = 3, lat = 4, lon = 5, radio = 6, pci = 7, dbm = 8)
    }
  }

  private fun rowToTower(cells: List<String>, columns: Columns): CellTower? {
    fun at(index: Int): String =
        if (index >= 0 && index < cells.size) cells[index].trim().trim('"') else ""

    val lon = at(columns.lon).toDoubleOrNull() ?: return null
    val lat = at(columns.lat).toDoubleOrNull() ?: return null
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    // 没有坐标的记录无法参与「按位置匹配」，直接丢掉
    if (lat == 0.0 && lon == 0.0) return null

    val mcc =
        if (columns.mcc >= 0) {
          at(columns.mcc).toIntOrNull() ?: return null
        } else {
          DEFAULT_MCC
        }
    if (mcc !in 1..999) return null

    val dbm = at(columns.dbm).toIntOrNull()?.takeIf { it in -140..-25 } ?: -85
    return CellTower(
        type = radioTypeOf(at(columns.radio)) ?: RadioType.LTE,
        mcc = mcc,
        mnc = at(columns.mnc).toIntOrNull()?.coerceIn(0, 999) ?: 0,
        area = toIntLenient(at(columns.area)) ?: 0,
        cellId = toIntLenient(at(columns.cell)) ?: 0,
        pci = toIntLenient(at(columns.pci)) ?: 0,
        dbm = dbm,
        level = TowerMatcher.levelForDbm(dbm),
        asu = TowerMatcher.asuForDbm(dbm),
        registered = false,
        latitude = lat,
        longitude = lon,
    )
  }

  /**
   * 宽松转 Int：Cell ID 可能超过 32 位（NR 的 NCI 是 36 位）， 这里取低 32 位 —— 模型里 `CellTower.cellId` 只有 Int，UI
   * 会提示这一点。
   */
  private fun toIntLenient(text: String): Int? {
    if (text.isEmpty()) return null
    text.toIntOrNull()?.let {
      return it
    }
    val asLong = text.toLongOrNull() ?: return null
    return (asLong and 0xFFFFFFFFL).toInt()
  }

  private fun isRadioName(value: String): Boolean = radioTypeOf(value) != null

  private fun radioTypeOf(value: String): RadioType? =
      when (value.trim().trim('"').lowercase(Locale.US)) {
        "gsm",
        "2g",
        "gprs",
        "edge" -> RadioType.GSM
        "wcdma",
        "umts",
        "3g",
        "hspa",
        "hsdpa",
        "hsupa" -> RadioType.WCDMA
        "lte",
        "4g" -> RadioType.LTE
        "nr",
        "5g" -> RadioType.NR
        else -> null
      }

  // -----------------------------------------------------------------------
  // 导出
  // -----------------------------------------------------------------------

  /** 导出成本项目的 CSV 格式（[parseCsv] 能原样读回）。 */
  fun toCsv(towers: List<CellTower>): String {
    val builder = StringBuilder(HEADER.length + towers.size * 48)
    builder.append(HEADER).append('\n')
    for (tower in towers) {
      builder
          .append(tower.mcc)
          .append(',')
          .append(tower.mnc)
          .append(',')
          .append(tower.area)
          .append(',')
          .append(tower.cellId)
          .append(',')
          .append(formatCoordinate(tower.latitude))
          .append(',')
          .append(formatCoordinate(tower.longitude))
          .append(',')
          .append(tower.type.name.lowercase(Locale.US))
          .append(',')
          .append(tower.pci)
          .append(',')
          .append(tower.dbm)
          .append('\n')
    }
    return builder.toString()
  }

  /** 用 Locale.US 保证小数点是 `.`，否则某些语言环境会导出 `39,9` 把 CSV 撑坏。 */
  private fun formatCoordinate(value: Double): String = String.format(Locale.US, "%.6f", value)

  // -----------------------------------------------------------------------
  // 包装成模板 / 从模板取回
  // -----------------------------------------------------------------------

  /**
   * 把一批基站包装成一个 `source = "database"` 的模板。
   *
   * @param limit 最多保留多少条（默认 [MAX_TOWERS]）
   */
  fun toProfile(
      id: String,
      name: String,
      towers: List<CellTower>,
      limit: Int = MAX_TOWERS,
  ): CellularProfile? {
    val taken = towers.take(limit.coerceIn(1, MAX_TOWERS))
    if (taken.isEmpty()) return null
    val serving = TowerMatcher.withSignal(taken.first().copy(registered = true), taken.first().dbm)
    return CellularProfile(
        id = id,
        name = name,
        serving = serving,
        // 其余记录全部塞进 neighbors，Hook 侧再做「最近 N 个」的筛选
        neighbors = taken.drop(1).map { it.copy(registered = false) },
        operatorName = operatorLabel(serving),
        simOperator = mccMncString(serving.mcc, serving.mnc),
        networkType = serving.type.name,
        source = SOURCE_DATABASE,
    )
  }

  /** 找到数据库模板：优先用 `cellular.databaseId`，否则取第一个 `source = "database"` 的。 */
  fun findDatabaseProfile(profiles: List<CellularProfile>, preferredId: String): CellularProfile? {
    if (preferredId.isNotBlank()) {
      profiles
          .firstOrNull { it.id == preferredId && it.source == SOURCE_DATABASE }
          ?.let {
            return it
          }
    }
    return profiles.firstOrNull { it.source == SOURCE_DATABASE }
  }

  /** 取出数据库里的全部基站（Hook 侧动态匹配用）。 */
  fun databaseTowers(profiles: List<CellularProfile>, preferredId: String): List<CellTower> {
    val profile = findDatabaseProfile(profiles, preferredId) ?: return emptyList()
    return TowerMatcher.towersOf(profile)
  }
}
