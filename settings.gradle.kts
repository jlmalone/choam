pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
}

rootProject.name = "choam"

if (providers.gradleProperty("releaseArtifact").orNull == "true") {
    val revision = file("SIETCH_RELEASE_REVISION").readText().trim()
    require(revision.matches(Regex("[0-9a-f]{40}"))) { "Invalid Sietch release revision" }
    val checkout = file("../sietch")
    val head = providers.exec {
        commandLine("git", "-C", checkout.absolutePath, "rev-parse", "--verify", "HEAD")
    }.standardOutput.asText.get().trim()
    require(head == revision) { "Sietch release revision mismatch. Expected $revision, found $head." }
    val changes = providers.exec {
        commandLine("git", "-C", checkout.absolutePath, "status", "--porcelain", "--untracked-files=all")
    }.standardOutput.asText.get()
    require(changes.isBlank()) { "Sietch release checkout contains local changes." }
}

includeBuild("../sietch")

include(":storage-gateway")
