plugins {
    id("diary.native-app")
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":lib:fs"))
}

nativeApp {
    mainClass.set("diary.server.MainKt")
    imageName.set("diary")
}
