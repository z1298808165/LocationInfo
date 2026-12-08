package com.locationinfo.app.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `CameraRules` 的单测重点只有一个：**provider 是导出组件，文件名绝不能拼出 `files/camera` 以外的路径**。 顺带覆盖旋转归一化与类型推断。 */
class CameraRulesTest {

  @Test
  fun `safe file name rejects path traversal`() {
    assertFalse(CameraRules.isSafeFileName("../../shared_prefs/locationinfo_config.xml"))
    assertFalse(CameraRules.isSafeFileName("../x.mp4"))
    assertFalse(CameraRules.isSafeFileName("a/b.mp4"))
    assertFalse(CameraRules.isSafeFileName(".."))
    assertFalse(CameraRules.isSafeFileName("."))
    assertFalse(CameraRules.isSafeFileName(""))
    assertFalse(CameraRules.isSafeFileName("a".repeat(65) + ".mp4"))
    assertFalse(CameraRules.isSafeFileName("名称.mp4"))
    assertFalse(CameraRules.isSafeFileName("a b.mp4"))
  }

  @Test
  fun `safe file name accepts generated names`() {
    assertTrue(CameraRules.isSafeFileName("a1b2c3d4-video.mp4"))
    assertTrue(CameraRules.isSafeFileName("media.jpg"))
    assertTrue(CameraRules.isSafeFileName("clIP_2024-01-02_3.webm"))
  }

  @Test
  fun `build file name strips directories and unsafe characters`() {
    val name = CameraRules.buildFileName("ab12cd34", "/sdcard/DCIM/我的 视频.mp4", ".mp4")
    assertTrue(CameraRules.isSafeFileName(name))
    assertTrue(name.endsWith(".mp4"))
    assertTrue(name.contains("ab12cd34"))
    // 中文与空格都会被压成下划线，不会留下路径分隔符
    assertFalse(name.contains("/"))
    assertFalse(name.contains(" "))
  }

  @Test
  fun `build file name falls back when base name is unusable`() {
    val name = CameraRules.buildFileName("ab12cd34", null, ".jpg")
    assertTrue(CameraRules.isSafeFileName(name))
    assertEquals("ab12cd34-media.jpg", name)
  }

  @Test
  fun `safe base name returns null for empty input`() {
    assertNull(CameraRules.safeBaseName(""))
    assertNull(CameraRules.safeBaseName("/"))
    assertEquals("clip", CameraRules.safeBaseName("clip.mp4"))
  }

  @Test
  fun `rotation is normalized to a quarter turn`() {
    assertEquals(0, CameraRules.normalizeRotation(0))
    assertEquals(90, CameraRules.normalizeRotation(90))
    assertEquals(180, CameraRules.normalizeRotation(-180))
    assertEquals(270, CameraRules.normalizeRotation(270))
    assertEquals(0, CameraRules.normalizeRotation(360))
    assertEquals(0, CameraRules.normalizeRotation(359))
    assertEquals(90, CameraRules.normalizeRotation(89))
    assertEquals(90, CameraRules.normalizeRotation(-270))
  }

  @Test
  fun `kind is inferred from extension`() {
    assertEquals(com.locationinfo.app.core.model.CameraMediaKind.VIDEO, CameraRules.kindOf("a.mp4"))
    assertEquals(com.locationinfo.app.core.model.CameraMediaKind.VIDEO, CameraRules.kindOf("a.MKV"))
    assertEquals(com.locationinfo.app.core.model.CameraMediaKind.IMAGE, CameraRules.kindOf("a.jpg"))
    assertEquals(com.locationinfo.app.core.model.CameraMediaKind.IMAGE, CameraRules.kindOf("noext"))
  }
}
