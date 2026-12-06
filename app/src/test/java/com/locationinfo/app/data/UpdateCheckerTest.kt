package com.locationinfo.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 版本比较决定「要不要提示更新」，错一位就会天天弹窗或永远不弹，所以单独锁住。 */
class UpdateCheckerTest {

  private fun newer(a: String, b: String) = UpdateChecker.compareVersions(a, b)

  @Test
  fun `patch version is newer`() {
    assertTrue(newer("1.0.1", "1.0.0") > 0)
    assertTrue(newer("1.0.0", "1.0.1") < 0)
  }

  @Test
  fun `numeric segments compare numerically not lexicographically`() {
    assertTrue("1.2.10 应该比 1.2.9 新", newer("1.2.10", "1.2.9") > 0)
    assertTrue(newer("1.10.0", "1.9.0") > 0)
  }

  @Test
  fun `v prefix is ignored`() {
    assertEquals(0, newer("v1.0.0", "1.0.0"))
    assertTrue(newer("v1.1.0", "v1.0.0") > 0)
  }

  @Test
  fun `missing segments count as zero`() {
    assertEquals(0, newer("1.0", "1.0.0"))
    assertTrue(newer("1.0.1", "1.0") > 0)
  }

  @Test
  fun `prerelease is older than the release`() {
    assertTrue(newer("1.0.0", "1.0.0-beta1") > 0)
    assertTrue(newer("1.0.0-beta1", "1.0.0") < 0)
    assertEquals(0, newer("1.0.0-beta1", "1.0.0-beta1"))
  }

  @Test
  fun `same version returns zero`() {
    assertEquals(0, newer("1.0.0", "1.0.0"))
  }
}
