plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePath: String? = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val releaseKeystore: String? = keystorePath?.takeIf { file(it).exists() }
if (keystorePath != null && releaseKeystore == null && System.getenv("CI") == "true") {
    throw GradleException("KEYSTORE_FILE is set but release keystore was not found: $keystorePath")
}

// 버전 규칙
// - BASE_VERSION_CODE: 이미 배포된 가장 큰 versionCode (v1.0.0 = 7). 이 값보다 작아지지 않음.
// - CI: versionCode = max(BASE_VERSION_CODE, GITHUB_RUN_NUMBER)
//       versionName = 태그 빌드면 태그 버전(v 제거), 아니면 "1.0.<versionCode>"
// - 로컬: versionCode = BASE_VERSION_CODE, versionName = "1.0.<versionCode>-local"
val baseVersionCode = 7
val baseVersionName = "1.0"
val ciRunNumber: Int? = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
val appVersionCode: Int = maxOf(baseVersionCode, ciRunNumber ?: baseVersionCode)
val tagVersionName: String? = System.getenv("GITHUB_REF_NAME")
    ?.takeIf { System.getenv("GITHUB_REF_TYPE") == "tag" }
    ?.removePrefix("v")
    ?.takeIf { Regex("""\d+(\.\d+){1,3}""").matches(it) }
val appVersionName: String = tagVersionName
    ?: if (ciRunNumber != null) "$baseVersionName.$appVersionCode" else "$baseVersionName.$appVersionCode-local"

android {
    namespace = "com.local.watchreader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.watchreader"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseKeystore != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = false
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
}
