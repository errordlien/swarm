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

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.zxing)
    // Each app brings its own build of this, with the native code it needs.
    compileOnly(libs.iroh)
    testImplementation(libs.iroh)
    compileOnly(libs.conscrypt.openjdk)
    testImplementation(libs.conscrypt.openjdk)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

// The test classes don't share anything, so they can run side by side.
tasks.test {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    // Or the log only says which test failed, not why.
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}
