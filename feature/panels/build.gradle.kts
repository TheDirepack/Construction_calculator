plugins {
    id("cc.android.feature")
}

android {
    namespace = "com.thedirepack.constructioncalc.feature.panels"
}

dependencies {
    implementation(project(":core:ocr"))
}
