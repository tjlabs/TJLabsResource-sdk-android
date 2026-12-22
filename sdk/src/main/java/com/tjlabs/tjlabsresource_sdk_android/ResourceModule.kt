package com.tjlabs.tjlabsresource_sdk_android

/** Resource 의 모듈 상수 (versioning.md "실행 중 버전 확인"). 호스트 앱에 보인다. */
object ResourceModule {
    const val name: String = "TJLabsResource-sdk-android"
    val version: String = BuildConfig.TJLABS_RESOURCE_SDK_VERSION
    val specCore: String = BuildConfig.TJLABS_RESOURCE_SPEC_CORE
    val specDesign: String = BuildConfig.TJLABS_RESOURCE_SPEC_DESIGN
    val buildId: String = BuildConfig.TJLABS_RESOURCE_SDK_GIT_HASH.take(7)

    /** Resource 의 로그를 켜고 끈다. 처음에는 꺼져 있고 프로세스 전체에 적용된다. */
    fun setLogEnabled(enabled: Boolean) {
        ResourceLog.enabled = enabled
    }
}

internal object ResourceLog {
    @Volatile
    var enabled: Boolean = false

    private const val TAG = "TJLabsResource"

    fun d(message: String) {
        if (!enabled) return
        try {
            android.util.Log.d(TAG, message)
        } catch (_: Throwable) {
            println("$TAG: $message")
        }
    }
}
