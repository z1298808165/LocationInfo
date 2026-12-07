package com.locationinfo.app.xposed.hooks.stealth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PathGuard.isBlockedPath] 的路径判定。
 *
 * 这些断言锁定「哪些路径必须藏、哪些必须放」：改关键字 / 前缀时先跑这里， 别在真机上用「某个应用拿不到数据」来发现过杀。
 */
class PathGuardTest {

  @Test
  fun `root and magisk paths are blocked`() {
    assertTrue(PathGuard.isBlockedPath("/system/xbin/su"))
    assertTrue(PathGuard.isBlockedPath("/system/bin/su"))
    assertTrue(PathGuard.isBlockedPath("/sbin/su"))
    assertTrue(PathGuard.isBlockedPath("/data/adb/magisk"))
    assertTrue(PathGuard.isBlockedPath("/data/adb/modules/zygisk_lsposed"))
    assertTrue(PathGuard.isBlockedPath("/data/adb/ksu"))
  }

  @Test
  fun `module data dirs are blocked regardless of build suffix`() {
    // 前缀/关键字由 BuildConfig.APPLICATION_ID 生成：这里必须跟着 build variant 走，
    // 否则 `.dev` 调试包跑测试会误报（release 包名不是它自己的包名）。
    val pkg = com.locationinfo.app.BuildConfig.APPLICATION_ID
    assertTrue(PathGuard.isBlockedPath("/data/data/$pkg/files/x"))
    assertTrue(PathGuard.isBlockedPath("/data/user/0/$pkg/shared_prefs/config.xml"))
    assertTrue(PathGuard.isBlockedPath("/data/user_de/0/$pkg/code_cache"))
  }

  @Test
  fun `tooling traces are blocked`() {
    assertTrue(PathGuard.isBlockedPath("/data/local/tmp/frida-server"))
    assertTrue(PathGuard.isBlockedPath("/data/local/tmp/re.frida.server"))
    assertTrue(PathGuard.isBlockedPath("/system/lib64/libxposed.so"))
  }

  @Test
  fun `ordinary paths are not blocked`() {
    assertFalse(PathGuard.isBlockedPath("/system/framework/framework.jar"))
    assertFalse(PathGuard.isBlockedPath("/data/user/0/com.tencent.mm/files"))
    assertFalse(PathGuard.isBlockedPath("/storage/emulated/0/DCIM"))
    assertFalse(PathGuard.isBlockedPath(""))
    assertFalse(PathGuard.isBlockedPath(null))
  }

  @Test
  fun `trailing slash is normalized`() {
    assertTrue(PathGuard.isBlockedPath("/data/adb/magisk/"))
    assertFalse(PathGuard.isBlockedPath("/data/data/com.tencent.mm/"))
  }
}
