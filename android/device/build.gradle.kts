plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

val preview = providers.gradleProperty("kittyPreview").isPresent

android {
    namespace = "app.kitty.device"
    // 出预览截图专用：只有 -PkittyPreview=true 时才编入预览源集。
    if (preview) sourceSets["debug"].kotlin.srcDir("src/preview/kotlin")
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        ndk { abiFilters += "arm64-v8a" }
        consumerProguardFiles("consumer-rules.pro")
    }
    // AGP 9 的库随宿主应用使用 targetSdk，单独检查库时同样按 28 处理。
    lint { targetSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":ui"))
    implementation(project(":droidplug"))
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.ui:ui:1.11.2")
    implementation("androidx.activity:activity-compose:1.13.0")
}
