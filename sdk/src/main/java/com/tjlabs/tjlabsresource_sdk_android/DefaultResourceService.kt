package com.tjlabs.tjlabsresource_sdk_android

import com.tjlabs.tjlabsauth_sdk_android.AuthError
import com.tjlabs.tjlabsauth_sdk_android.AuthService
import com.tjlabs.tjlabsauth_sdk_android.AuthState
import com.tjlabs.tjlabsauth_sdk_android.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 같은 환경 · 같은 섹터의 내려받기를 프로세스에서 한 번만 하게 묶는다 [C-Resource-02][C-Resource-63].
 * 기다리는 호출이 모두 취소되면 멈춘다.
 */
internal object DownloadRegistry {
    class Download(val result: CompletableDeferred<SectorMeta>) {
        var job: Job? = null
        var waiters = 0
    }

    val lock = Any()
    val downloads = HashMap<String, Download>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}

internal class DefaultResourceService(
    private val store: BundleStore,
    private val auth: AuthService,
    baseUrlFor: (Environment) -> String? = ApiClient::defaultBaseUrl,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val retryDelaysMillis: List<Long> = listOf(1_000L, 2_000L, 4_000L), // [C-Resource-58]
    private val storeLimit: Int = 10, // 미결: 제안 10개 (design.md 미결 사항)
    private val offlineMaxAgeMillis: Long = 30L * 24 * 3600 * 1000, // [C-Resource-74]
    private val zipDownloader: ZipDownloader = ZipDownloader(),
) : ResourceService {

    private val api = ApiClient(auth, baseUrlFor)

    // --- findSectors ---

    override suspend fun findSectors(query: SectorQuery): List<SectorCandidate> {
        val qs = when (query) {
            is SectorQuery.Wards -> {
                // [C-Resource-04] 중복과 길이가 1..100 이 아닌 이름을 빼고 앞의 50개
                val names = query.names.filter { it.length in 1..100 }.distinct().take(50)
                if (names.isEmpty()) return emptyList() // [C-Resource-05]
                names.joinToString("&") { "ward_names=${ApiClient.enc(it)}" }
            }
            is SectorQuery.Location -> "latitude=${query.latitude}&longitude=${query.longitude}"
        }
        // [C-Resource-03][C-Resource-09] 한 번만 부르고 다시 시도하지 않는다.
        val res = api.get("/sectors?$qs&operating_system=$OPERATING_SYSTEM_QUERY")
        if (res.status == 404) throw ResourceError.Server(404)
        val list = parseSectors(res.body, res.status)
        recordVerification(res.session.environment, res.session.tenant.id, list)
        return list // [C-Resource-06][C-Resource-07][C-Resource-08]
    }

    private fun parseSectors(body: String, status: Int): List<SectorCandidate> = try {
        val arr = Json.parseToJsonElement(body).jsonObject["sectors"] as JsonArray
        arr.map { e ->
            val o = e as JsonObject
            SectorCandidate(
                id = (o["id"] as JsonPrimitive).intOrNull!!,
                name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: "",
                bundleVersionId = (o["bundle_version_id"] as? JsonPrimitive)?.contentOrNull,
            )
        }
    } catch (e: Exception) {
        throw ResourceError.Server(status) // 응답을 해석할 수 없다
    }

    /** [C-Resource-37][C-Resource-38] */
    private fun recordVerification(env: Environment, tenantId: Int, list: List<SectorCandidate>) {
        val t = now()
        for (c in list) {
            store.update(env, c.id) { m ->
                m.copy(
                    tenantIds = m.tenantIds + tenantId,
                    lastVerifiedAt = if (c.bundleVersionId != null && c.bundleVersionId == m.versionId) t else m.lastVerifiedAt,
                )
            }
        }
    }

    // --- findStoredSectors ---

    override suspend fun findStoredSectors(query: SectorQuery): List<SectorCandidate> {
        // [C-Resource-70][C-Resource-71] 서버를 부르지 않는다. 환경과 tenant 는 현재 상태에서 읽는다.
        val session = (auth.state.value as? AuthState.SignedIn)?.session ?: return emptyList()
        val env = session.environment
        val tenantId = session.tenant.id
        val t = now()
        val candidates = store.all(env).filter { m ->
            tenantId in m.tenantIds && // [C-Resource-73]
                m.lastVerifiedAt != null && t - m.lastVerifiedAt <= offlineMaxAgeMillis // [C-Resource-74]
        }
        return when (query) {
            is SectorQuery.Wards -> {
                val names = query.names.toSet()
                candidates
                    .map { m -> m to m.wardNames.count { it in names } }
                    .filter { it.second > 0 } // [C-Resource-72]
                    .sortedWith(compareByDescending<Pair<SectorMeta, Int>> { it.second }
                        .thenByDescending { it.first.lastUsedAt ?: Long.MIN_VALUE }) // [C-Resource-75]
                    .map { it.first }
            }
            is SectorQuery.Location -> candidates
                .mapNotNull { m ->
                    m.buildings.minOfOrNull { (lat, lng) -> distanceMeters(query.latitude, query.longitude, lat, lng) }
                        ?.takeIf { it <= 1_000.0 }?.let { m to it }
                }
                .sortedBy { it.second } // [C-Resource-77]
                .map { it.first }
        }.map { SectorCandidate(it.sectorId, it.name, it.versionId) } // [C-Resource-76]
    }

    // --- loadBundle ---

    override suspend fun loadBundle(sector: SectorCandidate): SectorBundle {
        val wanted = sector.bundleVersionId ?: throw ResourceError.NoBundle(sector.id) // [C-Resource-10]
        val env = currentEnvironment()
        val stored = store.read(env, sector.id)
        val meta = if (stored != null && stored.versionId == wanted) {
            stored // [C-Resource-11] 서버를 부르지 않는다
        } else {
            sharedDownload(env, sector.id) // [C-Resource-12]
        }
        store.markUsed(env, meta.sectorId, now())
        return store.open(env, store.read(env, meta.sectorId) ?: meta)
    }

    /** 저장본 비교에 쓸 환경. 토큰이 만료되었어도 상태의 세션 환경을 쓴다. 로그인 전이면 validSession 의 실패. */
    private suspend fun currentEnvironment(): Environment {
        (auth.state.value as? AuthState.SignedIn)?.let { return it.session.environment }
        return try {
            auth.validSession().environment
        } catch (e: AuthError) {
            throw ResourceError.Auth(e)
        }
    }

    private suspend fun sharedDownload(env: Environment, sectorId: Int): SectorMeta {
        val key = "${store.root.path}|${store.envDir(env).name}|$sectorId"
        val dl = synchronized(DownloadRegistry.lock) {
            val existing = DownloadRegistry.downloads[key]
            val d = existing ?: DownloadRegistry.Download(CompletableDeferred()).also { created ->
                DownloadRegistry.downloads[key] = created
                created.job = DownloadRegistry.scope.launch {
                    val outcome = try {
                        Result.success(downloadWithRetry(env, sectorId))
                    } catch (e: CancellationException) {
                        Result.failure(ResourceError.Storage("cancelled"))
                    } catch (e: ResourceError) {
                        Result.failure(e)
                    } catch (e: Throwable) {
                        Result.failure(ResourceError.Storage("unexpected: ${e.message}"))
                    }
                    synchronized(DownloadRegistry.lock) {
                        if (DownloadRegistry.downloads[key] === created) DownloadRegistry.downloads.remove(key)
                    }
                    outcome.fold({ created.result.complete(it) }, { created.result.completeExceptionally(it) })
                }
            }
            d.waiters++
            d
        }
        try {
            return dl.result.await()
        } catch (e: CancellationException) {
            // 이 호출만 취소됐다. 기다리는 호출이 모두 취소되면 내려받기를 멈춘다 [C-Resource-63].
            synchronized(DownloadRegistry.lock) {
                dl.waiters--
                if (dl.waiters == 0 && !dl.result.isCompleted) {
                    if (DownloadRegistry.downloads[key] === dl) DownloadRegistry.downloads.remove(key)
                    dl.job?.cancel()
                }
            }
            throw e
        }
    }

    /** [C-Resource-58] unavailable 만 1·2·4초 간격으로 최대 3회 다시 시도한다. */
    private suspend fun downloadWithRetry(env: Environment, sectorId: Int): SectorMeta {
        var attempt = 0
        while (true) {
            try {
                return downloadOnce(env, sectorId)
            } catch (e: ResourceError.Unavailable) {
                if (attempt >= retryDelaysMillis.size) throw e
                ResourceLog.d("bundle sector=$sectorId unavailable, retry ${attempt + 1}")
                sleep(retryDelaysMillis[attempt]) // 취소되면 남은 재시도를 하지 않는다 [C-Resource-59]
                attempt++
            }
        }
    }

    private suspend fun downloadOnce(env: Environment, sectorId: Int): SectorMeta {
        var info = requestBundle(sectorId)
        if (info.environment != env) throw ResourceError.Auth(AuthError.NotSignedIn) // 환경이 바뀌었다
        // 그 사이 받은 번들 버전이 이미 저장본과 같으면 받지 않는다.
        store.read(env, sectorId)?.takeIf { it.versionId == info.versionId }?.let { m ->
            store.update(env, sectorId) { it.copy(lastVerifiedAt = now(), tenantIds = it.tenantIds + info.tenantId) }
            return m
        }
        val tmp = store.newTempDir(env)
        try {
            val zip = File(tmp, "bundle.zip")
            var result = zipDownloader.download(info.url, zip)
            if (result == DownloadResult.Expired) {
                // [C-Resource-14] 주소가 만료됐다. API 를 한 번 다시 불러 새 주소로 한 번 더 받는다.
                info = requestBundle(sectorId)
                result = zipDownloader.download(info.url, zip)
                if (result == DownloadResult.Expired) throw ResourceError.Unavailable
            }
            val staged = BundleUnpacker.unpackAndValidate(zip, File(tmp, "root"), sectorId)
            zip.delete()
            // [C-Resource-13] 저장하는 번들 버전은 응답의 version_id
            val meta = store.commit(env, staged, info.versionId, info.tenantId, now())
            store.evict(env, storeLimit, keep = sectorId)
            return meta
        } finally {
            tmp.deleteRecursively()
        }
    }

    private class BundleInfo(val url: String, val versionId: String, val environment: Environment, val tenantId: Int)

    /** `GET /sectors/bundle` 을 섹터 하나로 부른다. 응답의 url 은 저장하지 않는다 [C-Resource-15]. */
    private suspend fun requestBundle(sectorId: Int): BundleInfo {
        val res = api.get("/sectors/bundle?sector_ids=$sectorId&operating_system=$OPERATING_SYSTEM_QUERY")
        if (res.status == 404) throw ResourceError.NoBundle(sectorId)
        return try {
            val o = Json.parseToJsonElement(res.body).jsonObject
            BundleInfo(
                url = (o["url"] as JsonPrimitive).contentOrNull!!,
                versionId = (o["version_id"] as JsonPrimitive).contentOrNull!!,
                environment = res.session.environment,
                tenantId = res.session.tenant.id,
            )
        } catch (e: Exception) {
            throw ResourceError.Server(res.status)
        }
    }

    // --- prefetchBundles ---

    override suspend fun prefetchBundles(sectors: List<SectorCandidate>) {
        // [C-Resource-79] 앞의 3개까지, [C-Resource-80] 한 섹터씩 차례로
        for (s in sectors.take(3)) {
            val wanted = s.bundleVersionId ?: continue // [C-Resource-78]
            try {
                val env = currentEnvironment()
                if (store.read(env, s.id)?.versionId == wanted) continue
                sharedDownload(env, s.id) // 쓴 시각을 남기지 않는다 [C-Resource-83]
            } catch (e: CancellationException) {
                throw e
            } catch (e: ResourceError) {
                ResourceLog.d("prefetch sector=${s.id} failed: ${e.message}") // [C-Resource-82]
            }
        }
    }

    // --- clearStored ---

    override suspend fun clearStored(sectorId: Int?) {
        // [C-Resource-21] 세션 환경만. 세션이 없으면 모든 환경.
        val env = (auth.state.value as? AuthState.SignedIn)?.session?.environment
        synchronized(DownloadRegistry.lock) {
            val prefix = if (env != null) "${store.root.path}|${store.envDir(env).name}|" else "${store.root.path}|"
            val victims = DownloadRegistry.downloads.filterKeys {
                it.startsWith(prefix) && (sectorId == null || it.endsWith("|$sectorId"))
            }
            for ((k, d) in victims) {
                DownloadRegistry.downloads.remove(k)
                d.result.completeExceptionally(ResourceError.Storage("cleared")) // [C-Resource-22]
                d.job?.cancel()
            }
        }
        store.clear(env, sectorId)
    }

    companion object {
        /** 대원 거리 (m). */
        fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val r = 6_371_000.0
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lng2 - lng1)
            val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
            return 2 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }
    }
}
