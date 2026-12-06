package com.locationinfo.app.ui.screens.onboarding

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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.locationinfo.app.R
import com.locationinfo.app.ui.components.FlowBackground
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.screens.about.AboutText
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 第三页（声明页）要求的最短阅读时间。 */
private const val READ_SECONDS = 30

/**
 * 首次启动引导：流彩背景 + 三页说明。
 *
 * 第 1 页 Logo / 第 2 页功能简介 / 第 3 页「使用须知」= 「关于」页的完整正文， 并且强制：**读满 30 秒 + 滑动到底 + 勾选同意** 才能进入应用。
 */
@Composable
fun OnboardingScreen(onFinish: () -> Unit) {
  val scheme = MiuixTheme.colorScheme
  val pagerState = rememberPagerState(pageCount = { 3 })
  val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
  val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

  FlowBackground(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset)) {
      HorizontalPager(state = pagerState, modifier = Modifier.weight(1f)) { page ->
        // 翻页时轻微缩放 + 淡出，避免硬切
        val offset =
            ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction).coerceIn(
                -1f,
                1f,
            )
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer {
                      val distance = kotlin.math.abs(offset)
                      alpha = 1f - distance * 0.55f
                      val scale = 1f - distance * 0.08f
                      scaleX = scale
                      scaleY = scale
                    }
                    .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
          when (page) {
            0 -> IntroPage()
            1 -> FeaturePage()
            else -> DisclaimerPage(onFinish = onFinish)
          }
        }
      }

      // 底部：前两页显示页码点；第三页的按钮在页面里（需要跟随阅读门槛），这里只留一点间距
      if (pagerState.currentPage != 2) {
        Box(
            modifier = Modifier.fillMaxWidth().height(92.dp).padding(bottom = 28.dp),
            contentAlignment = Alignment.Center,
        ) {
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(3) { index ->
              val active = pagerState.currentPage == index
              Box(
                  Modifier.size(if (active) 8.dp else 6.dp)
                      .clip(CircleShape)
                      .background(
                          if (active) scheme.primary else scheme.onSurface.copy(alpha = 0.25f),
                          CircleShape,
                      )
              )
            }
          }
        }
      } else {
        Spacer(Modifier.height(10.dp))
      }
    }
  }
}

@Composable
private fun IntroPage() {
  val scheme = MiuixTheme.colorScheme
  Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Box(
        modifier =
            Modifier.size(112.dp)
                .clip(RoundedCornerShape(30.dp))
                .background(scheme.surface.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
      Image(
          painter = painterResource(R.drawable.ic_launcher_foreground),
          contentDescription = AboutText.APP_NAME,
          modifier = Modifier.size(82.dp),
      )
    }
    Spacer(Modifier.height(22.dp))
    Text(
        text = AboutText.APP_NAME,
        fontSize = 26.sp,
        fontWeight = FontWeight.Bold,
        color = scheme.onSurface,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = AboutText.TAGLINE,
        fontSize = 14.sp,
        color = scheme.onSurfaceVariantSummary,
        textAlign = TextAlign.Center,
    )
  }
}

@Composable
private fun FeaturePage() {
  val scheme = MiuixTheme.colorScheme
  Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
    Text(text = "它能做什么", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = scheme.onSurface)
    Spacer(Modifier.height(16.dp))
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(scheme.surface.copy(alpha = 0.62f))
                .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
      Text(
          text =
              "把坐标、基站、Wi-Fi、蓝牙与 NFC 的「环境」注入到已授权作用域内的应用里：\n\n" +
                  "· 定位：坐标 / 精度 / 海拔 / 坐标系，支持随机抖动\n" +
                  "· 基站：GSM / LTE / NR 服务小区与邻区\n" +
                  "· Wi-Fi：扫描列表、已连接网络与信号\n" +
                  "· 蓝牙：BLE 设备、广播与扫描结果\n" +
                  "· NFC：Reader Mode 标签与 NDEF 记录\n\n" +
                  "每项能力都能按应用单独开关；没有单独配置的应用跟随全局。\n" +
                  "所有配置只存在本机，不联网、不上传。",
          fontSize = 13.sp,
          lineHeight = 22.sp,
          color = scheme.onSurfaceVariantSummary,
      )
    }
  }
}

/**
 * 声明页：完整正文（与「关于」页同一份文案）+ 阅读门槛。
 *
 * 门槛 = 已读满 [READ_SECONDS] 秒 **且** 文本滚动到底；两条都满足后同意开关才可用， 勾选后才能点「进入应用」。
 */
@Composable
private fun DisclaimerPage(onFinish: () -> Unit) {
  val scheme = MiuixTheme.colorScheme
  var remaining by remember { mutableIntStateOf(READ_SECONDS) }
  val scrollState = rememberScrollState()
  val atEnd by remember { derivedStateOf { !scrollState.canScrollForward } }
  var agreed by remember { mutableStateOf(false) }
  val timeUp = remaining <= 0
  val canAgree = timeUp && atEnd

  LaunchedEffect(Unit) {
    while (remaining > 0) {
      delay(1000)
      remaining -= 1
    }
  }

  Column(Modifier.fillMaxWidth()) {
    Text(text = "使用须知", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = scheme.onSurface)
    Spacer(Modifier.height(12.dp))
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .weight(1f, fill = false)
                .clip(RoundedCornerShape(20.dp))
                .background(scheme.surface.copy(alpha = 0.62f))
                .verticalScroll(scrollState)
                .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
      AboutText.intro.forEachIndexed { index, text ->
        if (index > 0) Spacer(Modifier.height(10.dp))
        Text(
            text = text,
            fontSize = 13.sp,
            lineHeight = 21.sp,
            color = scheme.onSurfaceVariantSummary,
        )
      }
      Spacer(Modifier.height(14.dp))
      AboutText.disclaimer.forEachIndexed { index, text ->
        if (index > 0) Spacer(Modifier.height(8.dp))
        Text(
            text = text,
            fontSize = 13.sp,
            lineHeight = 21.sp,
            color = scheme.onSurfaceVariantSummary,
        )
      }
      Spacer(Modifier.height(10.dp))
      Text(
          text = AboutText.FOOTER,
          fontSize = 11.sp,
          color = scheme.onSurfaceVariantSummary,
          modifier = Modifier.fillMaxWidth(),
          textAlign = TextAlign.Center,
      )
    }

    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
          text = if (timeUp) "阅读时长已满足" else "还需阅读 $remaining 秒",
          fontSize = 12.sp,
          color = if (timeUp) scheme.onSurfaceVariantSummary else scheme.error,
      )
      Text(
          text = if (atEnd) "已读到底部" else "请滑动阅读至底部",
          fontSize = 12.sp,
          color = if (atEnd) scheme.onSurfaceVariantSummary else scheme.error,
      )
    }

    Spacer(Modifier.height(8.dp))
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.surface.copy(alpha = 0.55f))
                .clickable(enabled = canAgree) { agreed = !agreed }
                .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
          text = "我已阅读并同意上述全部内容",
          fontSize = 13.sp,
          color =
              when {
                canAgree -> scheme.onSurface
                else -> scheme.onSurfaceVariantSummary.copy(alpha = 0.6f)
              },
          modifier = Modifier.weight(1f),
      )
      Switch(checked = agreed, onCheckedChange = { if (canAgree) agreed = it }, enabled = canAgree)
    }

    Spacer(Modifier.height(10.dp))
    PrimaryButton(
        text = "进入应用",
        onClick = onFinish,
        enabled = canAgree && agreed,
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    )
  }
}
