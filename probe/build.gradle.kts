// 端到端验证用的最小 App：只用公开 API 读取定位 / 基站 / Wi-Fi / 蓝牙 / NFC，
// 把结果打进 logcat 与广播，用来确认 Hook 是否真的生效（见 docs/E2E-TESTING.md）。
// 纯 Java、无第三方依赖，刻意保持"小到可以一眼看完"。
plugins { alias(libs.plugins.android.application) }

android {
  namespace = "com.locationinfo.probe"
  compileSdk = libs.versions.compileSdk.get().toInt()
  compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()

  defaultConfig {
    applicationId = "com.locationinfo.probe"
    minSdk = libs.versions.minSdk.get().toInt()
    targetSdk = libs.versions.targetSdk.get().toInt()
    versionCode = 1
    versionName = "1.0"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.toVersion(libs.versions.java.get())
    targetCompatibility = JavaVersion.toVersion(libs.versions.java.get())
  }
}
