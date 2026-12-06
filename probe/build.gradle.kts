plugins { id("com.android.application") }

android {
  namespace = "com.locationinfo.probe"
  compileSdk = 37
  compileSdkMinor = 2

  defaultConfig {
    applicationId = "com.locationinfo.probe"
    minSdk = 30
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}
