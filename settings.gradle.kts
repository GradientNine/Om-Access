pluginManagement {
    repositories { maven("https://maven.google.com"); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    // Google's mirror of Maven Central first: Central itself refuses large downloads when busy (429)
    repositories { maven("https://maven.google.com"); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral() }
}
rootProject.name = "om-access"
include(":core", ":cli", ":app")
