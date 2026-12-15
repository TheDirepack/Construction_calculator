plugins {
    id("cc.android.feature")
}

android {
    namespace = "com.thedirepack.constructioncalc.feature.drawings"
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
}
