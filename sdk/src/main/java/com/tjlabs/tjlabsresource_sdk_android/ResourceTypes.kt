package com.tjlabs.tjlabsresource_sdk_android

import android.content.Context
import com.tjlabs.tjlabsauth_sdk_android.AuthError
import com.tjlabs.tjlabsauth_sdk_android.AuthService
import com.tjlabs.tjlabsauth_sdk_android.TJLabsInternalApi
import java.io.File

/** [ResourceService] 인스턴스를 주는 곳. */
@TJLabsInternalApi
object Resource {
    /**
     * 새 인스턴스. 최상위 SDK 모듈이 자기 [AuthService] 를 넘긴다.
     * 단말 저장소는 프로세스에 하나이고 인스턴스끼리 함께 쓴다 [C-Resource-01].
     * Android 는 저장 위치를 정하려고 [Context] 를 받는다 (platform.md 선언). application context 만 쓴다.
     */
    fun makeService(context: Context, auth: AuthService): ResourceService {
        val app = context.applicationContext ?: context
        return DefaultResourceService(
            store = BundleStore.forRoot(File(app.noBackupFilesDir, "tjlabs-resource")),
            auth = auth,
        )
    }
}

/** 섹터 묻기, 번들 받기, 미리 받기, 저장한 번들 지우기. */
@TJLabsInternalApi
interface ResourceService {
    /** `GET /sectors` 한 번. 재시도하지 않는다. */
    @Throws(ResourceError::class)
    suspend fun findSectors(query: SectorQuery): List<SectorCandidate>

    /** 네트워크가 안 될 때 저장한 번들로 찾는다. 서버를 부르지 않고 실패하지 않는다. */
    suspend fun findStoredSectors(query: SectorQuery): List<SectorCandidate>

    /** 저장한 번들 버전이 같으면 저장본, 다르면 받아서 저장한 뒤 돌려준다. */
    @Throws(ResourceError::class)
    suspend fun loadBundle(sector: SectorCandidate): SectorBundle

    /** 앞의 3개까지 차례로 미리 받는다. 실패를 알리지 않는다. */
    suspend fun prefetchBundles(sectors: List<SectorCandidate>)

    /** 이 인스턴스의 세션 환경에 저장한 번들을 지운다. `null` 이면 그 환경의 전부. 세션이 없으면 모든 환경. */
    suspend fun clearStored(sectorId: Int?)
}

@TJLabsInternalApi
sealed interface SectorQuery {
    /** RFD 에서 많이 보인 순서의 ward 이름. */
    data class Wards(val names: List<String>) : SectorQuery

    data class Location(val latitude: Double, val longitude: Double) : SectorQuery
}

/** 서버가 준 섹터 하나와 그 번들 버전. 오프라인에서는 저장한 번들 버전. */
@TJLabsInternalApi
data class SectorCandidate(
    val id: Int,
    val name: String,
    /** `null` 이면 3.0 번들이 없는 섹터. */
    val bundleVersionId: String?,
)

/** 단말에 저장한 번들 하나. 만들어질 때의 번들 버전 파일을 읽는다 [C-Resource-24]. */
@TJLabsInternalApi
interface SectorBundle {
    val sectorId: Int
    val versionId: String

    /** `bundle.json` 의 `version`. 예: `2026-12-15`. */
    val formatVersion: String

    /** `sectors/{sectorId}/bundle.json`. zip 루트에서 시작하는 경로. */
    val bundleJsonPath: String

    /** 파일을 UTF-8 로 읽는다. `path` 는 zip 루트에서 시작하는 경로(`bundle.json` 의 `file_path`). */
    @Throws(ResourceError::class)
    suspend fun readText(path: String): String

    @Throws(ResourceError::class)
    suspend fun readBytes(path: String): ByteArray

    /**
     * Android 전용: zip 을 풀어 둔 루트 폴더. `File(rootDirectory, bundleJsonPath)` 처럼 쓴다.
     * 읽기만 한다. 파일을 다른 곳에 복사하지 않는다 (design.md 호출자 규칙).
     */
    val rootDirectory: File

    /** Android 전용: `path` 의 파일. zip 에 없던 경로나 루트 밖이면 `invalidBundle` [C-Resource-23]. */
    @Throws(ResourceError::class)
    fun file(path: String): File
}

/** Resource 실패의 종류. 취소는 `CancellationException` 으로 전달한다. */
@TJLabsInternalApi
sealed class ResourceError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** `validSession()` 이 실패했다. */
    data class Auth(override val cause: AuthError) : ResourceError("auth: ${cause.message}", cause)

    /** `403`. 권한이 없거나 볼 수 없는 섹터. */
    data object Forbidden : ResourceError("forbidden")

    /** `bundleVersionId` 가 `null` 이거나 서버가 `404`. */
    data class NoBundle(val sectorId: Int) : ResourceError("no bundle for sector $sectorId")

    data class UnsupportedBundle(val formatVersion: String) : ResourceError("unsupported bundle format: $formatVersion")

    data class InvalidBundle(val reason: String) : ResourceError("invalid bundle: $reason")

    /** 응답을 받지 못함, `502`, `503`, `504`. */
    data object Unavailable : ResourceError("unavailable")

    data class Server(val status: Int) : ResourceError("server error: $status")

    data class Storage(val reason: String) : ResourceError("storage: $reason")
}
