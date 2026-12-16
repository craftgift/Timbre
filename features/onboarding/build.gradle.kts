plugins {
  id("voice.library")
  id("voice.compose")
  alias(libs.plugins.metro)
  alias(libs.plugins.kotlin.serialization)
}

android {
  androidResources {
    enable = true
  }
}

dependencies {
  implementation(projects.navigation)
  implementation(projects.core.common)
  implementation(projects.core.strings)
  implementation(projects.core.ui)

  implementation(libs.serialization.json)

  testImplementation(libs.compose.ui.testJunit)
  debugImplementation(libs.compose.ui.testManifest)
}
