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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.locationinfo.app.BuildConfig
import com.locationinfo.app.core.util.PlainText
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.UpdateCheck
import com.locationinfo.app.data.UpdateChecker
import com.locationinfo.app.data.UpdateInfo
import com.locationinfo.app.ui.components.AppDialog
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 更新说明的展示上限：超过就内部滚动，避免弹窗被撑高。 */
private val CHANGELOG_MAX_HEIGHT = 180.dp

/** 超过这个长度才提示「可滑动」，短文案不打扰。 */
private const val CHANGELOG_HINT_THRESHOLD = 120

/** 自动检查的节流间隔：连续切前后台时不至于每次都打网络。 */
private const val AUTO_CHECK_INTERVAL_MS = 60_000L

/**
 * 每次进入应用（`ON_START`）自动检查更新。
 *
 * 设计取舍：
 * - **只在新版本时弹窗**：检查失败或已是最新都不打扰用户（失败只写运行日志）；
 * - **同一版本一次会话只提示一次**：用户关掉后再切回前台不会反复弹；
 * - **60 秒节流**：避免快速切前后台时重复请求三个源。
 */
@Composable
fun AutoUpdatePrompt() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var pending by remember { mutableStateOf<UpdateInfo?>(null) }
  val promptedVersion = remember { mutableStateOf<String?>(null) }
  val lastCheckAt = remember { mutableStateOf(0L) }

  LifecycleEventEffect(Lifecycle.Event.ON_START) {
    val now = System.currentTimeMillis()
    if (now - lastCheckAt.value < AUTO_CHECK_INTERVAL_MS) return@LifecycleEventEffect
    lastCheckAt.value = now
    scope.launch {
      when (val result = UpdateChecker.check(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)) {
        is UpdateCheck.Available -> {
          if (promptedVersion.value != result.info.versionName) {
            promptedVersion.value = result.info.versionName
            pending = result.info
          }
        }
        // 已是最新 / 全部源失败：不打扰用户，UpdateChecker 已经写进运行日志
        else -> Unit
      }
    }
  }

  pending?.let { info ->
    AppDialog(
        title = "发现新版本 ${info.versionName}",
        summary = "当前版本 ${BuildConfig.VERSION_NAME}",
        onDismiss = { pending = null },
    ) {
      Column(Modifier.fillMaxWidth()) {
        AvailableUpdateContent(
            info = info,
            onLater = { pending = null },
            onDownload = {
              openUrl(context, info.downloadUrl.ifBlank { info.releaseUrl })
              pending = null
            },
        )
      }
    }
  }
}

/**
 * 关于页的「检查更新」入口：胶囊按钮 + 结果弹窗（手动触发，能看到"已是最新 / 失败原因"）。
 *
 * 检查状态只保留在本页面，不进 `AppStore` —— 它不是配置，重启后就该重新检查。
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
            Text(text = "正在检查…", fontSize = 13.sp, color = scheme.onSurfaceVariantSummary)
            Spacer(Modifier.height(14.dp))
            DialogButton(text = "取消", role = GlassDialogButtonRole.Normal) { dialogOpen = false }
          }

          result is UpdateCheck.UpToDate -> {
            Text(text = "已经是最新版本。", fontSize = 13.sp, color = scheme.onSurfaceVariantSummary)
            Spacer(Modifier.height(14.dp))
            DialogButton(text = "好", role = GlassDialogButtonRole.Primary) { dialogOpen = false }
          }

          result is UpdateCheck.Available -> {
            AvailableUpdateContent(
                info = (result as UpdateCheck.Available).info,
                onLater = { dialogOpen = false },
                onDownload = {
                  val info = (result as UpdateCheck.Available).info
                  openUrl(context, info.downloadUrl.ifBlank { info.releaseUrl })
                  dialogOpen = false
                },
            )
          }

          result is UpdateCheck.Failed -> {
            val failed = result as UpdateCheck.Failed
            Text(text = failed.message, fontSize = 13.sp, color = scheme.onSurfaceVariantSummary)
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

/** 「发现新版本」的正文：版本号、检查源、更新说明与两个按钮。自动检查与手动检查共用。 */
@Composable
private fun AvailableUpdateContent(
    info: UpdateInfo,
    onLater: () -> Unit,
    onDownload: () -> Unit,
) {
  val scheme = MiuixTheme.colorScheme
  Text(text = "发现新版本 ${info.versionName}", fontSize = 15.sp, color = scheme.onSurface)
  Spacer(Modifier.height(6.dp))
  Text(
      text = "检查源：${info.source}",
      fontSize = 11.sp,
      color = scheme.onSurfaceVariantSummary,
  )
  if (info.changelog.isNotBlank()) {
    // 检查源可能是 GitHub API（Release 正文是 markdown）或 update.json（纯文本），
    // 弹窗不渲染 markdown，所以统一降级成纯文本再显示。
    val changelog = PlainText.fromMarkdown(info.changelog)
    Spacer(Modifier.height(10.dp))
    // 限高 + 内部滚动：日志再长也只会占到这里，不至于把弹窗撑满一屏。
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(max = CHANGELOG_MAX_HEIGHT)
                .verticalScroll(rememberScrollState()),
    ) {
      Text(
          text = changelog,
          fontSize = 12.sp,
          lineHeight = 18.sp,
          color = scheme.onSurfaceVariantSummary,
      )
    }
    if (changelog.length > CHANGELOG_HINT_THRESHOLD) {
      Spacer(Modifier.height(6.dp))
      Text(
          text = "可上下滑动查看完整说明",
          fontSize = 11.sp,
          color = scheme.onSurfaceVariantSummary,
      )
    }
  }
  Spacer(Modifier.height(16.dp))
  Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    DialogButton(
        text = "稍后",
        role = GlassDialogButtonRole.Normal,
        modifier = Modifier.weight(1f),
        onClick = onLater,
    )
    DialogButton(
        text = "去下载",
        role = GlassDialogButtonRole.Primary,
        modifier = Modifier.weight(1f),
        onClick = onDownload,
    )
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
