plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.compose.multiplatform)
}

// 版本号：本地默认 1.0.0 / 1；打 tag 发布时由 CI 用 -PversionName/-PversionCode 覆盖
// （见 .github/workflows/release.yml），保证 Release 页面上的包版本与 tag 一致。
val appVersionName: String = providers.gradleProperty("versionName").getOrElse("1.0.0")
val appVersionCode: Int = providers.gradleProperty("versionCode").getOrElse("1").toInt()

// 发布签名：CI 通过环境变量注入（RELEASE_KEYSTORE_PATH 等，见 release.yml）。
// 四项齐全且文件存在才启用，否则回落到 debug 签名 —— 保证任何环境都能 assembleRelease。
val releaseSigningEnv =
    listOf(
            "RELEASE_KEYSTORE_PATH",
            "RELEASE_KEYSTORE_PASSWORD",
            "RELEASE_KEY_ALIAS",
            "RELEASE_KEY_PASSWORD",
        )
        .associateWith { System.getenv(it) }
val hasReleaseSigning =
    releaseSigningEnv.values.all { !it.isNullOrBlank() } &&
        file(releaseSigningEnv.getValue("RELEASE_KEYSTORE_PATH")!!).exists()

android {
  namespace = "com.locationinfo.app"
  compileSdk = libs.versions.compileSdk.get().toInt()
  compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()

  defaultConfig {
    applicationId = "com.locationinfo.app"
    minSdk = libs.versions.minSdk.get().toInt()
    targetSdk = libs.versions.targetSdk.get().toInt()
    versionCode = appVersionCode
    versionName = appVersionName
  }

  compileOptions {
    sourceCompatibility = JavaVersion.toVersion(libs.versions.java.get())
    targetCompatibility = JavaVersion.toVersion(libs.versions.java.get())
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  signingConfigs {
    if (hasReleaseSigning) {
      create("release") {
        storeFile = file(releaseSigningEnv.getValue("RELEASE_KEYSTORE_PATH")!!)
        storePassword = releaseSigningEnv.getValue("RELEASE_KEYSTORE_PASSWORD")
        keyAlias = releaseSigningEnv.getValue("RELEASE_KEY_ALIAS")
        keyPassword = releaseSigningEnv.getValue("RELEASE_KEY_PASSWORD")
      }
    }
  }

  buildTypes {
    debug { isMinifyEnabled = false }
    release {
      // R8：dex 从 ~28MB 压到十几 MB；保留规则见 proguard-rules.pro
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig =
          if (hasReleaseSigning) signingConfigs.getByName("release")
          else signingConfigs.getByName("debug")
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

  testOptions {
    unitTests {
      // 纯 JVM 单测只覆盖 core 层（地理计算 / 路径 / 模板），不碰 Android Framework。
      isIncludeAndroidResources = false
    }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(libs.versions.java.get()))
    // 等价于旧的 -Xjvm-default=all：已用两次编译产物哈希比对验证（357 个 class 完全一致），
    // 接口默认方法仍生成为 JVM default method，注入侧行为不变。
    freeCompilerArgs.addAll("-jvm-default=enable")
  }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  // 启动闪屏：windowSplashScreenAnimatedIcon 支持 AnimatedVectorDrawable
  implementation(libs.androidx.splashscreen)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)

  implementation(compose.runtime)
  implementation(compose.foundation)
  implementation(compose.ui)

  // UI 只允许 MIUIX（见 docs/CONTRACTS.md「UI 组件库」）
  implementation(libs.miuix.ui)
  implementation(libs.miuix.icons.symbol)
  // 官方 Preference 组件（SwitchPreference / ArrowPreference / DropdownPreference），
  // 基站 / Wi-Fi / 蓝牙 / NFC / 地图服务 / 日志 / 设置等页面按官方结构重排的地基。
  // 迁移进度：Wi-Fi 页已完成（分组 / 行 / 分割线走 ui/components/Preference.kt），其余页面待迁。
  implementation(libs.miuix.preference)
  implementation(libs.miuix.material)
  implementation(libs.miuix.nav)
  implementation(libs.miuix.glass)

  // 高德检索 SDK：POI 搜索 / 逆地理编码，用「Android 平台」AppKey（绑定包名 + SHA1）。
  //
  // 这个 jar 不随仓库分发（.gitignore 的 app/libs/*.jar），克隆后需自行从高德开放平台下载；
  // 详见 docs/CONTRACTS.md「高德 SDK（改依赖前必读）」。
  implementation(files("libs/amap-search-9.7.1.jar"))

  // libxposed API 102 — provided by LSPosed at runtime
  compileOnly(libs.libxposed.api)
  // service/interface are required inside the APK: the provider is merged into the manifest
  // and lets the manager app write remote preferences consumed by hooked processes.
  implementation(libs.libxposed.service)
  implementation(libs.libxposed.iface)

  testImplementation(libs.junit)
}
