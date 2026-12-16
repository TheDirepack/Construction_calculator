plugins {
    id("cc.jvm.library")
}

dependencies {
    api(project(":core:measure"))
    implementation(project(":core:verified"))
}
