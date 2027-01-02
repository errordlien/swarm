/*
 * Swarm without a screen: one assistant for each person on a Matrix server,
 * that they talk to in a Matrix chat or on a web page. Honeycomb runs it as a
 * container. Part of the desktop/ build.
 */
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin { jvmToolchain(21) }

// The Matrix project's encryption library. It's only published for Android, but
// the Kotlin half of it runs anywhere, so take that out of the package.
val matrixCrypto by configurations.creating { isTransitive = false }
val matrixCryptoClasses by tasks.registering(Copy::class) {
    from({ matrixCrypto.map(::zipTree) }) { include("classes.jar"); rename { "matrix-crypto.jar" } }
    into(layout.buildDirectory.dir("matrix-crypto"))
}

dependencies {
    matrixCrypto(variantOf(libs.matrix.crypto.android) { artifactType("aar") })
    implementation(files(layout.buildDirectory.file("matrix-crypto/matrix-crypto.jar")).builtBy(matrixCryptoClasses))
    implementation(project(":core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.jna)
    implementation(libs.pdfbox)
    implementation(libs.iroh)
    implementation(libs.conscrypt.openjdk)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

// The assistant's picture.
sourceSets.main { resources.srcDir(rootDir.resolve("app/src/main/resources")) }

// The apps' lettering, for the page.
tasks.processResources { from(rootDir.resolve("../ui/src/main/res/font")) { into("web/font") } }

application {
    mainClass = "app.swarm.server.MainKt"
    applicationName = "swarm"
}

tasks.test {
    System.getenv("SWARM_CRYPTO_DIR")?.let { systemProperty("jna.library.path", it) }
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}

// The Dockerfile can only see this folder.
tasks.installDist {
    val licence = rootDir.resolve("../LICENSE")
    val to = layout.buildDirectory.file("LICENSE")
    inputs.file(licence)
    doLast { licence.copyTo(to.get().asFile, overwrite = true) }
}
