plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.shakedrop"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.shakedrop"
        minSdk = 30          // AccessibilityService.takeScreenshot появился в API 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.jbox2d:jbox2d-library:2.2.1.1")
}
