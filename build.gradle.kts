// Versions are kept identical to the LOADERS app so the two builds agree when this project is
// consumed through a Gradle composite build (includeBuild).
plugins {
  id("com.android.library") version "9.1.1" apply false
  id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
}
