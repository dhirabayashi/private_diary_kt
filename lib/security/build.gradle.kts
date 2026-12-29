plugins {
    id("diary.jvm-library")
}

dependencies {
    implementation(project(":lib:text"))
    testImplementation(project(":lib:fuzz"))
    // Another implementation to compare Argon2id, BLAKE2b and scrypt with (a test-only dependency, PLAN.md 0.1).
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.81")
}
