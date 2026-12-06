pluginManagement {
  repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "LocationInfo"

// :app   —— LSPosed 模块本体（管理端 UI + 注入端 Hook）
// :probe —— 端到端验证用最小 App，不随模块分发
include(":app", ":probe")
