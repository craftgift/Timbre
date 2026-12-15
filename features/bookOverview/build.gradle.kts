plugins {
  id("voice.library")
  id("voice.compose")
  alias(libs.plugins.metro)
  alias(libs.plugins.kotlin.serialization)
}

android {
  androidResources.enable = true
}

dependencies {
  implementation(projects.core.cloudDrive)
  implementation(projects.core.webdav)
  implementation(projects.core.online)
  implementation(projects.navigation)
  implementation(projects.core.common)
  implementation(projects.core.search)
  implementation(projects.core.ui)
  implementation(projects.core.strings)
  implementation(projects.core.playback)
  implementation(projects.core.data.api)
  implementation(projects.core.scanner)
  implementation(projects.core.featureflag)
  implementation(projects.core.update)
  implementation(projects.core.initializer)

  implementation(libs.lifecycle)
  implementation(libs.documentFile)
  implementation(libs.navigation3.ui)
  implementation(libs.coil)
  implementation(libs.serialization.json)

  testImplementation(libs.bundles.testing.jvm)
  testImplementation(libs.molecule)
  testImplementation(libs.compose.ui.testJunit)
  debugImplementation(libs.compose.ui.testManifest)
}
