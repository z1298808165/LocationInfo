plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.compose.multiplatform)
}

android {
  namespace = "com.locationinfo.app"
  compileSdk = libs.versions.compileSdk.get().toInt()
  compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()

  defaultConfig {
    applicationId = "com.locationinfo.app"
    minSdk = libs.versions.minSdk.get().toInt()
    targetSdk = libs.versions.targetSdk.get().toInt()
    versionCode = 1
    versionName = "1.0.0"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.toVersion(libs.versions.java.get())
    targetCompatibility = JavaVersion.toVersion(libs.versions.java.get())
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
    // 保持 -Xjvm-default=all：新写法 -jvm-default 的取值语义与旧值并非一一对应，
    // 换名会影响接口默认方法的字节码生成方式（LSPosed 注入侧对它有依赖），故暂不迁移。
    freeCompilerArgs.addAll("-Xjvm-default=all")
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
