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
        // Not app.swarm, which builds before 31 December 2026 had. They were each signed with
        // another key, so this installs beside them rather than failing to replace them.
        applicationId = "app.hive.swarm"
        minSdk = 26
        // 37 blocks home network addresses until the person allows it, which
        // needs its own prompt. Raise this together with that.
        targetSdk = 36
        versionCode = providers.gradleProperty("swarm.versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("swarm.version").getOrElse(libs.versions.swarm.get())

        // Nectar's Firebase project, which Honeycomb's push gateway has the key for. None of this is
        // secret: it's in every copy of the app, and sending takes that key. Nectar's repository has the
        // same in app/google-services.json.
        buildConfigField("String", "FCM_PROJECT_ID", "\"nectar-bd9c2\"")
        buildConfigField("String", "FCM_SENDER_ID", "\"770346612014\"")
        buildConfigField("String", "FCM_APP_ID", "\"1:770346612014:android:ceae936c93932653fcb6bf\"")
        buildConfigField("String", "FCM_API_KEY", "\"AIzaSyDXZ15EppTwDKCFr8dL1K6XMDpl9hMZAEc\"")
    }

    // The key comes from the release workflow, never from the repository. Without it the release APK is unsigned.
    val keyFile = System.getenv("SWARM_KEY_FILE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (keyFile != null) create("release") {
            storeFile = file(keyFile)
            storeType = "PKCS12"
            // The secret is the file itself, so a password kept beside it would add nothing.
            storePassword = "swarm-release"
            keyAlias = "swarm"
            keyPassword = "swarm-release"
        }
    }

    buildTypes {
        debug {
            // Every machine signs these with its own key, so they stay apart from the real one.
            applicationIdSuffix = ".debug"
        }
        release {
            // Shrinking could break something that only shows on a phone, and it hasn't been tried on one.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keyFile != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    // The screens, shared with Windows.
    sourceSets.getByName("main").kotlin.directories.add(rootDir.resolve("ui/src/main/kotlin").path)
    sourceSets.getByName("main").res.directories.add(rootDir.resolve("ui/src/main/res").path)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // iroh's desktop builds come along in its jar. The Android ones are separate.
    packaging { resources { excludes += listOf("win32-*/**", "linux-*/**", "darwin-*/**", "META-INF/versions/*/OSGI-INF/MANIFEST.MF") } }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core"))
    // The encrypted line between linked devices.
    implementation(libs.iroh.android)
    // Verifying devices with other Matrix apps.
    implementation(libs.matrix.crypto.android)
    // Post-quantum key exchange for everything else.
    implementation(libs.conscrypt.android)
    // Reads and makes PDFs.
    implementation(libs.pdfbox.android) {
        // An older copy of the Bouncy Castle that :core brings, under another name.
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    }
    // Waking the phone for news: through Google, or an app like ntfy.
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    implementation(libs.androidx.fragment)
    implementation(libs.unifiedpush.connector)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
}
