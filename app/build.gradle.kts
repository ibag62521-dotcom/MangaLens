plugins {
    id("com.android.application")
}
android {
    namespace = "com.example.mangalens"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.mangalens"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // 갤럭시는 모두 arm64라서, 쓰지 않는 CPU용 라이브러리를 빼 파일 크기를 줄입니다.
        ndk { abiFilters += "arm64-v8a" }
    }
    // 설치 파일 안의 네이티브 라이브러리를 압축해 내려받는 크기를 줄입니다.
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// AGP 9는 Kotlin을 내장하고 있어 별도 Kotlin 플러그인이 필요 없습니다.
kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.ai.edge.litertlm:litertlm-android:latest.release")
}
