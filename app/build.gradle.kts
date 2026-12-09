plugins {
    id("com.android.application")
}
android {
    namespace = "com.example.mangalens"
    compileSdk = 36
    // 고정 서명 키: 빌드마다 같은 키로 서명해야 앱을 지우지 않고 덮어써서 업데이트할 수 있습니다.
    signingConfigs {
        create("fixed") {
            storeFile = file("mangalens.keystore")
            storePassword = "mangalens"
            keyAlias = "mangalens"
            keyPassword = "mangalens"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixed") }
    }
    defaultConfig {
        applicationId = "com.example.mangalens"
        minSdk = 30
        targetSdk = 34
        // 빌드할 때마다 올라가는 번호여야 업데이트로 설치됩니다. (CI 실행 번호)
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1) + 100
        versionName = "1.0"
        // 갤럭시는 모두 arm64라서, 쓰지 않는 CPU용 라이브러리를 빼 파일 크기를 줄입니다.
        ndk { abiFilters += (project.findProperty("abi") as String? ?: "arm64-v8a") } // 에뮬레이터 점검용 빌드는 -Pabi=x86_64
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
