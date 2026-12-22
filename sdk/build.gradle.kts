plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

// SDK 버전은 3.MINOR.PATCH (jupiter-sdk-3.0 docs/versioning.md). 정식 배포는 3.1.0 부터.
val resourceSdkVersion = "3.0.0"

val sdkGitHash: String = try {
    val proc = ProcessBuilder("git", "rev-parse", "--short=12", "HEAD")
        .directory(rootDir).redirectErrorStream(true).start()
    proc.waitFor()
    proc.inputStream.bufferedReader().readText().trim().ifEmpty { "unknown" }
} catch (_: Throwable) { "unknown" }

// 복합 빌드에서 모듈마다 프로젝트 이름이 모두 ":sdk" 라, 프로젝트 좌표(group:name)가 겹치지 않게 group 을 나눈다.
// 배포 좌표는 아래 publication 의 groupId · artifactId 그대로다 (com.github.tjlabs:TJLabs*-sdk-android).
group = "com.github.tjlabs.resource"

// 구현한 문서 버전 (jupiter-sdk-3.0 docs/versioning.md "spec.lock").
val specLock: Map<String, String> = rootDir.resolve("spec.lock").takeIf { it.exists() }
    ?.readLines()
    ?.mapNotNull { line ->
        val i = line.indexOf('=')
        if (i <= 0 || line.trimStart().startsWith("#")) null
        else line.substring(0, i).trim() to line.substring(i + 1).trim()
    }
    ?.toMap()
    ?: emptyMap()

android {
    namespace = "com.tjlabs.tjlabsresource_sdk_android"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        buildConfigField("String", "TJLABS_RESOURCE_SDK_VERSION", "\"$resourceSdkVersion\"")
        buildConfigField("String", "TJLABS_RESOURCE_SDK_GIT_HASH", "\"$sdkGitHash\"")
        buildConfigField("String", "TJLABS_RESOURCE_SPEC_CORE", "\"${specLock["core"] ?: "unknown"}\"")
        buildConfigField("String", "TJLABS_RESOURCE_SPEC_DESIGN", "\"${specLock["design"] ?: "unknown"}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    // Jupiter SDK 3.0 과 같은 바이트코드 대상 (JVM 11).
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
        freeCompilerArgs += listOf("-opt-in=com.tjlabs.tjlabsauth_sdk_android.TJLabsInternalApi")
    }

    testOptions {
        unitTests.all { it.useJUnitPlatform() }
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    // 세션 · 환경 · AuthError 를 공개 API 에 쓴다. 3.0 은 소스로 묶는다 (settings.gradle.kts).
    api("com.github.tjlabs:TJLabsAuth-sdk-android:3.0.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    // bundle.json · API 응답. 컴파일러 플러그인 없이 JsonElement 만 쓴다. Jupiter 3.0 과 같은 버전.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.github.tjlabs"
                artifactId = "TJLabsResource-sdk-android"
                version = resourceSdkVersion
            }
        }
    }
}
