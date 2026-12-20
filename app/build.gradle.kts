plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 서명 입력: 규약 표준 이름(SIGNING_*)을 우선 사용하고, 없으면 기존 이름으로 대체한다.
// (GitHub Secrets 이름 KEYSTORE_BASE64/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD 는 그대로 두고 워크플로우에서 매핑)
fun envOf(vararg names: String): String? = names.firstNotNullOfOrNull { n -> System.getenv(n)?.takeIf { it.isNotBlank() } }
val keystorePath: String? = envOf("SIGNING_STORE_FILE", "KEYSTORE_FILE")
val releaseKeystore: String? = keystorePath?.takeIf { file(it).exists() }
if (keystorePath != null && releaseKeystore == null && System.getenv("CI") == "true") {
    throw GradleException("Signing keystore path is set but release keystore was not found: $keystorePath")
}

// 버전 규칙
// - BASE_VERSION_CODE: 이미 배포된 가장 큰 versionCode (v1.0.0 = 7). 이 값보다 작아지지 않음.
// - CI: versionCode = max(BASE_VERSION_CODE, GITHUB_RUN_NUMBER)
//       versionName = 태그 빌드면 태그 버전(v 제거, -rc.N / -beta.N / -rcN 허용), 아니면 "1.0.<versionCode>"
// - 로컬: versionCode = BASE_VERSION_CODE, versionName = "1.0.<versionCode>-local"
val baseVersionCode = 7
// 1.1: 이미 배포된 v1.1.0 앱이 main 빌드를 새 버전으로 인식하도록 1.1.<versionCode> 사용
val baseVersionName = "1.1"
val ciRunNumber: Int? = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
val appVersionCode: Int = maxOf(baseVersionCode, ciRunNumber ?: baseVersionCode)
val tagVersionName: String? = System.getenv("GITHUB_REF_NAME")
    ?.takeIf { System.getenv("GITHUB_REF_TYPE") == "tag" }
    ?.removePrefix("v")
    ?.takeIf { Regex("""\d+\.\d+\.\d+(-(rc|beta)\.?\d+)?""").matches(it) }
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
                storePassword = envOf("SIGNING_STORE_PASSWORD", "KEYSTORE_PASSWORD")
                keyAlias = envOf("SIGNING_KEY_ALIAS", "KEY_ALIAS")
                keyPassword = envOf("SIGNING_KEY_PASSWORD", "KEY_PASSWORD")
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
