// Compatibility tests (PLAN.md 1.5): the same requests go to the Go version (recorded once as golden
// data) and to this server, and the responses are compared. Test code only; nothing here is shipped.
plugins {
    id("diary.jvm-library")
}

dependencies {
    testImplementation(project(":server"))
    testImplementation(project(":lib:json"))
    testImplementation(project(":lib:log"))
    testImplementation(project(":lib:http"))
    testImplementation(project(":framework:config"))
    testImplementation(project(":framework:di"))
    testImplementation(project(":framework:web"))
}

tasks.test {
    systemProperty("compat.golden", layout.projectDirectory.dir("golden").asFile.absolutePath)
}

// Records the golden data from a running Go server: ./gradlew :compat-tests:recordGolden -PgoUrl=http://127.0.0.1:18081
// (record-go.sh builds and starts the Go server with the fixed conditions and calls this.)
tasks.register<JavaExec>("recordGolden") {
    group = "verification"
    description = "Records the Go server's responses to the compatibility scenario."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("diary.compat.RecordGoldenKt")
    args(
        providers.gradleProperty("goUrl").getOrElse("http://127.0.0.1:18081"),
        layout.projectDirectory.dir("golden").asFile.absolutePath,
        providers.gradleProperty("goConditions").getOrElse(""),
    )
}
