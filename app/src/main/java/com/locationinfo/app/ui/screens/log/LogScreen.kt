package com.locationinfo.app.ui.screens.log

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SectionCard
import com.locationinfo.app.ui.components.topBarScroll
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun LogScreen(onBack: () -> Unit) {
  val lines by AppLog.lines.collectAsState()
  val tick by AppLog.tick.collectAsState()
  val context = LocalContext.current
  var confirmClear by remember { mutableStateOf(false) }

  ScreenScaffold(
      title = "运行日志",
      subtitle = "${lines.size} 条",
      onBack = onBack,
      extraBottom = 16.dp,
  ) { padding ->
    // 概览卡也当成列表头：日志条目滚动时会从玻璃顶栏下面穿过
    LazyColumn(
        modifier = Modifier.fillMaxSize().topBarScroll(),
        // 越界回弹交给 topBarScroll() 里的 overScrollVertical，默认效果要关掉（否则两份弹簧）
        overscrollEffect = null,
        contentPadding = padding,
    ) {
      item("header") {
        PreferenceGroup("当前状态", Modifier.padding(bottom = 8.dp)) {
          InfoPreference(
              "定位",
              "${"%.6f".format(tick.fix.latitude)}, ${"%.6f".format(tick.fix.longitude)}",
          )
          InfoPreference(
              "状态",
              (if (tick.playing) "模拟中" else "未运行") +
                  " · 路线 ${"%.0f".format(tick.route.distanceMeters)} m",
          )
          ArrowPreference(
              title = "导出日志",
              startAction = {
                AppIcon(
                    R.drawable.ic_import,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onBackground,
                )
              },
              onClick = {
                val intent =
                    Intent(Intent.ACTION_SEND).apply {
                      type = "text/plain"
                      putExtra(Intent.EXTRA_TEXT, AppLog.export())
                    }
                quietly { context.startActivity(Intent.createChooser(intent, "导出运行日志")) }
              },
          )
          ArrowPreference(
              startAction = {
                AppIcon(
                    R.drawable.ic_delete,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.error,
                )
              },
              title = "清空日志",
              onClick = { confirmClear = true },
          )
        }
      }
      // 日志显示区：整块放进卡片里（之前是裸 Text 直接铺在页面底色上，行首距屏幕边 14dp，
      // 没有卡片边界、长行换行后也看不出是哪一条）。最多 400 行，一次性放进 Column 即可。
      item("logs") {
        SectionCard(
            Modifier.padding(horizontal = Metrics.pageMargin, vertical = Metrics.groupSpacing / 2)
        ) {
          Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            if (lines.isEmpty()) {
              EmptyHint("暂无日志")
            } else {
              lines.asReversed().forEach { line ->
                Text(
                    text = line.text,
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    fontFamily = FontFamily.Monospace,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
                )
              }
            }
          }
        }
      }
    }
  }
  if (confirmClear) {
    ConfirmDialog(
        title = "清空日志",
        summary = "将清空当前全部 ${lines.size} 条运行日志，不可恢复（导出过的话不受影响）。",
        confirmText = "清空",
        onDismiss = { confirmClear = false },
        onConfirm = {
          confirmClear = false
          AppLog.clear()
        },
    )
  }
}
