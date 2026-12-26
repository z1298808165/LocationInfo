package com.locationinfo.app.ui.screens.coverage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.network.COVERAGE_DRAFT_TAG
import com.locationinfo.app.core.network.CoverageCredentials
import com.locationinfo.app.core.network.CoverageDraft
import com.locationinfo.app.core.network.CoverageProblem
import com.locationinfo.app.core.network.CoverageQueryGuard
import com.locationinfo.app.core.network.CoverageSource
import com.locationinfo.app.data.AppLog
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.CoverageApi
import com.locationinfo.app.data.CoverageAsyncResult
import com.locationinfo.app.data.CoverageCredentialsStore
import com.locationinfo.app.ui.components.AppDialog
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.PrimaryButton
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.topBarScroll
import kotlinx.coroutines.CancellationException
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CoverageSettingsScreen(onBack: () -> Unit) {
  val stored by CoverageCredentialsStore.credentials.collectAsState()
  val messenger = rememberMessenger()
  var wigleName by remember { mutableStateOf(stored.wigleName) }
  var wigleToken by remember { mutableStateOf(stored.wigleToken) }
  var openCellIdKey by remember { mutableStateOf(stored.openCellIdKey) }
  var consent by remember { mutableStateOf(stored.consent) }

  fun save() {
    val changed = CoverageCredentials(wigleName, wigleToken, openCellIdKey, consent)
    if (!CoverageCredentialsStore.save(changed)) {
      messenger.show("凭据保存失败，请重试")
      return
    }
    AppLog.add("Coverage", "本地服务凭据已更新")
    messenger.show(
        if (consent && (changed.hasWiGle() || changed.hasOpenCellId())) "凭据已保存"
        else "凭据已保存；查询前请确认网络查询授权",
    )
  }

  ScreenScaffold(
      title = "网络数据服务",
      subtitle = "WiGLE 与 OpenCelliD",
      onBack = onBack,
      actions = {
        GlassIconButton(onClick = ::save) {
          Text(
              text = "保存",
              color = MiuixTheme.colorScheme.primary,
              fontSize = MiuixTheme.textStyles.button.fontSize,
          )
        }
      },
  ) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding),
    ) {
      PreferenceGroup("凭据状态") {
        InfoPreference("WiGLE", if (stored.hasWiGle()) "已配置" else "未配置")
        InfoPreference("OpenCelliD", if (stored.hasOpenCellId()) "已配置" else "未配置")
      }
      VerticalGap()
      FormGroup {
        LabeledField(
            label = "WiGLE API Name",
            value = wigleName,
            onValueChange = { wigleName = it },
            clearContentDescription = "清除 WiGLE API Name",
        )
        LabeledField(
            label = "WiGLE API Token",
            value = wigleToken,
            onValueChange = { wigleToken = it },
            clearContentDescription = "清除 WiGLE API Token",
        )
        LabeledField(
            label = "OpenCelliD API Key",
            value = openCellIdKey,
            onValueChange = { openCellIdKey = it },
            clearContentDescription = "清除 OpenCelliD API Key",
        )
      }
      PreferenceHint("仅由管理端调用官方只读接口。凭据单独加密保存，不会随模拟模板下发；请勿共享账号或 Token。")
      VerticalGap()
      PreferenceGroup("网络查询授权") {
        SwitchPreference(
            title = "我接受对应服务的数据使用条款",
            checked = consent,
            onCheckedChange = { consent = it },
        )
      }
      PreferenceHint(
          "查询会把虚拟位置附近的范围发送给服务商。WiGLE 受其 EULA 约束，商业用途须取得相应授权；OpenCelliD 数据为 CC BY-SA 4.0。",
      )
      VerticalGap(24)
    }
  }
}

internal fun coverageFailureMessage(problem: CoverageProblem, source: CoverageSource): String =
    when (problem) {
      CoverageProblem.MISSING_CREDENTIALS -> "请先在「网络数据服务」填写${source.label}凭据"
      CoverageProblem.NO_CONSENT -> "请先在「网络数据服务」确认网络查询授权"
      CoverageProblem.INVALID_LOCATION -> "虚拟位置无效，请检查经纬度"
      CoverageProblem.NO_MATCHES -> "该范围内未查到${source.label}记录，请换个位置重试"
      CoverageProblem.NO_SIMULATABLE_RECORDS -> "查到了记录，但没有可保存的有效制式或小区编号"
      CoverageProblem.INVALID_CREDENTIALS -> "凭据无效或无权限，请检查 ${source.label} 配置"
      CoverageProblem.ACCOUNT_UNAVAILABLE ->
          if (source == CoverageSource.WIGLE) "WiGLE 账号需要先验证邮箱，请检查账号设置后重试"
          else "${source.label} 账号当前不可用，请检查账号状态后重试"
      CoverageProblem.SERVICE_UNAVAILABLE -> "${source.label} 服务暂时不可用，请稍后重试"
      CoverageProblem.RATE_LIMITED -> "${source.label} 查询额度已用尽，请稍后再试"
      CoverageProblem.INVALID_REQUEST -> "查询范围或参数被服务商拒绝，请缩小范围后重试"
      CoverageProblem.SERVER_ERROR -> "${source.label} 暂时不可用，请稍后再试"
      CoverageProblem.NETWORK_ERROR -> "网络连接失败，请检查网络后重试"
      CoverageProblem.INVALID_RESPONSE -> "服务商返回了无法识别的响应，未保存模板"
    }

/** The page owns the running query; replacing pending cancels LaunchedEffect's request. */
private class CoverageRequest(
    val token: Long,
    val credentials: CoverageCredentials,
    val snapshot: AppConfig,
    val tick: SimTick?,
    val root: String,
)

@Composable
internal fun CoverageQueryButton(
    source: CoverageSource,
    onDraft: (CoverageDraft.Cellular, String) -> Unit,
    onMessage: (String) -> Unit,
) {
  val savedCredentials by CoverageCredentialsStore.credentials.collectAsState()
  val guard = remember(source) { CoverageQueryGuard() }
  var running by remember(source) { mutableStateOf(false) }
  var pending by remember(source) { mutableStateOf<CoverageRequest?>(null) }
  val messageState by rememberUpdatedState(onMessage)
  val draftState by rememberUpdatedState(onDraft)
  LaunchedEffect(source, pending) {
    val request = pending ?: return@LaunchedEffect
    try {
      val response =
          try {
            CoverageApi.queryDraft(
                source,
                request.credentials,
                request.snapshot,
                request.tick,
                request.root,
            )
          } catch (t: Throwable) {
            if (t is CancellationException) throw t
            CoverageAsyncResult(null, t.javaClass.simpleName)
          }
      val outcome = response.outcome
      if (outcome == null && pending === request) {
        AppLog.add("Coverage", "${source.label} 查询异常，未修改模板：${response.failure}")
      }
      val current = guard.isCurrent(request.token) && pending === request
      val cell = if (current) outcome?.draft as? CoverageDraft.Cellular else null
      val preview =
          cell?.let {
            coverageDraftText(
                { current },
                it.notice,
                it.profile,
            )
          }
      if (cell != null && preview != null) {
        draftState(cell, preview)
        messageState("查询成功，请确认草稿；尚未写入模板")
      } else if (pending === request) {
        messageState(
            coverageFailureMessage(outcome?.problem ?: CoverageProblem.NETWORK_ERROR, source),
        )
      }
    } finally {
      if (pending === request) {
        guard.release(request.token)
        pending = null
        running = false
      }
    }
  }
  PrimaryButton(
      text = if (running) "查询中…" else "从 ${source.label} 查询附近网络",
      enabled = !running,
      modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
      onClick = button@{
            val token = guard.begin()
            if (token != null) {
              if (!savedCredentials.consent) {
                guard.release(token)
                messageState(coverageFailureMessage(CoverageProblem.NO_CONSENT, source))
                return@button
              }
              val hasCredentials =
                  when (source) {
                    CoverageSource.WIGLE -> savedCredentials.hasWiGle()
                    CoverageSource.OPENCELLID -> savedCredentials.hasOpenCellId()
                  }
              if (!hasCredentials) {
                guard.release(token)
                messageState(coverageFailureMessage(CoverageProblem.MISSING_CREDENTIALS, source))
                return@button
              }
              val root = "$COVERAGE_DRAFT_TAG$token-${AppStore.newId()}"
              pending =
                  CoverageRequest(
                      token,
                      savedCredentials,
                      AppStore.config.value,
                      AppLog.tick.value,
                      root,
                  )
              running = true
            }
          },
  )
}

/** Confirm fetched data in a draft, not a live template or a running service. */
@Composable
internal fun CoverageDraftDialog(
    title: String,
    summary: String,
    detail: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
  AppDialog(title = title, onDismiss = onDismiss, summary = summary) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
          text = detail,
          color = MiuixTheme.colorScheme.onBackground,
          fontSize = MiuixTheme.textStyles.body2.fontSize,
      )
    }
    Spacer(Modifier.width(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      GlassDialogButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
        Text("取消", style = MiuixTheme.textStyles.button)
      }
      GlassDialogButton(
          onClick = onConfirm,
          modifier = Modifier.weight(1f),
          role = GlassDialogButtonRole.Primary,
      ) {
        Text(confirmText, style = MiuixTheme.textStyles.button)
      }
    }
  }
}
