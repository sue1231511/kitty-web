plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 出预览截图专用：只有 -PkittyPreview=true 时才编入预览源集和 Compose 调试库，安装包默认不带。
val preview = providers.gradleProperty("kittyPreview").isPresent

val nativeOutput = layout.buildDirectory.dir("generated/bleJni")
val rustBuild = tasks.register<Exec>("buildArm64Ble") {
    val crate = rootProject.file("native/otter-ble")
    val script = rootProject.file("scripts/build-ble.py")
    inputs.files(fileTree(crate) { exclude("target/**") }, script)
    outputs.file(nativeOutput.map { it.file("arm64-v8a/libotter_ble.so") })
    val ndkDirectory = androidComponents.sdkComponents.ndkDirectory
    doFirst {
        commandLine(System.getenv("PYTHON") ?: "python", script.absolutePath,
            ndkDirectory.get().asFile.absolutePath, nativeOutput.get().asFile.absolutePath)
    }
}
android {
    namespace = "app.kitty"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "app.kitty"
        minSdk = 26
        targetSdk = 28
        versionCode = 2
        versionName = "0.2.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets["main"].jniLibs.directories.add(nativeOutput.get().asFile.path)
    if (preview) {
        sourceSets["debug"].kotlin.srcDir("src/preview/kotlin")
        sourceSets["debug"].res.srcDir("src/preview/res")
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    packaging {
        jniLibs.useLegacyPackaging = true
        resources.merges += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) dependsOn(rustBuild)
}
dependencies {
    implementation(project(":ui"))
    if (preview) {
        debugImplementation("androidx.compose.ui:ui-tooling-preview:1.11.2")
        debugImplementation("androidx.compose.ui:ui-tooling:1.11.2")
    }
    implementation(project(":terminal"))
    implementation(project(":terminal-runtime"))
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("com.caverock:androidsvg-aar:1.4")
    val room = "2.8.4"
    implementation("androidx.room:room-runtime:$room")
    annotationProcessor("androidx.room:room-compiler:$room")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("org.json:json:20231013")
    implementation(project(":device"))
    implementation(project(":band"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.11.2")
    implementation("androidx.compose.foundation:foundation:1.11.2")
    implementation("androidx.compose.material3:material3:1.4.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
