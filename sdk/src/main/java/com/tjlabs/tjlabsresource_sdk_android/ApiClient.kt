package com.tjlabs.tjlabsresource_sdk_android

import com.tjlabs.tjlabsauth_sdk_android.AuthError
import com.tjlabs.tjlabsauth_sdk_android.AuthService
import com.tjlabs.tjlabsauth_sdk_android.Environment
import com.tjlabs.tjlabsauth_sdk_android.Session
import com.tjlabs.tjlabsauth_sdk_android.jupiterApiBaseUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal const val JUPITER_API_VERSION = "2026-12-15"
internal const val OPERATING_SYSTEM_QUERY = "Android" // [C-Resource-41]

internal class ApiResponse(val status: Int, val body: String, val session: Session)

/**
 * jupiter-api 호출. 세션 · 헤더 · 401 재시도 · 상태 코드 분류를 맡는다 (design.md 서버 API 공통).
 * 404 는 호출한 쪽이 뜻을 정하므로 그대로 돌려준다.
 */
internal class ApiClient(
    private val auth: AuthService,
    private val baseUrlFor: (Environment) -> String?,
    private val timeoutMillis: Int = 10_000, // [C-Resource-45]
) {
    suspend fun get(pathAndQuery: String): ApiResponse {
        var session = validSession()
        var response = send(session, pathAndQuery)
        if (response.status == 401) {
            // [C-Resource-42] 그 요청에 쓴 토큰으로 invalidate 하고 한 번만 다시 보낸다.
            auth.invalidate(session.accessToken)
            session = validSession()
            response = send(session, pathAndQuery)
            if (response.status == 401) throw ResourceError.Server(401)
        }
        when (response.status) {
            in 200..299, 404 -> return response
            403 -> throw ResourceError.Forbidden // [C-Resource-43]
            502, 503, 504 -> throw ResourceError.Unavailable
            else -> throw ResourceError.Server(response.status)
        }
    }

    private suspend fun validSession(): Session = try {
        auth.validSession()
    } catch (e: AuthError) {
        throw ResourceError.Auth(e) // [C-Resource-44]
    }

    private suspend fun send(session: Session, pathAndQuery: String): ApiResponse {
        val base = baseUrlFor(session.environment)
            ?: throw ResourceError.Server(0) // 사우디: 3.0 서버 주소가 아직 없다.
        return runInterruptible(Dispatchers.IO) {
            try {
                val conn = URL(base.trimEnd('/') + pathAndQuery).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = timeoutMillis
                    conn.readTimeout = timeoutMillis
                    conn.useCaches = false
                    conn.setRequestProperty("Accept", "application/json")
                    conn.setRequestProperty("Authorization", "Bearer ${session.accessToken}") // [C-Resource-40]
                    conn.setRequestProperty("Jupiter-Api-Version", JUPITER_API_VERSION)
                    val status = conn.responseCode
                    val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                    ApiResponse(status, body, session)
                } finally {
                    conn.disconnect()
                }
            } catch (e: IOException) {
                throw ResourceError.Unavailable
            }
        }
    }

    companion object {
        fun defaultBaseUrl(env: Environment): String? = env.jupiterApiBaseUrl

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    }
}

/** 결과: 받은 바이트 수. zip 은 서명된 주소라 Authorization 을 붙이지 않는다. */
internal sealed interface DownloadResult {
    data object Done : DownloadResult
    data object Expired : DownloadResult // 403: 주소가 만료됨 [C-Resource-14]
}

internal class ZipDownloader(
    private val connectTimeoutMillis: Int = 10_000,
    // zip 내려받기의 시간 초과는 미결(design.md). 우선 읽기 사이 무응답 30초로 둔다.
    private val readTimeoutMillis: Int = 30_000,
) {
    suspend fun download(url: String, target: File): DownloadResult = runInterruptible(Dispatchers.IO) {
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw ResourceError.Unavailable
        }
        try {
            conn.connectTimeout = connectTimeoutMillis
            conn.readTimeout = readTimeoutMillis
            conn.useCaches = false
            val status = try {
                conn.responseCode
            } catch (e: IOException) {
                throw ResourceError.Unavailable
            }
            when {
                status == 403 -> return@runInterruptible DownloadResult.Expired
                status in 500..599 -> throw ResourceError.Unavailable
                status !in 200..299 -> throw ResourceError.Server(status)
            }
            val input = try {
                conn.inputStream
            } catch (e: IOException) {
                throw ResourceError.Unavailable
            }
            input.use { ins ->
                val out = try {
                    target.outputStream()
                } catch (e: IOException) {
                    throw ResourceError.Storage("cannot write ${target.name}: ${e.message}")
                }
                out.use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = try {
                            ins.read(buf)
                        } catch (e: IOException) {
                            throw ResourceError.Unavailable
                        }
                        if (n < 0) break
                        try {
                            os.write(buf, 0, n)
                        } catch (e: IOException) {
                            throw ResourceError.Storage("write failed: ${e.message}") // [C-Resource-32]
                        }
                    }
                }
            }
            DownloadResult.Done
        } finally {
            conn.disconnect()
        }
    }
}
