package com.locationinfo.app.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainTextTest {

  @Test
  fun `headings become brackets`() {
    val text = PlainText.fromMarkdown("## 更新内容\n\n### 新增")
    assertEquals("【更新内容】\n\n【新增】", text)
  }

  @Test
  fun `bullets and ordered lists become dots`() {
    val text = PlainText.fromMarkdown("- 第一条\n* 第二条\n1. 第三条")
    assertEquals("• 第一条\n• 第二条\n• 第三条", text)
  }

  @Test
  fun `emphasis and code markers are stripped`() {
    val text = PlainText.fromMarkdown("- **加粗** 与 `代码` 与 __下划线__")
    assertEquals("• 加粗 与 代码 与 下划线", text)
  }

  @Test
  fun `links keep their text`() {
    val text = PlainText.fromMarkdown("完整变更见 [CHANGELOG](https://example.com/x.md)")
    assertEquals("完整变更见 CHANGELOG", text)
  }

  @Test
  fun `rules are dropped and blank runs collapse`() {
    val text = PlainText.fromMarkdown("第一段\n\n\n\n---\n\n第二段")
    assertEquals("第一段\n\n第二段", text)
  }

  @Test
  fun `multiplication is not treated as emphasis`() {
    val text = PlainText.fromMarkdown("体积 4 * 1024 字节")
    assertEquals("体积 4 * 1024 字节", text)
  }

  @Test
  fun `long text is capped`() {
    val text = PlainText.fromMarkdown("- " + "字".repeat(PlainText.MAX_LENGTH * 2))
    assertTrue(text.length <= PlainText.MAX_LENGTH)
  }

  @Test
  fun `plain text passes through unchanged`() {
    val source = "【新增】\n• 环境隐藏（默认开启）：不需要任何设置。"
    assertEquals(source, PlainText.fromMarkdown(source))
    assertFalse(PlainText.fromMarkdown("").isNotEmpty())
  }
}
