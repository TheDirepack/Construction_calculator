plugins {
    id("cc.android.feature")
}

android {
    namespace = "com.thedirepack.constructioncalc.feature.drawings"
    testOptions.unitTests.isReturnDefaultValues = true
}

dependencies {
    // Editor state tests need a Main dispatcher for viewModelScope (retained recognition runs).
    testImplementation(libs.kotlinx.coroutines.test)
    implementation(project(":core:plans"))
    // Reads the drawn lines of vector sheets for snapping.
    implementation(libs.pdfbox.android)
    // Finds lines on scanned and photographed sheets.
    implementation(libs.opencv.android)
    // YOLO detection: LiteRT with NPU→GPU→CPU fallback and ONNX Runtime QNN.
    implementation(libs.litert.android)
    implementation(libs.litert.api)
    implementation(libs.litert.gpu)
    implementation(libs.litert.npu.qualcomm)
    implementation(libs.onnxruntime.android.qnn)
    // Offline OCR for scanned sheets with no embedded PDF text layer.
    implementation(libs.mlkit.text.recognition)
}

afterEvaluate {
    tasks.withType<Test>().configureEach {
        // Expose pdfbox-android's merged AAR assets (glyphlist, AFM, cmaps) on the JVM unit test classpath.
        val variant = if (name.contains("Release", ignoreCase = true)) "releaseUnitTest" else "debugUnitTest"
        val mergedAssetsDir = if (variant == "releaseUnitTest") "mergeReleaseUnitTestAssets" else "mergeDebugUnitTestAssets"
        classpath += files(layout.buildDirectory.dir("intermediates/assets/$variant/$mergedAssetsDir"))
    }
}
