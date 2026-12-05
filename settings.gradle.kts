pluginManagement {
    includeBuild("build-logic")
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "private_diary_kt"

include(
    ":lib:text",
    ":lib:time",
    ":lib:json",
    ":lib:log",
    ":lib:http",
    ":lib:fs",
    ":framework:di",
    ":framework:config",
    ":framework:web",
    ":shared",
    ":server",
    ":web",
    ":tools:probe",
)
