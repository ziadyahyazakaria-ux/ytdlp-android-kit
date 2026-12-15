plugins {
  id("com.android.library")
  id("org.jetbrains.kotlin.plugin.serialization")
}

// Coordinates the consuming app substitutes through includeBuild:
//   implementation("com.example:ytdlp-launcher")
group = "com.example"
version = "1.0.0"

android {
  namespace = "com.example.engine.ytdlp"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    minSdk = 24
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  buildFeatures {
    buildConfig = false
  }
}

dependencies {
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
}
