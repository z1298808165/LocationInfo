plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.plugin.compose")
  id("org.jetbrains.kotlin.plugin.serialization")
  id("org.jetbrains.compose")
}

android {
  namespace = "com.locationinfo.app"
  compileSdk = 37
  compileSdkMinor = 2

  defaultConfig {
    applicationId = "com.locationinfo.app"
    minSdk = 30
    targetSdk = 36
    versionCode = 1
    versionName = "1.0.0"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  buildTypes {
    debug { isMinifyEnabled = false }
    release {
      // R8：dex 从 ~28MB 压到十几 MB；保留规则见 proguard-rules.pro
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("debug")
    }
  }

  // 发布构建不做 lint：HiddenApi.kt 里的反射调用会触发 AGP lint 的 PrivateApiDetector 内部崩溃
  // （IncorrectOperationException: PsiJavaParserFacadeImpl.newException），不是代码问题。
  // 需要静态检查时单独跑 `./gradlew :app:lintDebug`。
  lint { checkReleaseBuilds = false }

  packaging {
    // 高德 3dmap 依赖已移除（地图走 WebView + Leaflet）；这里保留 jniLibs 白名单式剔除，
    // 以防将来误把带原生库的 SDK 加回来又把包撑大。自有资源只有 assets/map/**。
    jniLibs { excludes += "**/libAMapSDK_MAP_*.so" }
    resources {
      excludes +=
          setOf(
              "META-INF/LICENSE",
              "META-INF/LICENSE.txt",
              "META-INF/LICENSE.md",
              "META-INF/NOTICE",
              "META-INF/NOTICE.txt",
              "META-INF/NOTICE.md",
              "META-INF/lint.jar",
              "META-INF/*.kotlin_module",
              "META-INF/versions/**",
          )
    }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    freeCompilerArgs.addAll("-Xjvm-default=all")
  }
}

dependencies {
  implementation("androidx.core:core-ktx:1.19.0")
  // 启动闪屏：windowSplashScreenAnimatedIcon 支持 AnimatedVectorDrawable
  implementation("androidx.core:core-splashscreen:1.0.1")
  implementation("androidx.activity:activity-compose:1.13.0")
  implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
  implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

  implementation(compose.runtime)
  implementation(compose.foundation)
  implementation(compose.ui)

  implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc04")
  implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:0.9.5-rc04")
  // 官方 Preference 组件（SwitchPreference / ArrowPreference / DropdownPreference），
  // 基站 / Wi-Fi / 蓝牙 / NFC / 地图服务 / 日志 / 设置等页面按官方结构重排的地基。
  // 迁移进度：Wi-Fi 页已完成（分组 / 行 / 分割线走 ui/components/Preference.kt），其余页面待迁。
  implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc04")
  implementation("top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc04")
  implementation("top.yukonga.miuix.kmp:miuix-nav-android:0.9.5-rc04")
  implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc04")

  // 高德检索 SDK：POI 搜索 / 逆地理编码，用「Android 平台」AppKey（绑定包名 + SHA1）。
  //
  // 为什么不再依赖 `com.amap.api:3dmap`：本项目地图是 WebView + Leaflet，原生地图（原 AmapMapView.kt）
  // 从未被使用，而 3dmap 的 jar 有 18MB（含 32MB 原生库 + 样式资源），是安装包体积的主要来源。
  // 之前引入本地裁剪版 jar 只是为了避免它与 3dmap 重复的 `AMapUtilCoreApi` / `NetProxy`；
  // 去掉 3dmap 后直接用官方原版 jar（那两个类由检索 SDK 自带，且只在 `com.amap.api.col.s.ca` 内部使用）。
  implementation(files("libs/amap-search-9.7.1.jar"))

  // libxposed API 102 — provided by LSPosed at runtime
  compileOnly("io.github.libxposed:api:102.0.0")
  // service/interface are required inside the APK: the provider is merged into the manifest
  // and lets the manager app write remote preferences consumed by hooked processes.
  implementation("io.github.libxposed:service:102.0.0")
  implementation("io.github.libxposed:interface:102.0.0")

  testImplementation("junit:junit:4.13.2")
}
