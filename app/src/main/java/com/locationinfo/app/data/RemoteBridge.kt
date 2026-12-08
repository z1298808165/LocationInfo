package com.locationinfo.app.data

import android.content.Context
import android.content.SharedPreferences
import com.locationinfo.app.core.model.ConfigKeys
import com.locationinfo.app.core.util.quietly
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Bridge to the LSPosed daemon.
 *
 * When the module is enabled in LSPosed the daemon binds to this app and hands us an
 * [XposedService]; through it we obtain the shared preference group that the injected hooks read
 * with `XposedModule.getRemotePreferences`. Without the service we are in "offline" mode: the UI
 * still works, but hooks cannot receive configuration.
 */
object RemoteBridge {

  enum class Status {
    OFFLINE,
    CONNECTED,
  }

  private val _status = MutableStateFlow(Status.OFFLINE)
  val status: StateFlow<Status> = _status.asStateFlow()

  private val _scope = MutableStateFlow<List<String>>(emptyList())
  val scope: StateFlow<List<String>> = _scope.asStateFlow()

  private var initialized = false
  private var service: XposedService? = null
  private var prefs: SharedPreferences? = null

  fun init(context: Context) {
    if (initialized) return
    initialized = true
    val appContext = context.applicationContext
    runCatching {
          XposedServiceHelper.registerListener(
              object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                  this@RemoteBridge.service = service
                  prefs = runCatching { service.getRemotePreferences(ConfigKeys.GROUP) }.getOrNull()
                  _status.value = if (prefs != null) Status.CONNECTED else Status.OFFLINE
                  _scope.value = runCatching { service.scope }.getOrDefault(emptyList())
                  AppLog.add("LSPosed", "已连接模块服务，作用域 ${_scope.value.size} 个")
                  // 服务是异步绑定的：AppStore.init 里的第一次 publish 这时还没通道，
                  // 不在这里补一次，配置就永远停在 LSPosed 里的旧版本
                  // （表现为「界面上改了、目标应用还是老配置」）。
                  quietly { AppStore.publish() }
                }

                override fun onServiceDied(service: XposedService) {
                  if (this@RemoteBridge.service === service) {
                    this@RemoteBridge.service = null
                    prefs = null
                    _status.value = Status.OFFLINE
                    AppLog.add("LSPosed", "模块服务已断开")
                  }
                }
              }
          )
        }
        .onFailure { AppLog.add("LSPosed", "无法注册服务监听: ${it.javaClass.simpleName}") }
    @Suppress("UNUSED_VARIABLE") val unused = appContext
  }

  fun publishConfig(json: String): Boolean {
    val editor = prefs?.edit() ?: return false
    return runCatching {
          editor.putString(ConfigKeys.CONFIG, json).apply()
          true
        }
        .getOrDefault(false)
  }

  fun publishTick(json: String): Boolean {
    val editor = prefs?.edit() ?: return false
    return runCatching {
          editor.putString(ConfigKeys.TICK, json).apply()
          true
        }
        .getOrDefault(false)
  }

  fun isConnected(): Boolean = prefs != null

  /** Reads a value previously published by this app (used to verify the channel). */
  fun readBack(key: String): String? = runCatching { prefs?.getString(key, null) }.getOrNull()

  // ------------------------------------------------------------------ 作用域同步
  //
  // 模块内勾选应用只是把包名写进配置；真正决定「注入哪些进程」的是 LSPosed 的作用域。
  // libxposed 的服务接口提供了 requestScope / removeScope，可以在应用内直接改作用域：
  // 加入时 LSPosed 会弹一次系统确认（用户点允许才生效），移出则直接生效。

  /** 把包名加入 LSPosed 作用域；LSPosed 会弹确认框。返回 false 表示当前没有服务连接。 */
  fun requestScope(packages: List<String>): Boolean {
    val service = service ?: return false
    if (packages.isEmpty()) return false
    return runCatching {
          service.requestScope(
              packages,
              object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(scope: List<String>) {
                  _scope.value = scope
                  AppLog.add("LSPosed", "作用域已更新：${scope.size} 个应用（已包含 ${packages.joinToString()}）")
                }

                override fun onScopeRequestFailed(message: String) {
                  AppLog.add("LSPosed", "作用域更新被拒绝：$message")
                }
              },
          )
          true
        }
        .getOrElse {
          AppLog.add("LSPosed", "请求作用域失败: ${it.javaClass.simpleName}")
          false
        }
  }

  /** 从 LSPosed 作用域移除（不需要确认）。 */
  fun removeScope(packages: List<String>): Boolean {
    val service = service ?: return false
    if (packages.isEmpty()) return false
    return runCatching {
          service.removeScope(packages)
          _scope.value = runCatching { service.scope }.getOrDefault(_scope.value)
          AppLog.add("LSPosed", "已移出作用域：${packages.joinToString()}")
          true
        }
        .getOrElse {
          AppLog.add("LSPosed", "移出作用域失败: ${it.javaClass.simpleName}")
          false
        }
  }

  /** 服务是否可用（用于在界面上提示「可以同步到 LSPosed」）。 */
  fun canSyncScope(): Boolean = service != null

  /** 是否可以写远程文件（虚拟摄像头素材走这条通道）。 */
  fun canPushRemoteFiles(): Boolean = service != null

  /**
   * 把素材文件写进 LSPosed 的「远程文件」目录（`XposedService.openRemoteFile`）。
   *
   * 为什么不用导出的 `ContentProvider` 传素材：provider 是跨进程通用通道，但**部分应用解析不到**它 （真机/模拟器上都出现过
   * `FileNotFoundException: No content provider`，系统相机、部分加固应用）， 表现为预览一片黑；而且导出组件本身就是可以被第三方探测的攻击面。
   * LSPosed 的远程文件目录只有「本模块 + LSPosed」能读（SELinux 保护），注入进程用 `XposedInterface.openRemoteFile(name)`
   * 打开，任何目标应用都读到，与被注入的应用是谁无关。
   *
   * 返回 false 表示当前没有服务连接或写入失败（素材跨进程只有这一条通道，调用方据此提示用户）。
   */
  fun pushRemoteFile(name: String, file: java.io.File): Boolean {
    val service = service ?: return false
    if (!file.isFile) return false
    return runCatching {
          val descriptor = service.openRemoteFile(name)
          descriptor.use { pfd ->
            java.io.FileOutputStream(pfd.fileDescriptor).use { output ->
              file.inputStream().use { input -> input.copyTo(output) }
            }
          }
          true
        }
        .getOrElse {
          AppLog.add("LSPosed", "写远程文件失败（$name）: ${it.javaClass.simpleName}")
          false
        }
  }

  /** 删除一个远程文件（素材被删除时调用，避免旧素材一直占着 LSPosed 的目录）。 */
  fun deleteRemoteFile(name: String): Boolean {
    val service = service ?: return false
    return runCatching { service.deleteRemoteFile(name) }.getOrDefault(false)
  }

  /** 远程文件目录里现有文件名（排查「素材没同步过去」时用）。 */
  fun listRemoteFiles(): List<String> =
      runCatching { service?.listRemoteFiles()?.toList() ?: emptyList() }.getOrDefault(emptyList())
}
