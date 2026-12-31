import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

kotlin { jvmToolchain(21) }

// The screens, shared with Android.
sourceSets.main {
    kotlin.srcDir(rootDir.resolve("../ui/src/main/kotlin"))
    resources.srcDir(rootDir.resolve("../ui/src/main/res"))
}

// The Matrix project's encryption library. It's only published for Android, but
// the Kotlin half of it runs anywhere, so take that out of the package.
val matrixCrypto by configurations.creating { isTransitive = false }
val matrixCryptoClasses by tasks.registering(Copy::class) {
    from({ matrixCrypto.map(::zipTree) }) { include("classes.jar"); rename { "matrix-crypto.jar" } }
    into(layout.buildDirectory.dir("matrix-crypto"))
}

// The other half, built by desktop/scripts/build-crypto.sh. Without it Swarm works, but can't verify devices.
val matrixCryptoLibrary by tasks.registering(Sync::class) {
    System.getenv("SWARM_CRYPTO_DIR")?.let { from(it) { include("*.dll", "*.so", "*.dylib") } }
    // Where JNA looks for it inside a jar.
    into(layout.buildDirectory.dir("matrix-library/win32-x86-64"))
}
sourceSets.main { resources.srcDir(files(layout.buildDirectory.dir("matrix-library")).builtBy(matrixCryptoLibrary)) }

dependencies {
    matrixCrypto(variantOf(libs.matrix.crypto.android) { artifactType("aar") })
    implementation(files(layout.buildDirectory.file("matrix-crypto/matrix-crypto.jar")).builtBy(matrixCryptoClasses))
    implementation(libs.jna)
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(libs.cmp.material3)
    implementation(libs.cmp.material.icons.extended)
    implementation(libs.kotlinx.coroutines.swing)
    // The encrypted line between linked devices.
    implementation(libs.iroh)
    // Post-quantum key exchange for everything else.
    implementation(libs.conscrypt.openjdk)
    // Reads and makes PDFs.
    implementation(libs.pdfbox)
    // DPAPI, which encrypts API keys for the signed-in Windows user.
    implementation(libs.jna.platform)
    testImplementation(libs.junit)
}

val shownVersion = providers.gradleProperty("swarm.version").getOrElse(libs.versions.swarm.get())
val build = providers.gradleProperty("swarm.build").getOrElse("0")

// Only the release workflow sets this. A test build would replace itself with the nightly.
val updates = providers.gradleProperty("swarm.updates").getOrElse("false")

compose.desktop {
    application {
        mainClass = "app.swarm.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8", "-Dswarm.version=$shownVersion", "-Dswarm.build=$build", "-Dswarm.updates=$updates")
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

// An installer without the Matrix library can't verify devices, and nothing else would notice.
tasks.withType<AbstractJPackageTask>().configureEach {
    val missing = System.getenv("CI") != null && System.getenv("SWARM_CRYPTO_DIR")?.let { File(it, "matrix_sdk_crypto_ffi.dll").isFile } != true
    doFirst { check(!missing) { "Build matrix_sdk_crypto_ffi.dll with desktop/scripts/build-crypto.sh and set SWARM_CRYPTO_DIR." } }
}

// These run in CI, where the log is all there is to go by.
tasks.test { testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }
