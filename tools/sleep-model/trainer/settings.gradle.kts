pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = "sleep-trainer"
includeBuild("../../..")  // health-calculations itself: the trainer runs the production code
// health-calculations' own version catalog, so the trainer builds with the library's Kotlin
dependencyResolutionManagement { versionCatalogs { create("libs") { from(files("../../../gradle/libs.versions.toml")) } } }
