import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

kotlin { jvmToolchain(21) }

// The screens, shared with Android.
sourceSets.main { kotlin.srcDir(rootDir.resolve("../ui/src/main/kotlin")) }

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(libs.cmp.material3)
    implementation(libs.cmp.material.icons.extended)
    implementation(libs.kotlinx.coroutines.swing)
    // The encrypted line between linked devices.
    implementation(libs.iroh)
    // Post-quantum key exchange for everything else.
    implementation(libs.conscrypt.openjdk)
    // DPAPI, which encrypts API keys for the signed-in Windows user.
    implementation(libs.jna.platform)
    testImplementation(libs.junit)
}

val shownVersion = providers.gradleProperty("swarm.version").getOrElse(libs.versions.swarm.get())
val build = providers.gradleProperty("swarm.build").getOrElse("0")

compose.desktop {
    application {
        mainClass = "app.swarm.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8", "-Dswarm.version=$shownVersion")
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "Swarm"
            packageVersion = shownVersion.substringBefore('-')
            description = "Swarm: your AI, on your machines"
            vendor = "Hive"
            copyright = "AGPL-3.0"
            licenseFile.set(rootDir.resolve("../LICENSE"))
            includeAllModules = true
            windows {
                menu = true
                menuGroup = "Swarm"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                // Fixed forever: lets a newer MSI upgrade an installed one in place.
                upgradeUuid = "b7f0c0de-3f0a-4d5b-9a53-1f6f4d0c2e91"
                iconFile.set(layout.projectDirectory.file("icons/swarm.ico"))
            }
        }
        // OkHttp and JNA find classes by reflection.
        buildTypes.release.proguard { isEnabled = false }
    }
}

// Windows Installer refuses to install one 0.0.1 over another, so the build
// number goes in as a fourth part. The plugin's DSL only takes three.
afterEvaluate {
    listOf("packageMsi", "packageExe").forEach { name ->
        tasks.named<AbstractJPackageTask>(name) { packageVersion.set("${shownVersion.substringBefore('-')}.$build") }
    }
}

// These run in CI, where the log is all there is to go by.
tasks.test { testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }
