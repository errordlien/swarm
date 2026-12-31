import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/*
 * Everything that isn't a screen: talking to models, saved chats, settings.
 * Plain JVM code, so Android and Windows run exactly the same thing. Both the
 * root (Android) build and desktop/ include this module.
 */
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// iroh is built for Java 21, so everything that uses it has to be too.
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_21) } }
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// The Matrix project's encryption library. It's only published for Android, but
// the Kotlin half of it runs anywhere, so take that out of the package.
val matrixCrypto by configurations.creating { isTransitive = false }
val matrixCryptoClasses by tasks.registering(Copy::class) {
    from({ matrixCrypto.map(::zipTree) }) { include("classes.jar"); rename { "matrix-crypto.jar" } }
    into(layout.buildDirectory.dir("matrix-crypto"))
}

dependencies {
    matrixCrypto(variantOf(libs.matrix.crypto.android) { artifactType("aar") })
    // As with iroh, below.
    compileOnly(files(layout.buildDirectory.file("matrix-crypto/matrix-crypto.jar")).builtBy(matrixCryptoClasses))
    testImplementation(files(layout.buildDirectory.file("matrix-crypto/matrix-crypto.jar")).builtBy(matrixCryptoClasses))
    testImplementation(libs.jna)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.zxing)
    // Folders on other computers. Bouncy Castle has the newer kinds of key that Android's own library lacks.
    implementation(libs.smbj)
    implementation(libs.jsch)
    implementation(libs.bouncycastle)
    // Each app brings its own build of this, with the native code it needs.
    compileOnly(libs.iroh)
    testImplementation(libs.iroh)
    compileOnly(libs.conscrypt.openjdk)
    // Android has one of its own, see PdfBoxAndroid.
    compileOnly(libs.pdfbox)
    testImplementation(libs.pdfbox)
    testImplementation(libs.conscrypt.openjdk)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

// The test classes don't share anything, so they can run side by side.
tasks.test {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    // Where build-crypto.sh put the library. Tests that need it are skipped without.
    System.getenv("SWARM_CRYPTO_DIR")?.let { systemProperty("jna.library.path", it) }
    // The update tests sign with the script the release uses.
    val signer = projectDir.resolve("../.github/scripts/SignUpdate.java")
    inputs.file(signer)
    systemProperty("swarm.test.signer", signer.canonicalPath)
    // Or the log only says which test failed, not why.
    // Some need a browser, a server or a library, and it should be plain which didn't run.
    testLogging.events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED, org.gradle.api.tasks.testing.logging.TestLogEvent.SKIPPED)
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}
