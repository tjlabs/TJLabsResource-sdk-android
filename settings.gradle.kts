pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}


rootProject.name = "TJLabsResource-sdk-android"
include(":sdk")

// Auth 3.0 은 아직 배포 전이다. 소스로 묶어 빌드한다 (jupiter-sdk-3.0 docs/automation.md "묶어서 빌드").
// 경로: -Ptjlabs.auth.dir=... 또는 gradle.properties 의 tjlabs.auth.dir. 없으면 옆의 TJLabsAuth-sdk-android-sdk30.
// 둘 다 없으면 Maven 좌표(com.github.tjlabs:TJLabsAuth-sdk-android)를 그대로 찾는다.
val tjlabsAuthDir: File? = (providers.gradleProperty("tjlabs.auth.dir").orNull?.let { file(it) }
    ?: file("../TJLabsAuth-sdk-android-sdk30"))
    .takeIf { it.resolve("settings.gradle.kts").exists() }
if (tjlabsAuthDir != null) {
    includeBuild(tjlabsAuthDir) {
        dependencySubstitution {
            substitute(module("com.github.tjlabs:TJLabsAuth-sdk-android")).using(project(":sdk"))
        }
    }
}
