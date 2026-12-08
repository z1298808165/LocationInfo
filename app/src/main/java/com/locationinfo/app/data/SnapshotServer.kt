package com.locationinfo.app.data

import android.net.LocalServerSocket
import android.net.LocalSocket
import com.locationinfo.app.core.model.AppConfig
import com.locationinfo.app.core.model.AppJson
import com.locationinfo.app.core.model.SimTick
import com.locationinfo.app.core.util.quietly
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Serves the current configuration / tick to injected processes over an abstract unix socket.
 *
 * Why not a ContentProvider: Android 11+ package visibility blocks `ContentResolver.call` from an
 * app that does not declare `<queries>` for the manager package, and we cannot modify target apps.
 * An abstract unix socket is not subject to package visibility, works in every injected process
 * (including system_server) and needs no permissions.
 */
object SnapshotServer {

  const val SOCKET_NAME = "com.locationinfo.app.snapshot"

  private var started = false

  fun start() {
    if (started) return
    started = true
    thread(name = "LocationInfo-Snapshot", isDaemon = true) {
      var server: LocalServerSocket? = null
      while (true) {
        try {
          if (server == null) {
            server = LocalServerSocket(SOCKET_NAME)
            AppLog.add("Snapshot", "快照服务已启动")
          }
          val client = server.accept()
          handle(client)
        } catch (t: Throwable) {
          quietly { server?.close() }
          server = null
          Thread.sleep(500)
        }
      }
    }
  }

  private fun handle(client: LocalSocket) {
    quietly {
      client.soTimeout = 800
      val payload =
          JSONObject().apply {
            put("config", AppJson.encodeToString(AppConfig.serializer(), AppStore.config.value))
            put("tick", AppJson.encodeToString(SimTick.serializer(), AppLog.tick.value))
          }
      client.outputStream.write(payload.toString().toByteArray())
      client.outputStream.flush()
    }
    quietly { client.close() }
  }
}
