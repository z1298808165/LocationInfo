package com.locationinfo.app.core.util

/**
 * 把 markdown 压成纯文本，给不支持 markdown 的界面用（更新弹窗的「更新说明」）。
 *
 * 场景：检查更新的主源是 GitHub API，返回的是 Release 正文（markdown）；镜像源 `update.json` 里则是纯文本。
 * 两条来源都要在弹窗里显示，所以统一在这里降级：标题变【】，列表变 •，去掉 `**` / 反引号 / 链接语法。
 *
 * 这里**不是**通用 markdown 渲染器，只处理我们自己在 CHANGELOG 里会用到的几种语法； 遇到不认识的标记就原样保留，不做进一步猜测。
 */
object PlainText {

  /** 弹窗里最多展示这么多字符，超出交给 UI 的滚动区。 */
  const val MAX_LENGTH = 1500

  private val HEADING = Regex("""^\s*#{1,6}\s*(.+?)\s*#*\s*$""")
  private val BULLET = Regex("""^\s*[-*+]\s+(.*)$""")
  private val ORDERED = Regex("""^\s*\d+[.)]\s+(.*)$""")
  private val RULE = Regex("""^\s*([-*_])\1{2,}\s*$""")
  private val LINK = Regex("""!?\[([^\]]*)]\([^)]*\)""")
  private val HTML_TAG = Regex("""<[^>\n]{1,40}>""")

  fun fromMarkdown(input: String): String {
    if (input.isBlank()) return ""
    val out = StringBuilder(input.length)
    var index = 0
    while (index <= input.length) {
      val newline = input.indexOf('\n', index)
      val end = if (newline < 0) input.length else newline
      val line = transform(input.substring(index, end))
      if (line != null) out.append(line).append('\n')
      if (newline < 0) break
      index = newline + 1
    }
    return collapse(out).take(MAX_LENGTH).trim()
  }

  /** 处理一行；返回 `null` 表示整行丢弃（分隔线）。 */
  private fun transform(raw: String): String? {
    val line = raw.trimEnd()
    if (line.isBlank()) return ""
    if (RULE.matches(line)) return null
    // 引用块先去掉前缀，再按内容处理
    val body = line.trimStart().removePrefix(">").trimStart()

    HEADING.matchEntire(body)?.let {
      return "【${inline(it.groupValues[1])}】"
    }
    BULLET.matchEntire(body)?.let {
      return "• ${inline(it.groupValues[1])}"
    }
    ORDERED.matchEntire(body)?.let {
      return "• ${inline(it.groupValues[1])}"
    }
    return inline(body)
  }

  /** 去行内标记：链接 / 图片、加粗、斜体、行内代码、删除线、简单 HTML。 */
  private fun inline(text: String): String {
    var value = text
    value = LINK.replace(value) { it.groupValues[1] }
    value = HTML_TAG.replace(value, "")
    value = value.replace("**", "").replace("__", "").replace("~~", "")
    value = value.replace("`", "")
    // 单星号斜体只处理成对出现的情况，避免误伤 `2*3` 这类文本
    value = value.replace(Regex("""(?<![\w*])\*(?=\S)([^*\n]+?)(?<=\S)\*(?![\w*])"""), "$1")
    return value.trim()
  }

  /** 连续空行压成一个空行，避免弹窗里出现大片留白。 */
  private fun collapse(text: StringBuilder): String {
    val lines = text.toString().split('\n')
    val kept = ArrayList<String>(lines.size)
    var blank = 0
    for (line in lines) {
      if (line.isBlank()) {
        blank++
        if (blank > 1) continue
        kept.add("")
      } else {
        blank = 0
        kept.add(line)
      }
    }
    return kept.joinToString("\n")
  }
}
