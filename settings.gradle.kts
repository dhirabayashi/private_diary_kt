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
    ":lib:collections",
    ":lib:concurrent",
    ":lib:zip",
    ":lib:db",
    ":lib:image",
    ":lib:security",
    ":lib:fuzz",
    ":framework:di",
    ":framework:config",
    ":framework:web",
    ":framework:data",
    ":framework:ui",
    ":shared",
    ":server",
    ":web",
    ":tools:probe",
    ":compat-tests",
)
