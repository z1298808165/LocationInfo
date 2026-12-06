package com.locationinfo.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.SnackbarResult

/**
 * 应用级 Snackbar 宿主（由 `AppRoot` 的根 `Scaffold` 提供）。
 *
 * 为什么不用 `Toast`：Toast 是系统层视图，不跟 MIUIX 主题 / 深色 / 圆角 / 字体，也不压在玻璃底栏之上， 而且不能带「撤销」这类动作。官方示例统一用
 * `Scaffold(snackbarHost = { SnackbarHost(state) })`。
 */
val LocalSnackbarHostState = staticCompositionLocalOf<SnackbarHostState?> { null }

/**
 * 页面里的提示入口：`messenger.show("已导入 12 个基站", actionLabel = "撤销") { … }`。
 *
 * 拿不到宿主（例如在非 `AppRoot` 的预览/测试环境）时静默忽略，不抛异常。
 */
@Stable
class Messenger
internal constructor(
    private val scope: CoroutineScope,
    private val host: SnackbarHostState?,
) {
  fun show(message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    val state = host ?: return
    scope.launch {
      val result =
          state.showSnackbar(
              message = message,
              actionLabel = actionLabel,
              duration = SnackbarDuration.Short,
          )
      if (result == SnackbarResult.ActionPerformed) onAction?.invoke()
    }
  }
}

/** 取当前页面的 [Messenger]（绑定调用方的组合作用域，页面销毁时提示协程一起取消）。 */
@Composable
fun rememberMessenger(): Messenger {
  val scope = rememberCoroutineScope()
  val host = LocalSnackbarHostState.current
  return remember(scope, host) { Messenger(scope, host) }
}
