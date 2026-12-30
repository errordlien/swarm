plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.swarm"
    compileSdk {
        // Compose 1.13 requires the Android 17 QPR1 (37.1) SDK.
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "app.swarm"
        minSdk = 26
        // 37 blocks home network addresses until the person allows it, which
        // needs its own prompt. Raise this together with that.
        targetSdk = 36
        versionCode = providers.gradleProperty("swarm.versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("swarm.version").getOrElse(libs.versions.swarm.get())
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // The screens, shared with Windows.
    sourceSets.getByName("main").kotlin.directories.add(rootDir.resolve("ui/src/main/kotlin").path)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // iroh's desktop builds come along in its jar. The Android ones are separate.
    packaging { resources { excludes += listOf("win32-*/**", "linux-*/**", "darwin-*/**") } }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core"))
    // The encrypted line between linked devices.
    implementation(libs.iroh.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
}
