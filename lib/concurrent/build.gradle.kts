plugins {
    id("diary.kmp-library")
}

kotlin {
    compilerOptions {
        // Lock and reference are expect/actual classes (JVM and JS): opt in to the Beta feature.
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}
