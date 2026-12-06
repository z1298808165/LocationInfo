package com.locationinfo.app.ui.screens.about

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.locationinfo.app.R
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.FlowBackground
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 关于页：流彩背景 + Logo + 项目简介 + 免责声明。
 *
 * 背景用的是自绘的 [FlowBackground]（跟随主题强调色，浅色/深色都适用）， 所以这里不套 ScreenScaffold（它的不透明表面会盖住背景），返回按钮单独浮在左上角。
 */
@Composable
fun AboutPage(onBack: () -> Unit) {
  val context = LocalContext.current
  val version = remember {
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
        .getOrNull() ?: ""
  }
  val scheme = MiuixTheme.colorScheme
  val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

  Box(Modifier.fillMaxSize()) {
    FlowBackground(Modifier.fillMaxSize()) {
      Column(
          modifier =
              Modifier.fillMaxSize()
                  .verticalScroll(rememberScrollState())
                  .padding(
                      top = topInset + 64.dp,
                      bottom = bottomInset + 40.dp,
                      start = 20.dp,
                      end = 20.dp,
                  ),
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        // ---- Logo + 名称 ----
        Box(
            modifier =
                Modifier.size(104.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(scheme.surface.copy(alpha = 0.55f)),
            contentAlignment = Alignment.Center,
        ) {
          Image(
              painter = painterResource(R.drawable.ic_launcher_foreground),
              contentDescription = "LocationInfo",
              modifier = Modifier.size(76.dp),
          )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = "LocationInfo",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = scheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "LSPosed · 位置与传感器模拟",
            fontSize = 13.sp,
            color = scheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
        )
        if (version.isNotBlank()) {
          Spacer(Modifier.height(4.dp))
          Text(
              text = "版本 $version",
              fontSize = 12.sp,
              color = scheme.onSurfaceVariantSummary,
          )
        }

        Spacer(Modifier.height(26.dp))
        Block(title = "这个项目是什么") {
          AboutText.intro.forEachIndexed { index, text ->
            if (index > 0) Spacer(Modifier.height(10.dp))
            Paragraph(text)
          }
        }

        Spacer(Modifier.height(14.dp))
        Block(title = "免责声明") {
          AboutText.disclaimer.forEachIndexed { index, text ->
            if (index > 0) Spacer(Modifier.height(8.dp))
            Paragraph(text)
          }
        }

        Spacer(Modifier.height(22.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          // 检查更新：GitHub Releases 主源 + CDN 镜像备源
          UpdateEntry()
          // 重新查看引导：把 onboarded 置回 false，AppRoot 会重新显示引导页
          Box(
              modifier =
                  Modifier.clip(RoundedCornerShape(14.dp))
                      .background(scheme.surface.copy(alpha = 0.55f))
                      .clickable { AppStore.update { it.copy(onboarded = false) } }
                      .padding(horizontal = 18.dp, vertical = 11.dp),
          ) {
            Text(
                text = "重新查看引导",
                fontSize = 13.sp,
                color = scheme.primary,
            )
          }
        }

        Spacer(Modifier.height(26.dp))
        Text(
            text = "© 2026 LocationInfo · 仅供学习与交流",
            fontSize = 11.sp,
            color = scheme.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
        )
      }
    }

    // ---- 返回按钮：浮在左上角（页内没有不透明顶栏，避免盖住流彩背景）----
    Box(Modifier.padding(start = 12.dp, top = topInset + 8.dp)) {
      GlassIconButton(onClick = onBack) {
        AppIcon(
            icon = R.drawable.ic_back,
            contentDescription = "返回",
            tint = MiuixTheme.colorScheme.onSurface,
        )
      }
    }
  }
}

/** 半透明圆角文本块：让流彩背景在下方透出来，同时保证文字对比度。 */
@Composable
private fun Block(title: String, content: @Composable () -> Unit) {
  val scheme = MiuixTheme.colorScheme
  Column(
      modifier =
          Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(20.dp))
              .background(scheme.surface.copy(alpha = 0.62f))
              .padding(horizontal = 18.dp, vertical = 16.dp),
  ) {
    Text(
        text = title,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        color = scheme.onSurface,
    )
    Spacer(Modifier.height(10.dp))
    content()
  }
}

@Composable
private fun Paragraph(text: String) {
  Text(
      text = text,
      fontSize = 13.sp,
      lineHeight = 21.sp,
      color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
  )
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.NumberedParagraph(text: String) {
  Spacer(Modifier.height(8.dp))
  Paragraph(text)
}
