plugins {
    id("cc.jvm.library")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    // OpenCV's stable Java API. The app supplies the current 16 KB-aligned Android build; tests
    // use OpenPnP's desktop build, which carries its own native library.
    compileOnly(libs.opencv.desktop)
    testImplementation(libs.opencv.desktop)
    testImplementation(libs.pdfbox.desktop)
}
