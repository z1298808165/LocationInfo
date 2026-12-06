package com.locationinfo.app.ui.screens.about

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.locationinfo.app.BuildConfig
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.UpdateCheck
import com.locationinfo.app.data.UpdateChecker
import com.locationinfo.app.ui.components.AppDialog
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 关于页的「检查更新」入口：一个胶囊按钮 + 结果弹窗。
 *
 * 检查走 [UpdateChecker]（GitHub API 主源 + CDN 镜像备源），状态只保留在本页面， 不进 `AppStore` —— 它不是配置，重启后就该重新检查。
 */
@Composable
fun UpdateEntry() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val scheme = MiuixTheme.colorScheme

  var dialogOpen by remember { mutableStateOf(false) }
  var checking by remember { mutableStateOf(false) }
  var result by remember { mutableStateOf<UpdateCheck?>(null) }

  fun runCheck() {
    checking = true
    result = null
    scope.launch {
      result = UpdateChecker.check(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
      checking = false
    }
  }

  Box(
      modifier =
          Modifier.clip(RoundedCornerShape(14.dp))
              .background(scheme.surface.copy(alpha = 0.55f))
              .clickable {
                dialogOpen = true
                runCheck()
              }
              .padding(horizontal = 18.dp, vertical = 11.dp),
  ) {
    Text(text = "检查更新", fontSize = 13.sp, color = scheme.primary)
  }

  if (dialogOpen) {
    AppDialog(
        title = "检查更新",
        summary = "当前版本 ${BuildConfig.VERSION_NAME}",
        onDismiss = { dialogOpen = false },
    ) {
      Column(Modifier.fillMaxWidth()) {
        when {
          checking -> {
            Text(
                text = "正在检查…",
                fontSize = 13.sp,
                color = scheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(14.dp))
            DialogButton(text = "取消", role = GlassDialogButtonRole.Normal) { dialogOpen = false }
          }

          result is UpdateCheck.UpToDate -> {
            Text(
                text = "已经是最新版本。",
                fontSize = 13.sp,
                color = scheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(14.dp))
            DialogButton(text = "好", role = GlassDialogButtonRole.Primary) { dialogOpen = false }
          }

          result is UpdateCheck.Available -> {
            val info = (result as UpdateCheck.Available).info
            Text(
                text = "发现新版本 ${info.versionName}",
                fontSize = 15.sp,
                color = scheme.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "检查源：${info.source}",
                fontSize = 11.sp,
                color = scheme.onSurfaceVariantSummary,
            )
            if (info.changelog.isNotBlank()) {
              Spacer(Modifier.height(10.dp))
              Text(
                  text = info.changelog.take(400),
                  fontSize = 12.sp,
                  lineHeight = 18.sp,
                  color = scheme.onSurfaceVariantSummary,
              )
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              DialogButton(
                  text = "稍后",
                  role = GlassDialogButtonRole.Normal,
                  modifier = Modifier.weight(1f),
              ) {
                dialogOpen = false
              }
              DialogButton(
                  text = "去下载",
                  role = GlassDialogButtonRole.Primary,
                  modifier = Modifier.weight(1f),
              ) {
                openUrl(context, info.downloadUrl.ifBlank { info.releaseUrl })
                dialogOpen = false
              }
            }
          }

          result is UpdateCheck.Failed -> {
            val failed = result as UpdateCheck.Failed
            Text(
                text = failed.message,
                fontSize = 13.sp,
                color = scheme.onSurfaceVariantSummary,
            )
            if (failed.attempts.isNotEmpty()) {
              Spacer(Modifier.height(8.dp))
              Text(
                  text = failed.attempts.joinToString("\n"),
                  fontSize = 11.sp,
                  lineHeight = 16.sp,
                  color = scheme.onSurfaceVariantSummary,
              )
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              DialogButton(
                  text = "关闭",
                  role = GlassDialogButtonRole.Normal,
                  modifier = Modifier.weight(1f),
              ) {
                dialogOpen = false
              }
              DialogButton(
                  text = "重试",
                  role = GlassDialogButtonRole.Primary,
                  modifier = Modifier.weight(1f),
              ) {
                runCheck()
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun DialogButton(
    text: String,
    role: GlassDialogButtonRole,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onClick: () -> Unit,
) {
  GlassDialogButton(onClick = onClick, modifier = modifier, role = role) {
    Text(text, style = MiuixTheme.textStyles.button)
  }
}

/** 用系统浏览器打开下载页；失败只记日志，不打断用户。 */
private fun openUrl(context: Context, url: String) {
  if (url.isBlank()) {
    AppLog.add("Update", "没有可用的下载地址")
    return
  }
  runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
      }
      .onFailure { AppLog.add("Update", "打开下载页失败：${it.message}") }
}
