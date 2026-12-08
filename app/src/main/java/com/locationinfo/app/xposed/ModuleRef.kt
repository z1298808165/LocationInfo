package com.locationinfo.app.xposed

import io.github.libxposed.api.XposedModule

/**
 * 注入进程里「当前模块实例」的入口（`XposedInterface` 的实现）。
 *
 * 为什么需要它：虚拟摄像头的素材走的是 LSPosed **远程文件**（`openRemoteFile`），而打开远程文件的方法是 `XposedInterface`
 * 上的实例方法，只有入口类持有它。`ModuleState` 故意不持有模块实例（它只是配置缓存）， 所以这里单独放一个极小的持有者，入口类启动时写一次。
 */
object ModuleRef {

  @Volatile private var instance: XposedModule? = null

  fun attach(module: XposedModule) {
    instance = module
  }

  fun get(): XposedModule? = instance
}
