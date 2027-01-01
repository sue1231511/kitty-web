// Java + tests: deviceplug/btleplug 0.13.4, src/droidplug/java/src,
// commit 5ed67d697a3979f1e2ec93551051f11251a5f6f9 (includes jni-utils-rs).
// Local changes: one-shot GATT release, retry cancellation and scan callback
// isolation. Distribution notices are packaged in assets/licenses/otter-ble.
plugins {
    id("com.android.library") // 9.1.1, supplied by the root project
}

android {
    namespace = "com.nonpolynomial.btleplug.android"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
