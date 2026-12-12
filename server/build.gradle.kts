plugins {
    id("diary.native-app")
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":lib:fs"))
    implementation(project(":lib:db"))
    implementation(project(":lib:http"))
    implementation(project(":lib:log"))
    implementation(project(":framework:config"))
    implementation(project(":framework:di"))
    implementation(project(":framework:web"))
    implementation(project(":framework:data"))
    implementation(project(":lib:json"))
    implementation(project(":lib:text"))
    implementation(project(":lib:time"))
    implementation(project(":lib:image"))
    implementation(project(":lib:zip"))
    implementation(project(":lib:security"))
    testImplementation(project(":lib:fuzz"))
    // Reads back the QR codes of `diary totp` in tests (a test-only dependency, PLAN.md 0.1).
    testImplementation("com.google.zxing:core:3.5.3")
}

nativeApp {
    mainClass.set("diary.server.MainKt")
    imageName.set("diary")
    // Shutdown hooks run on SIGTERM/SIGINT by default (--install-exit-handlers is deprecated and implied).
}

// Embed the frontend bundle under static/ (served by framework/web StaticResources).
val webDist = configurations.create("webDist") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("diary-web-dist")) }
}
dependencies {
    add(webDist.name, project(":web"))
}
tasks.processResources {
    from(webDist) { into("static") }
}

tasks.register<JavaExec>("run") {
    group = "application"
    description = "Runs the server on the JVM."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("diary.server.MainKt")
}
