package com.locationinfo.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.layout.DialogDefaults

/**
 * 全 App 统一的弹窗容器：MIUIX 官方 [GlassDialog] + 官方默认材质。
 *
 * 为什么不再自己压色：`GlassDialog` 的玻璃质感几乎全部来自 `material` 的三层颜色层 （官方 `GlassDialogDefaults.material()` =
 * dialogGlass + alpha 0.72），把第三层换成 `surface@0.96` 等于把模糊和折射盖住 96%，看起来就是"一块普通不透明卡片"——和旁边的 玻璃顶栏 /
 * 底栏明显不是同一套材质。`containerColor` 按官方 KDoc 只是「backdrop 为 null 或 RuntimeShader 不可用时的不透明回退填充」，也不要拿它当主色。
 *
 * 退场动画：官方要求 `show` 变 false 后组件仍留在树上，否则关闭时是"啪"地消失。 这里把 `onDismiss` 延后到 `onDismissFinished`
 * 再回调，调用方仍然可以按 `if (show) AppDialog(...)` 的写法使用，同时保住官方退场动画。
 *
 * 尺寸：官方 [DialogDefaults.MaxWidth]（420dp）/ [DialogDefaults.InsideMargin]（24dp）； 宽版弹窗（平板 /
 * 横屏双栏）应由调用点单独判断后再传 `maxWidth`。
 */
@Composable
fun AppDialog(
    title: String,
    onDismiss: () -> Unit,
    summary: String? = null,
    maxWidth: Dp = DialogDefaults.MaxWidth,
    content: @Composable ColumnScope.() -> Unit,
) {
  var visible by remember { mutableStateOf(true) }
  GlassDialog(
      show = visible,
      onDismissRequest = { visible = false },
      onDismissFinished = { if (!visible) onDismiss() },
      backdrop = LocalGlassBackdrop.current,
      title = title,
      summary = summary,
      maxWidth = maxWidth,
      insideMargin = DialogDefaults.insideMargin,
      material = GlassDialogDefaults.material(),
      stroke = GlassDialogDefaults.stroke(),
  ) {
    // 弹窗里的输入框也要让 IME：Dialog 窗口在 edge-to-edge 下不会自己让位
    Column(Modifier.fillMaxWidth().imePadding(), content = content)
  }
}
