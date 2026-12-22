package com.tjlabs.tjlabsresource_sdk_android

import com.tjlabs.tjlabsauth_sdk_android.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** 이 SDK 가 읽을 수 있는 `bundle.json` 의 `version` [C-Resource-18]. */
internal val SUPPORTED_FORMAT_VERSIONS = setOf("2026-12-15")
internal const val BUNDLE_OS = "android" // [C-Resource-19]

/**
 * 섹터 하나의 저장 기록 (design.md 단말 저장 "저장 단위").
 * `meta.json` 으로 저장한다.
 */
internal data class SectorMeta(
    val sectorId: Int,
    val name: String,
    val versionId: String,
    val formatVersion: String,
    /** 풀어 둔 폴더 이름. `sectors/{id}/` 아래. */
    val versionDir: String,
    val downloadedAt: Long,
    /** `loadBundle` 이 반환한 시각. 미리 받고 쓰지 않았으면 `null` [C-Resource-83]. */
    val lastUsedAt: Long?,
    val lastVerifiedAt: Long?,
    val wardNames: List<String>,
    val buildings: List<Pair<Double, Double>>,
    val tenantIds: Set<Int>,
) {
    fun toJson(): String = buildJsonObject {
        put("sector_id", sectorId)
        put("name", name)
        put("version_id", versionId)
        put("format_version", formatVersion)
        put("version_dir", versionDir)
        put("downloaded_at", downloadedAt)
        put("last_used_at", lastUsedAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("last_verified_at", lastVerifiedAt?.let { JsonPrimitive(it) } ?: JsonNull)
        put("ward_names", buildJsonArray { wardNames.forEach { add(JsonPrimitive(it)) } })
        put("buildings", buildJsonArray {
            buildings.forEach { (lat, lng) -> add(buildJsonArray { add(JsonPrimitive(lat)); add(JsonPrimitive(lng)) }) }
        })
        put("tenant_ids", buildJsonArray { tenantIds.sorted().forEach { add(JsonPrimitive(it)) } })
    }.toString()

    companion object {
        fun fromJson(text: String): SectorMeta {
            val o = Json.parseToJsonElement(text).jsonObject
            return SectorMeta(
                sectorId = o["sector_id"]!!.jsonPrimitive.int,
                name = o["name"]?.jsonPrimitive?.contentOrNull ?: "",
                versionId = o["version_id"]!!.jsonPrimitive.content,
                formatVersion = o["format_version"]!!.jsonPrimitive.content,
                versionDir = o["version_dir"]!!.jsonPrimitive.content,
                downloadedAt = o["downloaded_at"]!!.jsonPrimitive.long,
                lastUsedAt = o["last_used_at"]?.jsonPrimitive?.longOrNull,
                lastVerifiedAt = o["last_verified_at"]?.jsonPrimitive?.longOrNull,
                wardNames = o["ward_names"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
                buildings = o["buildings"]?.jsonArray?.map {
                    val a = it.jsonArray
                    a[0].jsonPrimitive.double to a[1].jsonPrimitive.double
                } ?: emptyList(),
                tenantIds = o["tenant_ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }?.toSet() ?: emptySet(),
            )
        }
    }
}

/** 확인을 통과하고 풀어 둔 새 번들. 아직 저장소에 넣지 않았다. */
internal class StagedBundle(
    val sectorId: Int,
    val name: String,
    val formatVersion: String,
    val dir: File,
    val wardNames: List<String>,
    val buildings: List<Pair<Double, Double>>,
)

/**
 * 프로세스에 하나인 단말 저장소 [C-Resource-01].
 *
 * ```
 * {root}/                                   noBackupFilesDir/tjlabs-resource
 *   {region}-{stage}/                       환경 [C-Resource-30]
 *     sectors/{sectorId}/
 *       meta.json                           SectorMeta
 *       v-{sha256(versionId) 16자}/          풀어 둔 zip. 그 안에 sectors/{sectorId}/bundle.json, assets/...
 *     .tmp-{uuid}/                          받는 중 · 푸는 중 (실행할 때 지운다 [C-Resource-33])
 * ```
 */
internal class BundleStore(val root: File) {
    private val lock = Any()

    /** 이 프로세스에서 `loadBundle` 이 반환한 섹터. 상한을 넘어도 지우지 않는다 [C-Resource-35]. */
    private val inUse = ConcurrentHashMap.newKeySet<String>()

    init {
        cleanupOnStart()
    }

    fun envDir(env: Environment): File = File(root, "${env.region.name.lowercase()}-${env.stage.name.lowercase()}")

    private fun sectorDir(env: Environment, sectorId: Int) = File(envDir(env), "sectors/$sectorId")

    fun newTempDir(env: Environment): File {
        val dir = File(envDir(env), ".tmp-${UUID.randomUUID()}")
        if (!dir.mkdirs()) throw ResourceError.Storage("cannot create ${dir.name}")
        return dir
    }

    fun read(env: Environment, sectorId: Int): SectorMeta? = synchronized(lock) { readUnlocked(env, sectorId) }

    private fun readUnlocked(env: Environment, sectorId: Int): SectorMeta? {
        val f = File(sectorDir(env, sectorId), "meta.json")
        if (!f.isFile) return null
        return try {
            SectorMeta.fromJson(f.readText()).takeIf { File(sectorDir(env, sectorId), it.versionDir).isDirectory }
        } catch (_: Exception) {
            null
        }
    }

    fun all(env: Environment): List<SectorMeta> = synchronized(lock) {
        val dir = File(envDir(env), "sectors")
        (dir.listFiles() ?: emptyArray()).mapNotNull { it.name.toIntOrNull()?.let { id -> readUnlocked(env, id) } }
    }

    fun update(env: Environment, sectorId: Int, change: (SectorMeta) -> SectorMeta) {
        synchronized(lock) {
            val m = readUnlocked(env, sectorId) ?: return
            writeMeta(env, change(m))
        }
    }

    fun open(env: Environment, meta: SectorMeta): SectorBundle = StoredSectorBundle(
        sectorId = meta.sectorId,
        versionId = meta.versionId,
        formatVersion = meta.formatVersion,
        rootDirectory = File(sectorDir(env, meta.sectorId), meta.versionDir),
    )

    fun markUsed(env: Environment, sectorId: Int, now: Long) {
        inUse += key(env, sectorId)
        update(env, sectorId) { it.copy(lastUsedAt = now) }
    }

    /**
     * 풀어 둔 새 번들 버전을 한 번에 바꿔 넣는다 [C-Resource-31].
     * 폴더를 먼저 옮기고 meta.json 을 바꾼다. 중간에 끝나도 meta 는 온전한 한 번들 버전만 가리킨다.
     */
    fun commit(env: Environment, staged: StagedBundle, versionId: String, tenantId: Int?, now: Long): SectorMeta =
        synchronized(lock) {
            val sdir = sectorDir(env, staged.sectorId)
            if (!sdir.isDirectory && !sdir.mkdirs()) throw ResourceError.Storage("cannot create sector dir")
            val dirName = "v-" + sha256(versionId).take(16)
            val target = File(sdir, dirName)
            val previous = readUnlocked(env, staged.sectorId)
            if (target.exists()) {
                // 같은 번들 버전을 다시 받았다. 이전 폴더는 열린 SectorBundle 이 있을 수 있어 옆으로 치운다.
                val aside = File(envDir(env), ".tmp-${UUID.randomUUID()}")
                target.renameTo(aside)
                aside.deleteRecursively()
            }
            if (!staged.dir.renameTo(target)) throw ResourceError.Storage("cannot move bundle into place")
            val meta = SectorMeta(
                sectorId = staged.sectorId,
                name = staged.name,
                versionId = versionId,
                formatVersion = staged.formatVersion,
                versionDir = dirName,
                downloadedAt = now,
                lastUsedAt = previous?.lastUsedAt,
                lastVerifiedAt = now, // [C-Resource-38]
                wardNames = staged.wardNames,
                buildings = staged.buildings,
                tenantIds = (previous?.tenantIds ?: emptySet()) + listOfNotNull(tenantId),
            )
            writeMeta(env, meta)
            // 이전 번들 버전의 폴더는 열린 SectorBundle 이 읽고 있을 수 있다. 다음 실행 때 지운다 [C-Resource-25].
            meta
        }

    /** [C-Resource-34] 한 환경의 섹터가 상한을 넘으면 쓰지 않은 것 → 오래 쓰지 않은 것 순서로 지운다. */
    fun evict(env: Environment, limit: Int, keep: Int) {
        synchronized(lock) {
            val metas = all(env)
            var excess = metas.size - limit
            if (excess <= 0) return
            val order = metas
                .filter { it.sectorId != keep && key(env, it.sectorId) !in inUse }
                .sortedWith(compareBy<SectorMeta>({ it.lastUsedAt != null }, { it.lastUsedAt ?: it.downloadedAt }))
            for (m in order) {
                if (excess <= 0) break
                ResourceLog.d("evict sector=${m.sectorId}")
                sectorDir(env, m.sectorId).deleteRecursively()
                excess--
            }
        }
    }

    /** 섹터 하나 또는 그 환경 전부를 지운다. `env` 가 `null` 이면 모든 환경. */
    fun clear(env: Environment?, sectorId: Int?) {
        synchronized(lock) {
            val envDirs = if (env != null) listOf(envDir(env)) else (root.listFiles()?.filter { it.isDirectory } ?: emptyList())
            for (dir in envDirs) {
                if (sectorId == null) {
                    File(dir, "sectors").deleteRecursively()
                } else {
                    File(dir, "sectors/$sectorId").deleteRecursively()
                }
                inUse.removeIf { it.startsWith(dir.name + "/") && (sectorId == null || it == "${dir.name}/$sectorId") }
            }
        }
    }

    private fun writeMeta(env: Environment, meta: SectorMeta) {
        val dir = sectorDir(env, meta.sectorId)
        val tmp = File(dir, "meta.json.tmp")
        try {
            tmp.writeText(meta.toJson())
            if (!tmp.renameTo(File(dir, "meta.json"))) throw IOException("rename failed")
        } catch (e: IOException) {
            throw ResourceError.Storage("cannot write meta: ${e.message}")
        }
    }

    /** [C-Resource-33] 끝나지 않은 저장의 흔적과, meta 가 가리키지 않는 이전 번들 버전을 지운다. */
    private fun cleanupOnStart() {
        val envDirs = root.listFiles()?.filter { it.isDirectory } ?: return
        for (env in envDirs) {
            env.listFiles()?.filter { it.name.startsWith(".tmp-") }?.forEach { it.deleteRecursively() }
            File(env, "sectors").listFiles()?.forEach { sdir ->
                File(sdir, "meta.json.tmp").delete()
                val current = try {
                    SectorMeta.fromJson(File(sdir, "meta.json").readText()).versionDir
                } catch (_: Exception) {
                    null
                }
                if (current == null) {
                    sdir.deleteRecursively()
                } else {
                    sdir.listFiles()?.filter { it.isDirectory && it.name != current }?.forEach { it.deleteRecursively() }
                }
            }
        }
    }

    private fun key(env: Environment, sectorId: Int) = "${envDir(env).name}/$sectorId"

    companion object {
        private val stores = ConcurrentHashMap<String, BundleStore>()

        fun forRoot(root: File): BundleStore = stores.computeIfAbsent(root.absoluteFile.path) { BundleStore(root.absoluteFile) }

        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** zip 을 풀고 번들 확인을 한다 (design.md "번들 확인"). 통과하지 못하면 폴더를 지우고 던진다. */
internal object BundleUnpacker {

    fun unpackAndValidate(zip: File, dest: File, sectorId: Int): StagedBundle {
        try {
            val entries = unzip(zip, dest)
            return validate(dest, entries, sectorId)
        } catch (e: Throwable) {
            dest.deleteRecursively()
            throw e
        }
    }

    private fun unzip(zip: File, dest: File): Set<String> {
        val names = mutableSetOf<String>()
        val rootPath = dest.canonicalPath + File.separator
        try {
            ZipFile(zip).use { zf ->
                for (entry in zf.entries()) {
                    val name = entry.name
                    // [C-Resource-16] 절대 경로나 `..` 가 든 항목
                    if (!isSafeRelative(name)) throw ResourceError.InvalidBundle("unsafe entry path: $name")
                    val out = File(dest, name)
                    if (!(out.canonicalPath + if (entry.isDirectory) File.separator else "").startsWith(rootPath)) {
                        throw ResourceError.InvalidBundle("entry outside root: $name")
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                        continue
                    }
                    out.parentFile?.mkdirs()
                    try {
                        zf.getInputStream(entry).use { ins -> out.outputStream().use { ins.copyTo(it, 64 * 1024) } }
                    } catch (e: ZipException) {
                        throw ResourceError.InvalidBundle("corrupt entry $name")
                    } catch (e: IOException) {
                        throw ResourceError.Storage("cannot write $name: ${e.message}") // [C-Resource-32]
                    }
                    names += name.trimStart('/')
                }
            }
        } catch (e: ZipException) {
            throw ResourceError.InvalidBundle("not a zip: ${e.message}")
        } catch (e: ResourceError) {
            throw e
        } catch (e: IOException) {
            throw ResourceError.Storage("cannot read zip: ${e.message}")
        }
        return names
    }

    private fun validate(dest: File, entries: Set<String>, sectorId: Int): StagedBundle {
        val path = "sectors/$sectorId/bundle.json"
        if (path !in entries) throw ResourceError.InvalidBundle("missing $path") // [C-Resource-17]
        val json: JsonObject = try {
            Json.parseToJsonElement(File(dest, path).readText()).jsonObject
        } catch (e: Exception) {
            throw ResourceError.InvalidBundle("bundle.json is not a JSON object")
        }
        val version = (json["version"] as? JsonPrimitive)?.contentOrNull
        if (version == null || version !in SUPPORTED_FORMAT_VERSIONS) {
            throw ResourceError.UnsupportedBundle(version ?: "") // [C-Resource-18]
        }
        val id = (json["id"] as? JsonPrimitive)?.intOrNull
        if (id != sectorId) throw ResourceError.InvalidBundle("id $id != $sectorId") // [C-Resource-19]
        val os = (json["operating_system"] as? JsonPrimitive)?.contentOrNull
        if (os != BUNDLE_OS) throw ResourceError.InvalidBundle("operating_system $os != $BUNDLE_OS")

        val filePaths = mutableListOf<String>()
        val wards = linkedSetOf<String>()
        val buildings = mutableListOf<Pair<Double, Double>>()
        fun collectFilePath(o: JsonElement?) {
            val fp = ((o as? JsonObject)?.get("file_path") as? JsonPrimitive)?.contentOrNull
            if (fp != null) filePaths += fp
        }
        (json["rf_maps"] as? JsonArray)?.forEach { collectFilePath(it) }
        (json["simulations"] as? JsonArray)?.forEach { collectFilePath(it) }
        (json["buildings"] as? JsonArray)?.forEach { b ->
            val bo = b as? JsonObject ?: return@forEach
            val lat = (bo["latitude"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
            val lng = (bo["longitude"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
            if (lat != null && lng != null) buildings += lat to lng // [C-Resource-84]
            (bo["levels"] as? JsonArray)?.forEach { l ->
                val lo = l as? JsonObject ?: return@forEach
                collectFilePath(lo["parking_matches"])
                (lo["wards"] as? JsonArray)?.forEach { w ->
                    ((w as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull?.let { wards += it } // [C-Resource-36]
                }
            }
        }
        for (fp in filePaths) {
            if (!isSafeRelative(fp) || fp.trimStart('/') !in entries) {
                throw ResourceError.InvalidBundle("missing file_path $fp") // [C-Resource-20]
            }
        }
        return StagedBundle(
            sectorId = sectorId,
            name = (json["name"] as? JsonPrimitive)?.contentOrNull ?: "",
            formatVersion = version,
            dir = dest,
            wardNames = wards.toList(),
            buildings = buildings,
        )
    }

    fun isSafeRelative(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || path.startsWith("\\")) return false
        if (path.length >= 2 && path[1] == ':') return false
        return path.split('/', '\\').none { it == ".." }
    }
}

internal class StoredSectorBundle(
    override val sectorId: Int,
    override val versionId: String,
    override val formatVersion: String,
    override val rootDirectory: File,
) : SectorBundle {
    override val bundleJsonPath: String = "sectors/$sectorId/bundle.json"

    override fun file(path: String): File {
        if (!BundleUnpacker.isSafeRelative(path)) throw ResourceError.InvalidBundle("path outside bundle: $path")
        val f = File(rootDirectory, path)
        val inside = try {
            f.canonicalPath.startsWith(rootDirectory.canonicalPath + File.separator)
        } catch (_: IOException) {
            false
        }
        if (!inside || !f.isFile) throw ResourceError.InvalidBundle("no such file in bundle: $path") // [C-Resource-23]
        return f
    }

    override suspend fun readText(path: String): String = String(readBytes(path), Charsets.UTF_8)

    override suspend fun readBytes(path: String): ByteArray {
        val f = file(path)
        return withContext(Dispatchers.IO) {
            try {
                f.readBytes()
            } catch (e: IOException) {
                throw ResourceError.Storage("cannot read $path: ${e.message}")
            }
        }
    }

    override fun toString(): String = "SectorBundle(sectorId=$sectorId, versionId=$versionId, formatVersion=$formatVersion)"
}
