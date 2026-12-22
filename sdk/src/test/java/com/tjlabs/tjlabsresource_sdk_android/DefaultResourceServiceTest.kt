package com.tjlabs.tjlabsresource_sdk_android

import android.content.Context
import com.tjlabs.tjlabsauth_sdk_android.AuthConfig
import com.tjlabs.tjlabsauth_sdk_android.AuthError
import com.tjlabs.tjlabsauth_sdk_android.AuthService
import com.tjlabs.tjlabsauth_sdk_android.AuthState
import com.tjlabs.tjlabsauth_sdk_android.Credentials
import com.tjlabs.tjlabsauth_sdk_android.Environment
import com.tjlabs.tjlabsauth_sdk_android.Region
import com.tjlabs.tjlabsauth_sdk_android.Session
import com.tjlabs.tjlabsauth_sdk_android.SignOutReason
import com.tjlabs.tjlabsauth_sdk_android.Stage
import com.tjlabs.tjlabsauth_sdk_android.Tenant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultResourceServiceTest {

    private val env = Environment(Region.KOREA, Stage.DEV)

    private class FakeAuth(env: Environment, var tenantId: Int = 12) : AuthService {
        val counter = AtomicInteger()
        val invalidated = ConcurrentLinkedQueue<String>()
        var failWith: AuthError? = null
        private val session0 = session(env)
        val mutableState = MutableStateFlow<AuthState>(AuthState.SignedIn(session0))
        override val state: StateFlow<AuthState> = mutableState

        fun session(env: Environment) =
            Session("tok-${counter.incrementAndGet()}", Instant.now().plusSeconds(3600), Tenant(tenantId, "acme", "u"), env)

        override suspend fun signIn(context: Context, config: AuthConfig, credentials: Credentials): Session = error("unused")
        override suspend fun validSession(): Session {
            failWith?.let { throw it }
            val s = (mutableState.value as? AuthState.SignedIn)?.session ?: throw AuthError.NotSignedIn
            return s.copy(tenant = s.tenant.copy(id = tenantId))
        }

        override fun invalidate(accessToken: String) {
            invalidated += accessToken
            val cur = (mutableState.value as? AuthState.SignedIn)?.session ?: return
            if (cur.accessToken == accessToken) mutableState.value = AuthState.SignedIn(session(cur.environment))
        }

        override fun signOut() {
            mutableState.value = AuthState.SignedOut(SignOutReason.Requested)
        }
    }

    /** 경로별 응답 큐. 비면 404. */
    private class Routes : Dispatcher() {
        val routes = HashMap<String, ArrayDeque<MockResponse>>()
        val hits = HashMap<String, AtomicInteger>()

        fun add(path: String, vararg r: MockResponse) = synchronized(this) {
            routes.getOrPut(path) { ArrayDeque() }.addAll(r)
        }

        fun hits(path: String) = synchronized(this) { hits[path]?.get() ?: 0 }

        override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
            val p = request.requestUrl!!.encodedPath
            hits.getOrPut(p) { AtomicInteger() }.incrementAndGet()
            val q = routes[p]
            when {
                q == null || q.isEmpty() -> MockResponse().setResponseCode(404).setBody("{}")
                q.size == 1 -> q.first() // 마지막 응답은 계속 준다
                else -> q.removeFirst()
            }
        }
    }

    private lateinit var server: MockWebServer
    private lateinit var routes: Routes
    private lateinit var auth: FakeAuth
    private var clock = 1_000_000_000_000L
    private val sleeps = mutableListOf<Long>()

    @TempDir
    lateinit var tmp: File

    @BeforeEach
    fun setUp() {
        routes = Routes()
        server = MockWebServer().apply { dispatcher = routes; start() }
        auth = FakeAuth(env)
    }

    @AfterEach
    fun tearDown() = server.shutdown()

    private fun service(root: File = File(tmp, "store"), limit: Int = 10, a: AuthService = auth) = DefaultResourceService(
        store = BundleStore.forRoot(root),
        auth = a,
        baseUrlFor = { server.url("/").toString() },
        now = { clock },
        sleep = { sleeps += it },
        storeLimit = limit,
    )

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)

    // --- 번들 zip 만들기 ---

    private fun bundleJson(
        sectorId: Int,
        version: String? = "2026-12-15",
        os: String = "android",
        wards: List<String> = listOf("TJ-A", "TJ-B"),
        lat: Double = 37.3925,
        lng: Double = 126.6386,
        rfPath: String = "sectors/$sectorId/assets/rf_maps/vehicle.json",
    ): String = """
        {${version?.let { "\"version\":\"$it\"," } ?: ""}
         "id":$sectorId,"name":"S$sectorId","timezone":"Asia/Seoul","operating_system":"$os","debug":false,
         "rf_maps":[{"target":"vehicle","file_path":"$rfPath"}],
         "simulations":[],
         "buildings":[{"id":1,"name":"B","latitude":$lat,"longitude":$lng,
           "levels":[{"id":7,"name":"B1","environment":"indoor","map_image":{"url":"https://x/img.png"},
             "wards":${wards.joinToString(",", "[", "]") { "{\"id\":1,\"name\":\"$it\"}" }},
             "entrances":[],"parking_matches":{"file_path":"sectors/$sectorId/assets/levels/7/parking_matches.json"},"nodes":[]}],
           "links":[]}]}
    """.trimIndent()

    private fun zipOf(entries: Map<String, String>): Buffer {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            for ((name, content) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return Buffer().write(bos.toByteArray())
    }

    private fun bundleZip(sectorId: Int, rf: String = "{\"rf\":1}", bundle: String = bundleJson(sectorId), extra: Map<String, String> = emptyMap()) =
        zipOf(
            mapOf(
                "sectors/$sectorId/bundle.json" to bundle,
                "sectors/$sectorId/assets/rf_maps/vehicle.json" to rf,
                "sectors/$sectorId/assets/levels/7/parking_matches.json" to "[]",
            ) + extra,
        )

    private fun serveBundle(sectorId: Int, versionId: String, zip: Buffer, zipPath: String = "/zips/$sectorId-$versionId.zip") {
        routes.add("/sectors/bundle", json("""{"url":"${server.url(zipPath)}","version_id":"$versionId"}"""))
        routes.add(zipPath, MockResponse().setResponseCode(200).setBody(zip))
    }

    // --- findSectors ---

    @Test
    fun `findSectors by wards sends filtered names and headers`() = runBlocking {
        routes.add("/sectors", json("""{"sectors":[{"id":20,"name":"Convensia","bundle_version_id":"v1"},{"id":6,"name":"X","bundle_version_id":null}]}"""))
        val names = listOf("TJ-A", "TJ-A", "", "x".repeat(101)) + (1..60).map { "W$it" }
        val list = service().findSectors(SectorQuery.Wards(names))
        assertEquals(listOf(SectorCandidate(20, "Convensia", "v1"), SectorCandidate(6, "X", null)), list) // [C-Resource-06][07]
        val req = server.takeRequest()
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
        assertEquals("2026-12-15", req.getHeader("Jupiter-Api-Version")) // [C-Resource-40]
        val url = req.requestUrl!!
        assertEquals("Android", url.queryParameter("operating_system")) // [C-Resource-41]
        val sent = url.queryParameterValues("ward_names")
        assertEquals(50, sent.size) // [C-Resource-04]
        assertEquals("TJ-A", sent.first())
        assertEquals("W49", sent.last())
        assertNull(url.queryParameter("latitude")) // [C-Resource-03]
    }

    @Test
    fun `findSectors with no usable names does not call server`() = runBlocking {
        assertEquals(emptyList(), service().findSectors(SectorQuery.Wards(listOf("", "y".repeat(101)))))
        assertEquals(0, server.requestCount) // [C-Resource-05]
    }

    @Test
    fun `findSectors by location and empty list`() = runBlocking {
        routes.add("/sectors", json("""{"sectors":[]}"""))
        assertEquals(emptyList(), service().findSectors(SectorQuery.Location(37.39, 126.63))) // [C-Resource-08]
        val url = server.takeRequest().requestUrl!!
        assertEquals("37.39", url.queryParameter("latitude"))
        assertEquals("126.63", url.queryParameter("longitude"))
        assertTrue(url.queryParameterValues("ward_names").isEmpty())
    }

    @Test
    fun `401 invalidates and retries once`() = runBlocking {
        routes.add("/sectors", json("{}", 401), json("""{"sectors":[]}"""))
        service().findSectors(SectorQuery.Wards(listOf("TJ-A")))
        assertEquals(listOf("tok-1"), auth.invalidated.toList()) // [C-Resource-42]
        assertEquals("Bearer tok-1", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer tok-2", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `second 401 is server 401`() = runBlocking {
        routes.add("/sectors", json("{}", 401))
        assertEquals(ResourceError.Server(401), assertFailsWith<ResourceError.Server> { service().findSectors(SectorQuery.Wards(listOf("A"))) })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `error mapping and no retry for findSectors`() = runBlocking {
        val s = service()
        routes.add("/sectors", json("{}", 403))
        assertFailsWith<ResourceError.Forbidden> { s.findSectors(SectorQuery.Wards(listOf("A"))) } // [C-Resource-43]
        routes.routes.clear()
        routes.add("/sectors", json("{}", 503))
        val before = server.requestCount
        assertFailsWith<ResourceError.Unavailable> { s.findSectors(SectorQuery.Wards(listOf("A"))) }
        assertEquals(before + 1, server.requestCount) // [C-Resource-09]
        routes.routes.clear()
        routes.add("/sectors", json("{}", 422))
        assertEquals(ResourceError.Server(422), assertFailsWith<ResourceError.Server> { s.findSectors(SectorQuery.Wards(listOf("A"))) })
        // 연결 실패
        val refused = DefaultResourceService(BundleStore.forRoot(File(tmp, "store")), auth, baseUrlFor = { "http://127.0.0.1:1" })
        assertFailsWith<ResourceError.Unavailable> { refused.findSectors(SectorQuery.Wards(listOf("A"))) }
        auth.failWith = AuthError.InvalidCredentials
        assertEquals(
            ResourceError.Auth(AuthError.InvalidCredentials),
            assertFailsWith<ResourceError.Auth> { s.findSectors(SectorQuery.Wards(listOf("A"))) }, // [C-Resource-44]
        )
        Unit
    }

    // --- loadBundle ---

    @Test
    fun `loadBundle downloads, stores and reuses`() = runBlocking {
        serveBundle(20, "v1", bundleZip(20))
        val s = service()
        assertFailsWith<ResourceError.NoBundle> { s.loadBundle(SectorCandidate(20, "C", null)) } // [C-Resource-10]
        assertEquals(0, server.requestCount)

        val b = s.loadBundle(SectorCandidate(20, "C", "v1"))
        assertEquals(20, b.sectorId)
        assertEquals("v1", b.versionId)
        assertEquals("2026-12-15", b.formatVersion)
        assertEquals("sectors/20/bundle.json", b.bundleJsonPath)
        assertTrue(b.readText(b.bundleJsonPath).contains("\"id\":20"))
        assertEquals("{\"rf\":1}", b.readText("sectors/20/assets/rf_maps/vehicle.json"))
        assertTrue(File(b.rootDirectory, b.bundleJsonPath).isFile)
        val bundleReq = server.takeRequest()
        assertEquals("/sectors/bundle?sector_ids=20&operating_system=Android", bundleReq.path) // [C-Resource-12]
        assertNull(server.takeRequest().getHeader("Authorization")) // zip 에는 Authorization 을 붙이지 않는다

        val again = service().loadBundle(SectorCandidate(20, "C", "v1"))
        assertEquals("v1", again.versionId)
        assertEquals(2, server.requestCount) // [C-Resource-11]

        assertFailsWith<ResourceError.InvalidBundle> { b.readText("../meta.json") } // [C-Resource-23]
        assertFailsWith<ResourceError.InvalidBundle> { b.readBytes("sectors/20/assets/none.json") }
        Unit
    }

    @Test
    fun `new version replaces store but old SectorBundle reads old files`() = runBlocking {
        serveBundle(20, "v1", bundleZip(20, rf = "old"))
        val s = service()
        val old = s.loadBundle(SectorCandidate(20, "C", "v1"))
        routes.routes.clear()
        serveBundle(20, "v2", bundleZip(20, rf = "new"))
        val new = s.loadBundle(SectorCandidate(20, "C", "v2"))
        assertEquals("v2", new.versionId)
        assertEquals("new", new.readText("sectors/20/assets/rf_maps/vehicle.json"))
        assertEquals("old", old.readText("sectors/20/assets/rf_maps/vehicle.json")) // [C-Resource-24][C-Resource-25]
    }

    @Test
    fun `stored version is response version_id`() = runBlocking {
        serveBundle(20, "v3", bundleZip(20))
        val b = service().loadBundle(SectorCandidate(20, "C", "v2"))
        assertEquals("v3", b.versionId) // [C-Resource-13]
    }

    @Test
    fun `404 bundle is noBundle`() = runBlocking {
        routes.add("/sectors/bundle", json("""{"detail":"Sector 20 has no bundle."}""", 404))
        assertEquals(ResourceError.NoBundle(20), assertFailsWith<ResourceError.NoBundle> { service().loadBundle(SectorCandidate(20, "C", "v1")) })
    }

    @Test
    fun `expired zip url asks the API once more`() = runBlocking {
        routes.add(
            "/sectors/bundle",
            json("""{"url":"${server.url("/zips/expired.zip")}","version_id":"v1"}"""),
            json("""{"url":"${server.url("/zips/fresh.zip")}","version_id":"v1"}"""),
        )
        routes.add("/zips/expired.zip", MockResponse().setResponseCode(403))
        routes.add("/zips/fresh.zip", MockResponse().setResponseCode(200).setBody(bundleZip(20)))
        assertEquals("v1", service().loadBundle(SectorCandidate(20, "C", "v1")).versionId) // [C-Resource-14]
        assertEquals(2, routes.hits("/sectors/bundle"))
    }

    @Test
    fun `unavailable is retried 3 times with 1 2 4 s`() = runBlocking {
        routes.add("/sectors/bundle", json("{}", 503))
        assertFailsWith<ResourceError.Unavailable> { service().loadBundle(SectorCandidate(20, "C", "v1")) }
        assertEquals(4, routes.hits("/sectors/bundle")) // [C-Resource-58]
        assertEquals(listOf(1_000L, 2_000L, 4_000L), sleeps)
    }

    @Test
    fun `bundle checks keep previous version`() = runBlocking {
        serveBundle(20, "v1", bundleZip(20))
        val s = service()
        s.loadBundle(SectorCandidate(20, "C", "v1"))

        fun swap(v: String, zip: Buffer) {
            routes.routes.clear(); serveBundle(20, v, zip)
        }
        swap("v2", bundleZip(20, extra = mapOf("../evil.txt" to "x")))
        assertFailsWith<ResourceError.InvalidBundle> { s.loadBundle(SectorCandidate(20, "C", "v2")) } // [C-Resource-16]
        assertFalse(File(tmp, "evil.txt").exists())
        swap("v3", zipOf(mapOf("sectors/20/other.json" to "{}")))
        assertFailsWith<ResourceError.InvalidBundle> { s.loadBundle(SectorCandidate(20, "C", "v3")) } // [C-Resource-17]
        swap("v4", bundleZip(20, bundle = bundleJson(20, version = "2027-01-01")))
        assertEquals(
            ResourceError.UnsupportedBundle("2027-01-01"),
            assertFailsWith<ResourceError.UnsupportedBundle> { s.loadBundle(SectorCandidate(20, "C", "v4")) }, // [C-Resource-18]
        )
        swap("v5", bundleZip(20, bundle = bundleJson(20, os = "ios")))
        assertFailsWith<ResourceError.InvalidBundle> { s.loadBundle(SectorCandidate(20, "C", "v5")) } // [C-Resource-19]
        swap("v6", bundleZip(20, bundle = bundleJson(21)))
        assertFailsWith<ResourceError.InvalidBundle> { s.loadBundle(SectorCandidate(20, "C", "v6")) }
        swap("v7", bundleZip(20, bundle = bundleJson(20, rfPath = "sectors/20/assets/rf_maps/missing.json")))
        assertFailsWith<ResourceError.InvalidBundle> { s.loadBundle(SectorCandidate(20, "C", "v7")) } // [C-Resource-20]
        swap("v8", Buffer().writeUtf8("not a zip"))
        assertFailsWith<ResourceError.InvalidBundle> { s.loadBundle(SectorCandidate(20, "C", "v8")) }

        // 이전 번들 버전은 그대로다
        val meta = BundleStore.forRoot(File(tmp, "store")).read(env, 20)!!
        assertEquals("v1", meta.versionId)
        assertEquals("v1", s.loadBundle(SectorCandidate(20, "C", "v1")).versionId)
        // 임시 폴더가 남지 않는다
        assertTrue(File(tmp, "store/korea-dev").listFiles()!!.none { it.name.startsWith(".tmp-") })
    }

    @Test
    fun `concurrent loads across instances download once`() = runBlocking {
        serveBundle(20, "v1", bundleZip(20))
        val s1 = service()
        val s2 = service()
        val results = (1..4).map { i -> async { (if (i % 2 == 0) s1 else s2).loadBundle(SectorCandidate(20, "C", "v1")) } }.awaitAll()
        assertTrue(results.all { it.versionId == "v1" })
        assertEquals(1, routes.hits("/zips/20-v1.zip")) // [C-Resource-02][C-Resource-63]
    }

    @Test
    fun `environments are stored separately`() = runBlocking {
        serveBundle(20, "v1", bundleZip(20))
        service().loadBundle(SectorCandidate(20, "C", "v1"))
        auth.mutableState.value = AuthState.SignedIn(auth.session(Environment(Region.KOREA, Stage.PROD)))
        service().loadBundle(SectorCandidate(20, "C", "v1"))
        assertEquals(2, routes.hits("/zips/20-v1.zip")) // [C-Resource-30]
        assertTrue(File(tmp, "store/korea-prod/sectors/20/meta.json").isFile)
    }

    // --- findStoredSectors ---

    @Test
    fun `findStoredSectors by wards and location`() = runBlocking {
        val s = service()
        serveBundle(20, "v1", bundleZip(20, bundle = bundleJson(20, wards = listOf("TJ-A", "TJ-B"))))
        routes.add("/sectors", json("""{"sectors":[{"id":20,"name":"C","bundle_version_id":"v1"},{"id":21,"name":"D","bundle_version_id":"w1"}]}"""))
        s.loadBundle(SectorCandidate(20, "C", "v1"))
        routes.routes.remove("/sectors/bundle")
        serveBundle(21, "w1", bundleZip(21, bundle = bundleJson(21, wards = listOf("TJ-A", "TJ-C"), lat = 37.40, lng = 126.64)))
        s.prefetchBundles(listOf(SectorCandidate(21, "D", "w1"))) // [C-Resource-78]
        s.findSectors(SectorQuery.Wards(listOf("TJ-A"))) // 확인 기록: tenant 12 [C-Resource-37]

        assertEquals(listOf(20), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-B"))).map { it.id }) // [C-Resource-72]
        // 맞은 수가 같으면 최근에 쓴 섹터 먼저 (21 은 미리 받기만 했다) [C-Resource-75]
        assertEquals(listOf(20, 21), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-A"))).map { it.id })
        assertEquals(listOf(21, 20), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-A", "TJ-C"))).map { it.id })
        assertEquals(SectorCandidate(20, "S20", "v1"), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-B"))).single()) // [C-Resource-76]

        // 위경도: 1 km 안, 가까운 순 [C-Resource-77]
        assertEquals(listOf(21, 20), s.findStoredSectors(SectorQuery.Location(37.4001, 126.6401)).map { it.id })
        assertEquals(emptyList(), s.findStoredSectors(SectorQuery.Location(37.5, 127.0)))

        val requests = server.requestCount
        // 다른 tenant 는 못 본다 [C-Resource-73]
        auth.mutableState.value = AuthState.SignedIn(auth.session(env).copy(tenant = Tenant(99, "o", "u")))
        assertEquals(emptyList(), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-A"))))
        auth.mutableState.value = AuthState.SignedIn(auth.session(env))
        // 30일 넘으면 안 준다 [C-Resource-74]
        clock += 31L * 24 * 3600 * 1000
        assertEquals(emptyList(), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-A"))))
        // 로그아웃이면 빈 목록 [C-Resource-71]
        clock -= 31L * 24 * 3600 * 1000
        auth.signOut()
        assertEquals(emptyList(), s.findStoredSectors(SectorQuery.Wards(listOf("TJ-A"))))
        assertEquals(requests, server.requestCount) // [C-Resource-70]
    }

    @Test
    fun `stale verification when server reports a different version`() = runBlocking {
        val s = service()
        serveBundle(20, "v1", bundleZip(20))
        s.loadBundle(SectorCandidate(20, "C", "v1"))
        clock += 1000
        routes.add("/sectors", json("""{"sectors":[{"id":20,"name":"C","bundle_version_id":"v2"}]}"""))
        s.findSectors(SectorQuery.Wards(listOf("TJ-A")))
        val meta = BundleStore.forRoot(File(tmp, "store")).read(env, 20)!!
        assertEquals(clock - 1000, meta.lastVerifiedAt) // 번들 버전이 다르면 바꾸지 않는다 [C-Resource-38]
        assertEquals(setOf(12), meta.tenantIds)
    }

    // --- 지우기 ---

    @Test
    fun `eviction removes unused first then oldest used`() = runBlocking {
        val s = service(limit = 2)
        for (id in listOf(1, 2)) {
            routes.routes.clear(); serveBundle(id, "v1", bundleZip(id)); clock += 1000
            s.loadBundle(SectorCandidate(id, "S", "v1"))
        }
        routes.routes.clear(); serveBundle(3, "v1", bundleZip(3)); clock += 1000
        s.prefetchBundles(listOf(SectorCandidate(3, "S", "v1")))
        routes.routes.clear(); serveBundle(4, "v1", bundleZip(4)); clock += 1000
        s.prefetchBundles(listOf(SectorCandidate(4, "S", "v1")))
        val store = BundleStore.forRoot(File(tmp, "store"))
        // 1, 2 는 이 프로세스에서 쓰는 중이라 남고, 쓰지 않은 3 이 먼저 지워진다 [C-Resource-34][C-Resource-35]
        assertEquals(setOf(1, 2, 4), store.all(env).map { it.sectorId }.toSet())
    }

    @Test
    fun `prefetch takes first three and skips failures`() = runBlocking {
        val s = service()
        routes.add("/sectors/bundle", json("{}", 500))
        s.prefetchBundles((1..4).map { SectorCandidate(it, "S", "v1") } + SectorCandidate(9, "N", null))
        // 실패해도 다음 섹터로 넘어가고 [C-Resource-82], 앞의 3개만 부른다 [C-Resource-79]
        assertEquals(3, routes.hits("/sectors/bundle"))
    }

    @Test
    fun `clearStored removes sectors of the session environment`() = runBlocking {
        val s = service()
        serveBundle(20, "v1", bundleZip(20))
        s.loadBundle(SectorCandidate(20, "C", "v1"))
        s.clearStored(20)
        assertNull(BundleStore.forRoot(File(tmp, "store")).read(env, 20))
        s.loadBundle(SectorCandidate(20, "C", "v1"))
        assertEquals(2, routes.hits("/zips/20-v1.zip"))
        auth.signOut()
        s.clearStored(null) // 세션이 없으면 모든 환경 [C-Resource-21]
        assertTrue(BundleStore.forRoot(File(tmp, "store")).all(env).isEmpty())
    }

    @Test
    fun `start-up cleans unfinished work and old versions`() {
        val root = File(tmp, "store2")
        File(root, "korea-dev/.tmp-abc/x").apply { parentFile.mkdirs(); writeText("x") }
        val sdir = File(root, "korea-dev/sectors/20").apply { mkdirs() }
        File(sdir, "v-old").mkdirs()
        File(sdir, "v-cur/sectors/20").mkdirs()
        File(sdir, "meta.json").writeText(
            SectorMeta(20, "C", "v", "2026-12-15", "v-cur", 0, null, 0, emptyList(), emptyList(), emptySet()).toJson(),
        )
        File(root, "korea-dev/sectors/21").mkdirs() // meta 없는 섹터
        BundleStore(root)
        assertFalse(File(root, "korea-dev/.tmp-abc").exists()) // [C-Resource-33]
        assertFalse(File(sdir, "v-old").exists())
        assertTrue(File(sdir, "v-cur").exists())
        assertFalse(File(root, "korea-dev/sectors/21").exists())
    }

    @Test
    fun `distance`() {
        val d = DefaultResourceService.distanceMeters(37.0, 127.0, 37.009, 127.0)
        assertTrue(d in 990.0..1010.0, "$d")
        assertNotEquals(0.0, d)
    }

    @Test
    fun `meta json round trip`() {
        val m = SectorMeta(20, "C", "v:1/2", "2026-12-15", "v-x", 5, null, 7, listOf("A"), listOf(37.1 to 127.2), setOf(3, 1))
        assertEquals(m, SectorMeta.fromJson(m.toJson()))
        assertContentEquals(listOf(1, 3), SectorMeta.fromJson(m.toJson()).tenantIds.sorted())
    }
}
