plugins {
  id("com.android.application") version "9.5.1" apply false
  id("org.jetbrains.kotlin.android") version "2.5.0" apply false
  id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
  id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
  id("org.jetbrains.compose") version "1.13.0" apply false
  id("com.diffplug.spotless") version "8.1.0"
}

// 统一代码风格：Kotlin 用 ktfmt（Google 风格，2 空格缩进），Java 用 googleJavaFormat。
// 与参考项目（srx_core）保持一致，提交前 `./gradlew spotlessApply` 即可。
val kotlinSourceFiles =
    files(
        fileTree("app/src") {
          include("**/*.kt")
          exclude("**/build/**")
        },
        fileTree("probe/src") {
          include("**/*.kt")
          exclude("**/build/**")
        },
    )

val javaSourceFiles =
    files(
        fileTree("probe/src") {
          include("**/*.java")
          exclude("**/build/**")
        },
    )

val kotlinGradleFiles =
    files(
        fileTree(".") {
          include("*.gradle.kts", "app/*.gradle.kts", "probe/*.gradle.kts")
          exclude("**/build/**", "**/.gradle/**")
        }
    )

spotless {
  lineEndings = com.diffplug.spotless.LineEnding.UNIX

  kotlin {
    target(kotlinSourceFiles)
    ktfmt()
    trimTrailingWhitespace()
    endWithNewline()
  }

  java {
    target(javaSourceFiles)
    googleJavaFormat()
    trimTrailingWhitespace()
    endWithNewline()
  }

  kotlinGradle {
    target(kotlinGradleFiles)
    ktfmt()
    trimTrailingWhitespace()
    endWithNewline()
  }
}
