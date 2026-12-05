// M0 investigation tool (PLAN.md 1.3). Not shipped.
plugins {
    id("diary.native-app")
}

dependencies {
    implementation(project(":lib:fs"))
}

nativeApp {
    mainClass.set("diary.tools.probe.MainKt")
    imageName.set("probe")
    extraArgs.addAll("-H:+UnlockExperimentalVMOptions", "-H:+ForeignAPISupport", "-H:-UnlockExperimentalVMOptions", "--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("runProbe") {
    group = "verification"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("diary.tools.probe.MainKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.buildDirectory.dir("probe-tmp").get().asFile.absolutePath)
}
