plugins {
    `kotlin-dsl`
}

dependencies {
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
}

gradlePlugin {
    plugins {
        register("jvmLibrary") {
            id = "cc.jvm.library"
            implementationClass = "JvmLibraryConventionPlugin"
        }
        register("dafnyLibrary") {
            id = "cc.dafny.library"
            implementationClass = "DafnyLibraryConventionPlugin"
        }
        register("androidLibrary") {
            id = "cc.android.library"
            implementationClass = "AndroidLibraryConventionPlugin"
        }
        register("androidFeature") {
            id = "cc.android.feature"
            implementationClass = "AndroidFeatureConventionPlugin"
        }
    }
}
