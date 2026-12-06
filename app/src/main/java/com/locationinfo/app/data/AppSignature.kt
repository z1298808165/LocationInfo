package com.locationinfo.app.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * 本机安装包的签名信息。
 *
 * 高德「Android 平台」的 AppKey 绑定的是**包名 + 签名 SHA1**，用户必须照着自己的安装包填写； 而 debug 包与 release 包用的是不同的
 * keystore（SHA1 不同），所以这里直接读当前安装包实际的 签名证书来算，而不是在文档里写死一个值。
 */
object AppSignature {

  /** 高德控制台要求的 SHA1 写法：大写、冒号分隔，例如 `A1:B2:...` */
  fun sha1List(context: Context): List<String> {
    val signatures = runCatching { collectSignatures(context) }.getOrElse { emptyList() }
    return signatures.map { bytes ->
      val digest = MessageDigest.getInstance("SHA-1")
      digest.digest(bytes).joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }
  }

  /** 当前安装包是否 debug 签名（debug keystore 的 SHA1 一换机器就变，提示用户注意）。 */
  fun isDebugBuild(context: Context): Boolean =
      (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

  private fun collectSignatures(context: Context): List<ByteArray> {
    val pm = context.packageManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
      // 多证书签名时会有多个签名者，全部返回让用户自己挑
      info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
    } else {
      @Suppress("DEPRECATION")
      val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
      @Suppress("DEPRECATION") info.signatures?.map { it.toByteArray() }.orEmpty()
    }
  }
}
