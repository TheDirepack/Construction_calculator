plugins {
    id("cc.android.library")
}

android {
    namespace = "com.thedirepack.constructioncalc.core.ocr"
    testOptions.unitTests.isReturnDefaultValues = true
}

dependencies {
    api(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.opencv.android)
}
