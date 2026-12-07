package com.locationinfo.probe;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationManager;
import android.location.OnNmeaMessageListener;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.nfc.NfcAdapter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telephony.CellInfo;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 后端能力验证器：把模块要模拟的每一项能力，用「普通应用能看到的 API」读一遍并输出。
 *
 * <p>输出渠道： - logcat（tag = LIProbe），每行一项，便于脚本断言； - 屏幕文本； - 广播 `com.locationinfo.probe.RESULT`（extra
 * `json`）。
 *
 * <p>触发方式：启动自动跑一次；也可发广播 `com.locationinfo.probe.RUN` 重跑。
 */
public class ProbeActivity extends android.app.Activity {

  static final String TAG = "LIProbe";
  static final String ACTION_RUN = "com.locationinfo.probe.RUN";
  static final String ACTION_RESULT = "com.locationinfo.probe.RESULT";

  private TextView output;
  private final JSONObject report = new JSONObject();
  private final Handler handler = new Handler(Looper.getMainLooper());

  private final BroadcastReceiver runReceiver =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
          runAll();
        }
      };

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    requestPermissions(
        new String[] {
          Manifest.permission.ACCESS_FINE_LOCATION,
          Manifest.permission.ACCESS_COARSE_LOCATION,
          Manifest.permission.READ_PHONE_STATE,
          Manifest.permission.BLUETOOTH_SCAN,
          Manifest.permission.BLUETOOTH_CONNECT
        },
        1);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    int pad = (int) (12 * getResources().getDisplayMetrics().density);
    root.setPadding(pad, pad, pad, pad);

    Button run = new Button(this);
    run.setText("RUN ALL");
    run.setOnClickListener(v -> runAll());
    root.addView(run);

    output = new TextView(this);
    output.setTextIsSelectable(true);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(output);
    root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
    setContentView(root);

    registerReceiver(runReceiver, new IntentFilter(ACTION_RUN), Context.RECEIVER_EXPORTED);
    handler.postDelayed(this::runAll, 800);
  }

  @Override
  protected void onDestroy() {
    try {
      unregisterReceiver(runReceiver);
    } catch (Throwable ignored) {
    }
    super.onDestroy();
  }

  private void runAll() {
    report.length();
    output.setText("");
    try {
      report.put("time", System.currentTimeMillis());
      probeLocation();
      probeLocationExtra();
      probeGnss();
      probeNmea();
      probeProviders();
      probePassive();
      probePendingIntent();
      probeCells();
      probeWifi();
      probeBluetooth();
      probeNfc();
      // 环境隐藏的验收：关/开模块的「环境隐藏」各跑一次，DETECT verdict 应从 dirty(N) 变成 clean
      DetectionProbe.run(this, this::line);
    } catch (Throwable t) {
      Log.e(TAG, "run failed", t);
    }
    // BLE 扫描是异步的（2.5s 后才有结果），延后一点再出报告，保证一次报告里含全部证据
    handler.postDelayed(
        () -> {
          String json = report.toString();
          line("REPORT " + json);
          sendBroadcast(
              new Intent(ACTION_RESULT).setPackage(getPackageName()).putExtra("json", json));
        },
        3200);
  }

  /**
   * 打一行结果：logcat 永远打（任何线程），TextView 只在主线程碰。
   *
   * <p>NFC 的 onTagDiscovered 来自 binder 线程，直接 append 会抛 CalledFromWrongThreadException （日志里表现为
   * `nfcTag ERR CalledFromWrongThreadException`），那不是功能失败，别被它误导。
   */
  private void line(String text) {
    Log.i(TAG, text);
    if (Looper.myLooper() == Looper.getMainLooper()) {
      output.append(text + "\n");
    } else {
      runOnUiThread(() -> output.append(text + "\n"));
    }
  }

  // ---------------------------------------------------------------- location

  private void probeLocation() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      JSONObject loc = new JSONObject();
      for (String provider : new String[] {"gps", "network", "fused"}) {
        try {
          Location l = lm.getLastKnownLocation(provider);
          if (l != null) {
            loc.put(
                provider,
                new JSONObject()
                    .put("lat", l.getLatitude())
                    .put("lon", l.getLongitude())
                    .put("acc", l.getAccuracy())
                    .put("alt", l.getAltitude())
                    .put("mock", l.isFromMockProvider()));
          } else {
            loc.put(provider, JSONObject.NULL);
          }
        } catch (Throwable t) {
          loc.put(provider, "ERR:" + t.getClass().getSimpleName());
        }
      }
      report.put("lastKnown", loc);
      line("lastKnown " + loc);

      // 一次真实请求：能拿到回调说明 hook 在 requestLocationUpdates 链路上生效
      if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
          == PackageManager.PERMISSION_GRANTED) {
        lm.requestSingleUpdate(
            "gps",
            new android.location.LocationListener() {
              @Override
              public void onLocationChanged(Location l) {
                try {
                  report.put(
                      "update",
                      new JSONObject()
                          .put("lat", l.getLatitude())
                          .put("lon", l.getLongitude())
                          .put("acc", l.getAccuracy()));
                  line("update " + report.get("update"));
                } catch (Throwable ignored) {
                }
              }

              @Override
              public void onProviderEnabled(String p) {}

              @Override
              public void onProviderDisabled(String p) {}

              @Override
              public void onStatusChanged(String p, int s, Bundle b) {}
            },
            Looper.getMainLooper());
        line("requestSingleUpdate(gps) issued");
      } else {
        line("location permission NOT granted");
      }
    } catch (Throwable t) {
      line("location ERR " + t);
    }
  }

  // ------------------------------------------------------------------ cells

  private void probeCells() {
    try {
      TelephonyManager tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
      List<CellInfo> cells = tm.getAllCellInfo();
      JSONArray arr = new JSONArray();
      if (cells != null) {
        for (CellInfo c : cells) {
          arr.put(c.toString());
        }
      }
      report.put("cells", arr);
      line("cells " + arr.length() + " " + arr);
    } catch (Throwable t) {
      line("cells ERR " + t);
    }
  }

  // ------------------------------------------------------------------ wifi

  private void probeWifi() {
    try {
      WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
      JSONObject wifi = new JSONObject();
      wifi.put("enabled", wm.isWifiEnabled());
      wifi.put("state", wm.getWifiState());
      List<android.net.wifi.ScanResult> scans = wm.getScanResults();
      JSONArray apArr = new JSONArray();
      if (scans != null) {
        for (android.net.wifi.ScanResult s : scans) {
          apArr.put((s.SSID == null ? "" : s.SSID) + "|" + s.BSSID + "|" + s.level);
        }
      }
      wifi.put("scanCount", apArr.length());
      wifi.put("scan", apArr);
      WifiInfo info = wm.getConnectionInfo();
      if (info != null) {
        wifi.put("ssid", String.valueOf(info.getSSID()));
        wifi.put("bssid", String.valueOf(info.getBSSID()));
        wifi.put("rssi", info.getRssi());
        wifi.put("ip", info.getIpAddress());
        wifi.put("linkSpeed", info.getLinkSpeed());
        wifi.put("networkId", info.getNetworkId());
      }
      report.put("wifi", wifi);
      line("wifi " + wifi);
    } catch (Throwable t) {
      line("wifi ERR " + t);
    }
  }

  private void probeLocationExtra() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
          != PackageManager.PERMISSION_GRANTED) return;
      // 通道 2：getCurrentLocation（API 30+，钉钉/微信这类常用）
      final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
      lm.getCurrentLocation(
          "gps",
          null,
          getMainExecutor(),
          l -> {
            try {
              report.put(
                  "currentLocation",
                  l == null
                      ? JSONObject.NULL
                      : new JSONObject().put("lat", l.getLatitude()).put("lon", l.getLongitude()));
              line("currentLocation " + report.get("currentLocation"));
            } catch (Throwable ignored) {
            }
            latch.countDown();
          });
      // 通道 3：requestLocationUpdates 连续回调（小程序常走这条）
      final JSONArray stream = new JSONArray();
      android.location.LocationListener li =
          new android.location.LocationListener() {
            @Override
            public void onLocationChanged(Location l) {
              try {
                stream.put(
                    new JSONObject().put("lat", l.getLatitude()).put("lon", l.getLongitude()));
              } catch (Throwable ignored) {
              }
            }

            @Override
            public void onProviderEnabled(String p) {}

            @Override
            public void onProviderDisabled(String p) {}

            @Override
            public void onStatusChanged(String p, int s, Bundle b) {}
          };
      lm.requestLocationUpdates("network", 500, 0, li, Looper.getMainLooper());
      handler.postDelayed(
          () -> {
            try {
              lm.removeUpdates(li);
              report.put("stream", stream);
              line("stream " + stream);
            } catch (Throwable ignored) {
            }
          },
          3000);
    } catch (Throwable t) {
      line("locationExtra ERR " + t);
    }
  }

  private void probeGnss() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
          != PackageManager.PERMISSION_GRANTED) return;
      final JSONObject gnss = new JSONObject();
      GnssStatus.Callback cb =
          new GnssStatus.Callback() {
            @Override
            public void onSatelliteStatusChanged(GnssStatus status) {
              try {
                gnss.put("satellites", status.getSatelliteCount());
                report.put("gnss", gnss);
                line("gnss " + gnss);
              } catch (Throwable ignored) {
              }
            }
          };
      lm.registerGnssStatusCallback(getMainExecutor(), cb);
      report.put("gnssRegistered", true);
      line("gnssRegistered true");
    } catch (Throwable t) {
      line("gnss ERR " + t);
    }
  }

  private void probeNmea() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
          != PackageManager.PERMISSION_GRANTED) return;
      final JSONArray lines = new JSONArray();
      OnNmeaMessageListener l =
          (message, ts) -> {
            if (lines.length() < 5) {
              lines.put(message);
              try {
                report.put("nmea", lines);
              } catch (Throwable ignored) {
              }
              line("nmea " + message);
            }
          };
      lm.addNmeaListener(getMainExecutor(), l);
      line("nmeaListener added");
    } catch (Throwable t) {
      line("nmea ERR " + t);
    }
  }

  /** 覆盖 provider 枚举 / 是否可用 / 最佳 provider —— 很多 app 先判断再请求。 */
  private void probeProviders() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      JSONObject out = new JSONObject();
      JSONArray all = new JSONArray();
      for (String p : lm.getAllProviders()) {
        all.put(p + ":" + lm.isProviderEnabled(p));
      }
      out.put("all", all);
      out.put("best", String.valueOf(lm.getBestProvider(new android.location.Criteria(), true)));
      out.put("gpsEnabled", lm.isProviderEnabled(LocationManager.GPS_PROVIDER));
      out.put("networkEnabled", lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
      out.put("passiveEnabled", lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER));
      report.put("providers", out);
      line("providers " + out);
    } catch (Throwable e) {
      line("providers ERR " + e);
    }
  }

  /** passive provider：不少 app 用它蹭别人的定位结果。 */
  private void probePassive() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
          != PackageManager.PERMISSION_GRANTED) return;
      android.location.LocationListener li =
          new android.location.LocationListener() {
            @Override
            public void onLocationChanged(Location l) {
              try {
                report.put(
                    "passive",
                    new JSONObject().put("lat", l.getLatitude()).put("lon", l.getLongitude()));
                line("passive " + report.get("passive"));
              } catch (Throwable ignored) {
              }
            }

            @Override
            public void onProviderEnabled(String p) {}

            @Override
            public void onProviderDisabled(String p) {}

            @Override
            public void onStatusChanged(String p, int s, Bundle b) {}
          };
      lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0, 0, li, Looper.getMainLooper());
      line("passive requested");
    } catch (Throwable e) {
      line("passive ERR " + e);
    }
  }

  /** PendingIntent 方式请求定位（部分 app / 小程序走这条）。 */
  private void probePendingIntent() {
    try {
      LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
      if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
          != PackageManager.PERMISSION_GRANTED) return;
      Intent intent = new Intent(getPackageName() + ".PI_LOCATION").setPackage(getPackageName());
      int flags =
          android.os.Build.VERSION.SDK_INT >= 31
              ? android.app.PendingIntent.FLAG_UPDATE_CURRENT
                  | android.app.PendingIntent.FLAG_MUTABLE
              : android.app.PendingIntent.FLAG_UPDATE_CURRENT;
      android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(this, 7, intent, flags);
      lm.requestLocationUpdates("gps", 500, 0, pi);
      line("pendingIntent requested");
    } catch (Throwable e) {
      line("pendingIntent ERR " + e);
    }
  }

  // -------------------------------------------------------------- bluetooth

  private void probeBluetooth() {
    try {
      BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
      JSONObject bt = new JSONObject();
      if (adapter == null) {
        bt.put("adapter", "null");
      } else {
        bt.put("enabled", adapter.isEnabled());
        bt.put("state", adapter.getState());
        bt.put("name", String.valueOf(adapter.getName()));
        JSONArray bonded = new JSONArray();
        try {
          for (BluetoothDevice d : adapter.getBondedDevices()) {
            bonded.put(String.valueOf(d.getName()) + "|" + d.getAddress());
          }
        } catch (Throwable ignored) {
        }
        bt.put("bonded", bonded);
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        bt.put("scanner", scanner != null);
        line("ble scanner=" + (scanner != null));
        if (scanner != null) {
          final JSONArray found = new JSONArray();
          ScanCallback cb =
              new ScanCallback() {
                @Override
                public void onScanResult(int type, ScanResult result) {
                  try {
                    String entry =
                        String.valueOf(result.getDevice().getName())
                            + "|"
                            + result.getDevice().getAddress()
                            + "|"
                            + result.getRssi();
                    found.put(entry);
                    line("bleHit " + entry);
                  } catch (Throwable t) {
                    line("bleHit ERR " + t);
                  }
                }
              };
          try {
            scanner.startScan(cb);
            line("ble startScan ok");
          } catch (Throwable t) {
            line("ble startScan ERR " + t);
          }
          handler.postDelayed(
              () -> {
                try {
                  scanner.stopScan(cb);
                  report.put("bleScan", found);
                  line("bleScan " + found);
                } catch (Throwable ignored) {
                }
              },
              2500);
        }
      }
      report.put("bluetooth", bt);
      line("bluetooth " + bt);
    } catch (Throwable t) {
      line("bluetooth ERR " + t);
    }
  }

  // ------------------------------------------------------------------- nfc

  private void probeNfc() {
    try {
      NfcAdapter adapter = NfcAdapter.getDefaultAdapter(this);
      JSONObject nfc = new JSONObject();
      nfc.put("adapter", adapter != null);
      if (adapter != null) {
        nfc.put("enabled", adapter.isEnabled());
        nfc.put("readerMode", adapter.isEnabled());
      }
      report.put("nfc", nfc);
      line("nfc " + nfc);
      if (adapter != null && adapter.isEnabled()) {
        probeNfcTagRead(adapter);
      }
    } catch (Throwable t) {
      line("nfc ERR " + t);
    }
  }

  /**
   * 真正验证「标签注入」：开一个 Reader Mode 会话，把 onTagDiscovered 收到的 Tag 打出来。
   *
   * <p>只查 adapter 状态是没用的 —— 模块的 NFC 模拟是在 enableReaderMode 会话里回调 onTagDiscovered 投递合成
   * Tag，必须走到这条路径才能证明生效。
   */
  private void probeNfcTagRead(NfcAdapter adapter) {
    final JSONArray tags = new JSONArray();
    NfcAdapter.ReaderCallback callback =
        new NfcAdapter.ReaderCallback() {
          @Override
          public void onTagDiscovered(android.nfc.Tag tag) {
            try {
              String entry = "tag=" + tag + "|tech=" + String.join(",", tag.getTechList());
              tags.put(entry);
              line("nfcTag " + entry);
            } catch (Throwable t) {
              line("nfcTag ERR " + t);
            }
          }
        };
    try {
      adapter.enableReaderMode(
          this,
          callback,
          NfcAdapter.FLAG_READER_NFC_A
              | NfcAdapter.FLAG_READER_NFC_B
              | NfcAdapter.FLAG_READER_NFC_F
              | NfcAdapter.FLAG_READER_NFC_V
              | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
          null);
      line("nfc readerMode enabled");
    } catch (Throwable t) {
      line("nfc readerMode ERR " + t);
      return;
    }
    handler.postDelayed(
        () -> {
          try {
            adapter.disableReaderMode(this);
          } catch (Throwable ignored) {
          }
          try {
            report.put("nfcTags", tags);
          } catch (Throwable ignored) {
          }
          line("nfcTags " + tags);
        },
        5000);
  }

  /** `Tag.getUid()` 在 compileSdk 37 的 android.jar 里不可见，用反射取（真机上一定有）。 */
  private static byte[] tagUid(android.nfc.Tag tag) {
    try {
      Object uid = android.nfc.Tag.class.getMethod("getUid").invoke(tag);
      if (uid instanceof byte[]) return (byte[]) uid;
    } catch (Throwable ignored) {
    }
    try {
      Object uid = android.nfc.Tag.class.getMethod("getUidBytes").invoke(tag);
      if (uid instanceof byte[]) return (byte[]) uid;
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static String hex(byte[] bytes) {
    if (bytes == null) return "";
    StringBuilder sb = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      sb.append(Character.forDigit((b >> 4) & 0xF, 16));
      sb.append(Character.forDigit(b & 0xF, 16));
    }
    return sb.toString();
  }
}
