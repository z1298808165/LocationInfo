package com.locationinfo.app.xposed.hooks.stealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `/proc` 内容清洗的纯逻辑。
 *
 * 现场验证的限制：真机（KernelSU + Android 15 模拟器）的挂载表里本来就没有 magisk / lspd 条目， 所以「打开环境隐藏后 mounts
 * 变干净」在设备上看不出差别；这里用单测直接锁住清洗规则本身。
 */
class ProcFilterTest {

  @Test
  fun `mounts drops magisk and module mounts`() {
    val input =
        """
        /dev/block/dm-0 / ext4 ro 0 0
        magisk /system overlay rw 0 0
        /dev/block/loop0 /data/adb/modules/lsposed ext4 rw 0 0
        /dev/block/dm-1 /data/user/0/com.locationinfo.app ext4 rw 0 0
        tmpfs /dev tmpfs rw 0 0
        """
            .trimIndent()
    val out = ProcFilter.sanitize("/proc/self/mounts", input)
    assertFalse("magisk 挂载必须删掉", out.contains("magisk", ignoreCase = true))
    assertFalse("/data/adb 挂载必须删掉", out.contains("/data/adb"))
    assertFalse("本模块目录必须删掉", out.contains("com.locationinfo.app"))
    assertTrue("普通挂载要保留", out.contains("/dev/block/dm-0 / ext4"))
    assertTrue("tmpfs 要保留", out.contains("tmpfs /dev tmpfs"))
  }

  @Test
  fun `mountinfo drops adb overlays`() {
    val input =
        """
        35 34 254:0 / / ro,relatime shared:1 - ext4 /dev/block/dm-0 ro
        36 35 0:18 / /dev rw,nosuid shared:2 - tmpfs tmpfs rw
        37 36 0:19 / /mnt/x rw shared:3 - overlay overlay rw lowerdir=/data/adb/modules/x
        """
            .trimIndent()
    val out = ProcFilter.sanitize("/proc/self/mountinfo", input)
    assertTrue(out.contains("/dev/pts") || out.contains("tmpfs"))
    assertFalse(out.contains("/data/adb"))
  }

  @Test
  fun `status rewrites tracer pid only`() {
    val input = "Name:\tprobe\nTracerPid:\t4242\nState:\tS (sleeping)\n"
    val out = ProcFilter.sanitize("/proc/self/status", input)
    assertTrue(out.contains("TracerPid:\t0"))
    assertFalse(out.contains("4242"))
    assertTrue("其它字段原样保留", out.contains("State:\tS (sleeping)"))
  }

  @Test
  fun `maps drops framework and module mappings`() {
    val input =
        """
        7b00-7b10 r-xp 00000000 fd:00 1 /system/lib64/libc.so
        7b10-7b20 r-xp 00000000 fd:00 2 /data/adb/lspd/lib/liblspd.so
        7b20-7b30 r--p 00000000 fd:00 3 /data/app/~~x==/com.locationinfo.app-y==/base.apk
        """
            .trimIndent()
    val out = ProcFilter.sanitize("/proc/self/maps", input)
    assertTrue(out.contains("libc.so"))
    assertFalse(out.contains("liblspd"))
    assertFalse(out.contains("locationinfo"))
  }

  @Test
  fun `empty and single line inputs`() {
    assertEquals("", ProcFilter.sanitize("/proc/self/mounts", ""))
    assertEquals("", ProcFilter.sanitize("/proc/self/status", ""))
    val one = ProcFilter.sanitize("/proc/self/status", "TracerPid:\t7")
    assertEquals("TracerPid:\t0\n", one)
  }
}
