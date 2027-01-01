pluginManagement {
    repositories {
        maven("https://maven.architectury.dev/")
        maven("https://maven.fabricmc.net/")
        // Forge's site also lists ordinary libraries, which it often fails to
        // deliver. Ask it only for Forge's own.
        maven("https://maven.minecraftforge.net/") {
            content { includeGroupByRegex("net\\.minecraftforge.*|cpw\\.mods.*|de\\.oceanlabs.*") }
        }
        maven("https://maven.neoforged.net/releases/")
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("dev.kikugie.stonecutter") version "0.9.8"
}

rootProject.name = "shared-world"

include("shared-world-core")
include("shared-world")

stonecutter {
    create("shared-world") {
        // One entry per jar. Each has its own versions/<name>/gradle.properties.
        fun target(minecraft: String, vararg loaders: String) =
            loaders.forEach { version("$minecraft-$it", minecraft) }

        target("1.20.1", "fabric", "forge")
        target("1.21.1", "fabric", "neoforge")
        target("1.21.11", "fabric", "neoforge")
        target("26.4.1", "fabric", "neoforge")

        vcsVersion = "1.21.1-neoforge"
    }
}
