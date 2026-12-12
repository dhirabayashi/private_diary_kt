plugins {
    id("diary.kmp-library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project(":lib:collections"))
            implementation(project(":lib:concurrent"))
            implementation(project(":lib:zip"))
        }
        jvmMain.dependencies {
            implementation(project(":lib:fs"))
        }
        jvmTest.dependencies {
            implementation(project(":lib:fuzz"))
            // Differential tests only (PLAN.md 2.3): never on the app's classpath.
            implementation("org.xerial:sqlite-jdbc:3.54.1.0")
        }
    }
}

// sqlite-jdbc loads its native library; allow it without the JDK's warning.
tasks.named<Test>("jvmTest") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
