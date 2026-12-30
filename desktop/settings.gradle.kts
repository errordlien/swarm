// Swarm for Windows: a separate Gradle build, so it needs no Android SDK.
// Run it with the root wrapper: ./gradlew -p desktop <task>.
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "swarm-desktop"

include(":core")
project(":core").projectDir = file("../core")
include(":app")
// Swarm on a server, for Honeycomb. See server/README.md.
include(":server")
project(":server").projectDir = file("../server")
