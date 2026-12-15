plugins {
  id("voice.library")
  alias(libs.plugins.metro)
  alias(libs.plugins.kotlin.serialization)
}

dependencies {
  implementation(projects.core.common)
  implementation(projects.core.data.api)
  implementation(projects.core.online)
  implementation(projects.core.webdav)
  implementation(libs.datastore)
  implementation(libs.serialization.json)
}
