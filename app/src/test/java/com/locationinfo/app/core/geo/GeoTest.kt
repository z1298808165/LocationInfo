package com.locationinfo.app.core.geo

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `core/geo` 是纯 Kotlin 领域层（不碰 Android Framework），所以能用普通 JVM 单测锁住行为。
 *
 * 这里只断言"有物理/几何含义"的性质：已知距离、方向角、往返精度，避免把实现细节写成快照。
 */
class GeoTest {

  private val beijing = GeoPoint(39.9042, 116.4074)
  private val shanghai = GeoPoint(31.2304, 121.4737)

  @Test
  fun `distance of one degree latitude equals one meridian degree`() {
    val d = GeoPoint(0.0, 0.0).distanceTo(GeoPoint(1.0, 0.0))
    assertEquals(EARTH_RADIUS_M * Math.PI / 180.0, d, 1.0)
  }

  @Test
  fun `distance is symmetric`() {
    assertEquals(beijing.distanceTo(shanghai), shanghai.distanceTo(beijing), 0.001)
  }

  @Test
  fun `beijing to shanghai is about 1067 km`() {
    val km = beijing.distanceTo(shanghai) / 1000.0
    assertTrue("actual=$km", km in 1000.0..1150.0)
  }

  @Test
  fun `bearing points to the four cardinal directions`() {
    val origin = GeoPoint(0.0, 0.0)
    assertEquals(0.0, origin.bearingTo(GeoPoint(1.0, 0.0)), 1e-6)
    assertEquals(90.0, origin.bearingTo(GeoPoint(0.0, 1.0)), 1e-6)
    assertEquals(180.0, origin.bearingTo(GeoPoint(-1.0, 0.0)), 1e-6)
    assertEquals(270.0, origin.bearingTo(GeoPoint(0.0, -1.0)), 1e-6)
  }

  @Test
  fun `offset lands exactly the requested distance away`() {
    val start = GeoPoint(31.2304, 121.4737)
    for (bearing in intArrayOf(0, 45, 135, 225, 315)) {
      val moved = start.offset(1234.0, bearing.toDouble())
      assertEquals("bearing=$bearing", 1234.0, start.distanceTo(moved), 1.0)
      assertEquals("bearing=$bearing", bearing.toDouble(), start.bearingTo(moved), 0.5)
    }
  }

  @Test
  fun `offset wraps across the antimeridian`() {
    val moved = GeoPoint(0.0, 179.999).offset(1000.0, 90.0)
    assertTrue("longitude=${moved.longitude}", moved.longitude < 0.0)
    assertTrue(moved.isValid())
  }

  @Test
  fun `wrapLongitude normalizes into minus 180 to 180`() {
    assertEquals(-170.0, wrapLongitude(190.0), 1e-9)
    assertEquals(170.0, wrapLongitude(-190.0), 1e-9)
    assertEquals(180.0, wrapLongitude(180.0), 1e-9)
    assertEquals(-180.0, wrapLongitude(-180.0), 1e-9)
    assertEquals(0.0, wrapLongitude(0.0), 1e-9)
  }

  @Test
  fun `isValid rejects out of range and non finite values`() {
    assertTrue(beijing.isValid())
    assertTrue(GeoPoint(-90.0, 180.0).isValid())
    assertFalse(GeoPoint(91.0, 0.0).isValid())
    assertFalse(GeoPoint(0.0, 181.0).isValid())
    assertFalse(GeoPoint(Double.NaN, 0.0).isValid())
    assertFalse(GeoPoint(0.0, Double.POSITIVE_INFINITY).isValid())
  }

  @Test
  fun `wgs84 to gcj02 round trip stays within one meter`() {
    val gcj = beijing.toCoordSys(CoordSys.GCJ02)
    // 国内 WGS-84 -> GCJ-02 一定有偏移（几百米量级），不能被当成"没生效"。
    assertTrue("offset too small", beijing.distanceTo(gcj) > 100.0)
    val back = CoordinateTransforms.gcj02ToWgs84(gcj)
    assertTrue("round trip error=${beijing.distanceTo(back)}", beijing.distanceTo(back) < 1.0)
  }

  @Test
  fun `bd09 round trip stays within one meter`() {
    val gcj = beijing.toCoordSys(CoordSys.GCJ02)
    val bd = CoordinateTransforms.gcj02ToBd09(gcj)
    val back = CoordinateTransforms.bd09ToGcj02(bd)
    assertTrue("round trip error=${gcj.distanceTo(back)}", gcj.distanceTo(back) < 1.0)
  }

  @Test
  fun `coordinates outside china are left untouched`() {
    val london = GeoPoint(51.5074, -0.1278)
    assertTrue(CoordinateTransforms.outOfChina(london))
    assertEquals(london, CoordinateTransforms.wgs84ToGcj02(london))
    assertFalse(CoordinateTransforms.outOfChina(beijing))
  }

  @Test
  fun `coordSys parses names case insensitively and falls back to wgs84`() {
    assertEquals(CoordSys.GCJ02, CoordSys.fromName("gcj02"))
    assertEquals(CoordSys.BD09, CoordSys.fromName("BD09"))
    assertEquals(CoordSys.WGS84, CoordSys.fromName("nonsense"))
    assertEquals(CoordSys.WGS84, CoordSys.fromName(null))
  }

  @Test
  fun `format renders the requested precision`() {
    assertEquals("39.904200, 116.407400", beijing.format())
    assertEquals("39.90, 116.41", beijing.format(2))
    assertTrue(abs(beijing.latitude - 39.9042) < 1e-9)
  }
}
