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

// Java 17 bytecode is what the Android build accepts.
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}
