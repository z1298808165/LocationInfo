package com.locationinfo.app.xposed.util

import android.net.LocalSocket
import android.net.LocalSocketAddress

/**
 * Pulls the manager's current configuration over the abstract unix socket published by
 * [com.locationinfo.app.data.SnapshotServer].
 */
object SnapshotClient {

  const val SOCKET_NAME = "com.locationinfo.app.snapshot"

  fun fetch(timeoutMs: Int = 600): String? {
    var socket: LocalSocket? = null
    return try {
      socket = LocalSocket()
      socket.connect(LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
      socket.soTimeout = timeoutMs
      socket.inputStream.readBytes().toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
    } catch (t: Throwable) {
      null
    } finally {
      runCatching { socket?.close() }
    }
  }
}
