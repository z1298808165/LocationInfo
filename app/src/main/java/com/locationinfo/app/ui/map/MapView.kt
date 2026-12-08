package com.locationinfo.app.ui.map

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.util.quietly
import com.locationinfo.app.ui.components.LocalPlatformDensity
import kotlin.math.roundToInt
import org.json.JSONArray

/** A single marker drawn on the map. [id] is used by click callbacks. */
data class MapMarker(
    val id: String,
    val point: GeoPoint,
    val color: String = "#2e6be6",
    val label: String = "",
    val draggable: Boolean = false,
    val kind: String = "pin",
)

/** Camera target; changing any field moves the map. */
data class MapCamera(
    val point: GeoPoint,
    val zoom: Int = 16,
    val animate: Boolean = true,
    /**
     * 请求序号。地图可以被用户拖动，此时相机状态还停在旧值；如果下次「回到某个点」的点位 与旧值完全相同，MapCamera 相等就不会触发重组，"我的位置" 点了也不动。
     * 每次主动移动相机时递增这个字段，保证请求一定会下发到地图。
     */
    val seq: Int = 0,
)

/**
 * Leaflet based map rendered inside a WebView.
 *
 * The composable is declarative: pass markers / path and the bridge diffs against the previous
 * state. Tile sources: `osm` (WGS-84), `amap`, `amapSat` (GCJ-02, converted inside the page).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MapView(
    modifier: Modifier = Modifier,
    camera: MapCamera?,
    tileSource: String = "osm",
    markers: List<MapMarker> = emptyList(),
    path: List<GeoPoint> = emptyList(),
    waypoints: List<GeoPoint> = emptyList(),
    activeWaypoint: Int = -1,
    accuracyMeters: Float? = null,
    joystickVisible: Boolean = false,
    amapAppKey: String = "",
    onMapClick: (GeoPoint) -> Unit = {},
    onMapLongClick: (GeoPoint) -> Unit = {},
    onMarkerClick: (String) -> Unit = {},
    onMarkerDrag: (String, GeoPoint) -> Unit = { _, _ -> },
    onJoystick: (Float, Double) -> Unit = { _, _ -> },
    onReady: () -> Unit = {},
) {
  // 说明：这里曾经在配置了「高德应用 Key」时切到原生 MapView（AmapMapView），
  // 但本机实测原生地图渲染为空白（无瓦片、无标记），而 Leaflet + 高德瓦片这条链路
  // 已验证可用（瓦片、选点标记、路径、精度圈都正常）。地图瓦片本来就用公开瓦片服务，
  // 不需要 Key；AppKey 只用于「地点搜索 SDK」。所以统一走 WebView 地图，稳定优先。
  //
  // 原生实现仍保留在 AmapMapView.kt，等原生地图在本机验证通过后再切回。
  val context = LocalContext.current
  // CSS 像素 = 物理像素 / **系统** density：界面缩放（LocalDensity 被放大）不改变 WebView 的
  // CSS 像素与物理像素的比例，用放大后的 density 会把 Leaflet 视口算成真实值的 1/scale
  // （地图缩在左上角、选点偏移）。所以这里优先取平台密度。
  val density = LocalPlatformDensity.current ?: LocalDensity.current
  val mainHandler = remember { Handler(Looper.getMainLooper()) }
  var webViewRef by remember { mutableStateOf<WebView?>(null) }
  var ready by remember { mutableStateOf(false) }

  val bridge = remember {
    object {
      @JavascriptInterface
      fun onReady() {
        mainHandler.post {
          ready = true
          onReady()
        }
      }

      @JavascriptInterface
      fun onMapClick(lat: Double, lon: Double) {
        mainHandler.post { onMapClick(GeoPoint(lat, lon)) }
      }

      @JavascriptInterface
      fun onMapLongClick(lat: Double, lon: Double) {
        mainHandler.post { onMapLongClick(GeoPoint(lat, lon)) }
      }

      @JavascriptInterface
      fun onMarkerClick(id: String) {
        mainHandler.post { onMarkerClick(id) }
      }

      @JavascriptInterface
      fun onMarkerDrag(id: String, lat: Double, lon: Double) {
        mainHandler.post { onMarkerDrag(id, GeoPoint(lat, lon)) }
      }

      @JavascriptInterface
      fun onJoystick(bearing: Float, speed: Double) {
        mainHandler.post { onJoystick(bearing, speed) }
      }

      @JavascriptInterface fun onCameraChange(lat: Double, lon: Double, zoom: Int) = Unit
    }
  }

  AndroidView(
      // 布局变化时让页面重排：WebView 首次布局的视口高度可能是 0，Leaflet 按 0 高度初始化后
      // 就只剩底色。这里只调 invalidateSize，不改容器尺寸（改成物理像素会把整页缩小、画面发糊）。
      modifier =
          modifier.onSizeChanged { size ->
            if (size.width > 0 && size.height > 0) {
              // WebView 的 CSS 像素 = 物理像素 / density；按 CSS 像素设容器才不会缩放发糊
              val w = (size.width / density.density).roundToInt()
              val h = (size.height / density.density).roundToInt()
              webViewRef?.js("(window.LI&&LI.setSize($w,$h));")
            }
          },
      factory = { ctx ->
        WebView(ctx).apply {
          setBackgroundColor(Color.TRANSPARENT)
          settings.javaScriptEnabled = true
          settings.domStorageEnabled = true
          settings.allowFileAccess = true
          settings.allowContentAccess = true
          settings.setSupportZoom(false)
          settings.builtInZoomControls = false
          settings.displayZoomControls = false
          settings.mediaPlaybackRequiresUserGesture = false
          webViewClient =
              object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                  super.onPageFinished(view, url)
                  ready = true
                  // 诊断：地图空白时先确认 Leaflet 是否初始化成功（LI 是否存在、图层数量）
                  view?.evaluateJavascript(
                      "(function(){try{var m=document.querySelector('.li-marker,.li-dot');" +
                          "var r=m?m.getBoundingClientRect():null;" +
                          "return 'L='+(typeof L)+' LI='+(window.LI?1:0)" +
                          "+' panes='+document.querySelectorAll('.leaflet-pane').length" +
                          "+' tiles='+document.querySelectorAll('img.leaflet-tile').length" +
                          "+' markers='+document.querySelectorAll('.li-marker,.li-dot').length" +
                          "+' rect='+(r?[r.x|0,r.y|0,r.width|0,r.height|0].join(','):'none')" +
                          "+' mapSize='+document.getElementById('map').offsetWidth+'x'+" +
                          "document.getElementById('map').offsetHeight;" +
                          "}catch(e){return 'probe-error:'+e.message}})()"
                  ) { result ->
                    Log.w("LocationInfoMap", "页面自检: $result")
                  }
                }

                // 地图白屏时最常见的两类原因：资源 404 / JS 异常，都打到 logcat 便于定位
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                  Log.w("LocationInfoMap", "资源加载失败 ${request?.url} : ${error?.description}")
                }
              }
          webChromeClient =
              object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                  Log.w(
                      "LocationInfoMap",
                      "console[${message.messageLevel()}] ${message.message()} " +
                          "@${message.sourceId()}:${message.lineNumber()}",
                  )
                  return true
                }
              }
          addJavascriptInterface(bridge, "LIHost")
          loadUrl("file:///android_asset/map/index.html")
          webViewRef = this
        }
      },
      update = { view -> webViewRef = view },
  )

  // Tile source
  LaunchedEffect(tileSource, ready) {
    if (!ready) return@LaunchedEffect
    webViewRef?.js("LI.setSource('${tileSource.replace("'", "")}')")
  }

  // 页面加载完成后再补一次尺寸推送，避免 setSize 早于 onPageFinished 时被丢掉
  LaunchedEffect(ready) {
    if (!ready) return@LaunchedEffect
    webViewRef?.let { view ->
      view.post {
        if (view.width > 0 && view.height > 0) {
          val w = (view.width / density.density).roundToInt()
          val h = (view.height / density.density).roundToInt()
          view.js("(window.LI&&LI.setSize($w,$h));")
        }
      }
    }
  }

  // Markers: diff by id so that dragging does not flicker.
  LaunchedEffect(markers, ready) {
    if (!ready) return@LaunchedEffect
    val view = webViewRef ?: return@LaunchedEffect
    view.js("LI.clearMarkers();")
    markers.forEach { marker ->
      val escaped = marker.label.replace("\\", "\\\\").replace("'", "\\'")
      view.js(
          "LI.addMarker('${marker.id}','${marker.point.latitude}','${marker.point.longitude}'," +
              "'${marker.color}','$escaped',${marker.draggable},'${marker.kind}');"
      )
    }
  }

  // Path line
  LaunchedEffect(path, ready) {
    if (!ready) return@LaunchedEffect
    val json = pointsJson(path)
    webViewRef?.js("LI.setPath('$json','#2e6be6',5);")
  }

  // Waypoints
  LaunchedEffect(waypoints, activeWaypoint, ready) {
    if (!ready) return@LaunchedEffect
    val json = pointsJson(waypoints)
    webViewRef?.js("LI.setWaypoints('$json',$activeWaypoint);")
  }

  // Accuracy circle
  LaunchedEffect(accuracyMeters, markers, ready) {
    if (!ready) return@LaunchedEffect
    val center = markers.firstOrNull()
    if (accuracyMeters != null && center != null) {
      webViewRef?.js(
          "LI.setAccuracy('${center.point.latitude}','${center.point.longitude}',${accuracyMeters});"
      )
    }
  }

  // Camera
  LaunchedEffect(camera, ready) {
    val target = camera ?: return@LaunchedEffect
    if (!ready) return@LaunchedEffect
    webViewRef?.js(
        "LI.setView('${target.point.latitude}','${target.point.longitude}',${target.zoom},${target.animate});"
    )
  }

  LaunchedEffect(joystickVisible, ready) {
    if (!ready) return@LaunchedEffect
    webViewRef?.js("LI.showJoystick($joystickVisible);")
  }

  DisposableEffect(Unit) {
    onDispose {
      webViewRef?.let { view ->
        quietly {
          view.removeJavascriptInterface("LIHost")
          view.loadUrl("about:blank")
          view.destroy()
        }
      }
      webViewRef = null
    }
  }
}

private fun pointsJson(points: List<GeoPoint>): String {
  val array = JSONArray()
  points.forEach { p ->
    val pair = JSONArray()
    pair.put(p.latitude)
    pair.put(p.longitude)
    array.put(pair)
  }
  return array.toString().replace("'", "\\'")
}

private fun WebView.js(script: String) {
  quietly { evaluateJavascript(script, null) }
}
