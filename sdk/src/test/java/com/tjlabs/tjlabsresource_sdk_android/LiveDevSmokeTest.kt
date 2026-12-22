package com.tjlabs.tjlabsresource_sdk_android

import android.content.ContextWrapper
import com.tjlabs.tjlabsauth_sdk_android.Auth
import com.tjlabs.tjlabsauth_sdk_android.AuthConfig
import com.tjlabs.tjlabsauth_sdk_android.Credentials
import com.tjlabs.tjlabsauth_sdk_android.Environment
import com.tjlabs.tjlabsauth_sdk_android.Region
import com.tjlabs.tjlabsauth_sdk_android.SdkInfo
import com.tjlabs.tjlabsauth_sdk_android.Stage
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

/**
 * 한국 dev 서버를 실제로 부르는 확인. 평소에는 돌지 않는다.
 *
 * TJLABS_LIVE_PROPS=<키가 든 properties 파일> ./gradlew :sdk:testDebugUnitTest --tests '*LiveDevSmokeTest*'
 *
 * 파일의 AUTH_CLIENT_KEY, AUTH_ACCESS_KEY_KOREA_DEV, AUTH_SECRET_ACCESS_KEY_KOREA_DEV 를 읽는다. 값은 출력하지 않는다.
 */
@EnabledIfEnvironmentVariable(named = "TJLABS_LIVE_PROPS", matches = ".+")
class LiveDevSmokeTest {
    @TempDir
    lateinit var tmp: File

    @Test
    fun `sign in, find sector 20 near Convensia, load its bundle`() = runBlocking {
        val p = Properties().apply { File(System.getenv("TJLABS_LIVE_PROPS")).inputStream().use { load(it) } }
        val env = Environment(Region.KOREA, Stage.DEV)
        val auth = Auth.makeService()
        val session = try {
            auth.signIn(
                object : ContextWrapper(null) {},
                AuthConfig(env, p.getProperty("AUTH_CLIENT_KEY"), "live-smoke", listOf(SdkInfo(ResourceModule.name, ResourceModule.version))),
                Credentials(p.getProperty("AUTH_ACCESS_KEY_KOREA_DEV"), p.getProperty("AUTH_SECRET_ACCESS_KEY_KOREA_DEV")),
            )
        } catch (e: Exception) {
            println("LIVE signIn failed: $e")
            throw e
        }
        println("LIVE signIn ok: tenant.id=${session.tenant.id} tenant.name=${session.tenant.name} expiresAt=${session.expiresAt}")

        val res = DefaultResourceService(BundleStore.forRoot(File(tmp, "store")), auth)
        val byLocation = res.findSectors(SectorQuery.Location(37.3925, 126.6386))
        println("LIVE findSectors(location) = ${byLocation.map { "${it.id}:${it.name}:${if (it.bundleVersionId != null) "bundle" else "null"}" }}")
        val target = byLocation.firstOrNull { it.id == 20 } ?: run {
            println("LIVE sector 20 not in location result")
            return@runBlocking
        }
        val t0 = System.currentTimeMillis()
        val bundle = res.loadBundle(target)
        val ms = System.currentTimeMillis() - t0
        val files = bundle.rootDirectory.walkTopDown().filter { it.isFile }.toList()
        println("LIVE loadBundle ok in ${ms}ms: versionId=${bundle.versionId} format=${bundle.formatVersion} files=${files.size} bytes=${files.sumOf { it.length() }}")
        files.sortedByDescending { it.length() }.take(5).forEach {
            println("LIVE   ${it.relativeTo(bundle.rootDirectory)} ${it.length()}")
        }
        val stored = res.findStoredSectors(SectorQuery.Location(37.3925, 126.6386))
        println("LIVE findStoredSectors(location) = ${stored.map { it.id }}")
        val again = res.loadBundle(target)
        println("LIVE reload same version from store: ${again.versionId == bundle.versionId}")
    }
}
