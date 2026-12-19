plugins {
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.alarms.sync"
  compileSdk = 37

  defaultConfig {
    applicationId = "com.alarms.sync"
    minSdk = 28
    targetSdk = 31
    versionCode = 1
    versionName = "1.0.0"
    resourceConfigurations += listOf("en")
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    viewBinding = true
    buildConfig = true
    aidl = false
    renderScript = false
    shaders = false
  }

  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }

  lint {
    // targetSdk is intentionally pinned to 31 for sideloaded background SMS & exact-alarm behavior
    disable += "ExpiredTargetSdkVersion"
  }
}

dependencies {
  implementation(libs.okhttp)
  testImplementation(libs.junit)
}
