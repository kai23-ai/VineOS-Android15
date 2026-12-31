package com.hexadecinull.vineos.data.repository

import android.content.Context
import android.net.Uri
import com.hexadecinull.vineos.data.models.DownloadProgress
import com.hexadecinull.vineos.data.models.ROMDownloadState
import com.hexadecinull.vineos.data.models.ROMImage
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

@Singleton
class ROMRepository @Inject constructor(@ApplicationContext private val context: Context, private val httpClient: OkHttpClient) {
    private val romsDir = File(context.filesDir, "roms").also { it.mkdirs() }
    private val localRomsFile = File(romsDir, "local_roms.json")
    private val json = Json { ignoreUnknownKeys = true }

    private val _manifestRoms = MutableStateFlow<List<ROMImage>>(emptyList())
    private val _localRoms = MutableStateFlow(loadLocalRoms())
    val roms: Flow<List<ROMImage>> = combine(_manifestRoms, _localRoms) { manifest, local -> manifest + local }

    private val _downloadProgress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val downloadProgress: Flow<Map<String, DownloadProgress>> = _downloadProgress.asStateFlow()

    suspend fun fetchManifest(): Result<List<ROMImage>> = withContext(Dispatchers.IO) {
        runCatching {
            val net = runCatching {
                val request = Request.Builder().url(MANIFEST_URL).build()
                val body = httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body.string()
                }
                json.decodeFromString<ROMManifest>(body)
            }.getOrNull()

            val remote = net?.roms ?: emptyList()

            // bundled: locally shipped vrom entries (e.g. Android 15) always present,
            // merged with whatever comes from the network. Bundled local ROMs are
            // registered as already-imported so the user just has to place the .vrom file.
            val bundled = loadBundledRoms()
            val byId = LinkedHashMap<String, ROMImage>()
            for (rom in remote) byId[rom.id] = rom
            for (rom in bundled) if (!byId.containsKey(rom.id)) byId[rom.id] = rom

            val enriched = byId.values.map { rom ->
                val localFile = File(romsDir, "${rom.id}.vrom")
                val downloaded = localFile.exists() && (rom.sha256.isEmpty() || verifyFile(localFile, rom.sha256))
                rom.copy(
                    localPath = if (localFile.exists()) localFile.absolutePath else null,
                    isDownloaded = downloaded,
                    downloadState = when {
                        downloaded -> ROMDownloadState.READY
                        localFile.exists() -> ROMDownloadState.CORRUPTED
                        else -> rom.fallbackState()
                    },
                )
            }
            _manifestRoms.value = enriched
            enriched
        }
    }

    private fun ROMImage.fallbackState(): ROMDownloadState =
        // bundled/manifest-with-external-download entries live in the repo/system;
        // they show as ready-to-import so the "import local .vrom" path is obvious.
        if (isLocal || downloadUrl.isEmpty()) ROMDownloadState.READY else ROMDownloadState.NOT_DOWNLOADED

    private fun loadBundledRoms(): List<ROMImage> {
        val out = mutableListOf<ROMImage>()
        val assetManifests = listOf(
            "rom_manifest_15.json",
            "rom_manifest_12.json",
            "rom_manifest_11.json",
        )
        for (name in assetManifests) {
            try {
                context.assets.open(name).bufferedReader().use { reader ->
                    val text = reader.readText()
                    val parsed = json.decodeFromString<ROMManifestJson>(text)
                    for (rom in parsed.roms) {
                        out += ROMImage(
                            id = rom.id,
                            displayName = rom.displayName,
                            androidVersion = rom.androidVersion,
                            apiLevel = rom.apiLevel,
                            description = rom.description,
                            downloadUrl = rom.downloadUrl,
                            sha256 = rom.sha256,
                            sizeBytes = rom.sizeBytes,
                            minHostApiLevel = rom.minHostApiLevel,
                            supportedAbis = rom.supportedAbis,
                            has32BitSupport = rom.has32BitSupport,
                            releaseDate = rom.releaseDate,
                            isLocal = false,
                            localPath = null,
                            isDownloaded = false,
                            downloadState = ROMDownloadState.NOT_DOWNLOADED,
                        )
                    }
                }
            } catch (_: Exception) {
                // not shipped in this build, skip
            }
        }
        return out
    }

    @Serializable
    private data class ROMManifestJson(
        val roms: List<BundledRomEntry>,
    )

    @Serializable
    private data class BundledRomEntry(
        val id: String,
        val displayName: String,
        val androidVersion: String,
        val apiLevel: Int,
        val description: String,
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val minHostApiLevel: Int = 26,
        val supportedAbis: List<String>,
        val has32BitSupport: Boolean,
        val releaseDate: String,
    )

    suspend fun download(rom: ROMImage, onProgress: (DownloadProgress) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dest = File(romsDir, "${rom.id}.vrom")
            updateProgress(rom.id, 0L, rom.sizeBytes, ROMDownloadState.DOWNLOADING)

            val request = Request.Builder().url(rom.downloadUrl).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                val body = response.body
                val totalBytes = body.contentLength().takeIf { it > 0 } ?: rom.sizeBytes

                dest.outputStream().buffered(BUFFER_SIZE).use { out ->
                    body.byteStream().buffered(BUFFER_SIZE).use { input ->
                        var downloaded = 0L
                        val buf = ByteArray(BUFFER_SIZE)
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read)
                            downloaded += read
                            val progress = DownloadProgress(rom.id, downloaded, totalBytes, ROMDownloadState.DOWNLOADING)
                            updateProgress(rom.id, downloaded, totalBytes, ROMDownloadState.DOWNLOADING)
                            onProgress(progress)
                        }
                    }
                }
            }

            updateProgress(rom.id, rom.sizeBytes, rom.sizeBytes, ROMDownloadState.VERIFYING)
            if (!verifyFile(dest, rom.sha256)) {
                dest.delete()
                updateProgress(rom.id, 0L, rom.sizeBytes, ROMDownloadState.CORRUPTED)
                error("SHA-256 verification failed for ${rom.id}")
            }

            updateProgress(rom.id, rom.sizeBytes, rom.sizeBytes, ROMDownloadState.READY)
            refreshROM(rom.id, dest)
            dest
        }
    }

    suspend fun delete(rom: ROMImage) = withContext(Dispatchers.IO) {
        if (rom.isLocal) {
            rom.localPath?.let { File(it).delete() }
            _localRoms.value = _localRoms.value.filterNot { it.id == rom.id }
            saveLocalRoms()
        } else {
            File(romsDir, "${rom.id}.vrom").delete()
            refreshROM(rom.id, null)
        }
    }

    // Copies a picked .vrom into app storage, reads its embedded manifest.json for metadata, and registers it alongside the manifest-fetched ROMs
    suspend fun importLocalRom(sourceUri: Uri): Result<ROMImage> = withContext(Dispatchers.IO) {
        runCatching {
            val id = "local-${UUID.randomUUID()}"
            val dest = File(romsDir, "$id.vrom")

            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                dest.outputStream().buffered(BUFFER_SIZE).use { output -> input.copyTo(output, BUFFER_SIZE) }
            } ?: error("Could not open the selected file")

            val entry = runCatching { readVromManifest(dest) }.getOrNull()
                ?: run {
                    dest.delete()
                    error("Not a valid .vrom file (missing or unreadable manifest.json)")
                }

            val rom = ROMImage(
                id = id,
                displayName = entry.displayName,
                androidVersion = entry.androidVersion,
                apiLevel = entry.apiLevel,
                description = "Imported from device storage",
                downloadUrl = "",
                sha256 = hashFile(dest),
                sizeBytes = dest.length(),
                supportedAbis = entry.supportedAbis,
                has32BitSupport = entry.has32BitSupport,
                releaseDate = entry.releaseDate,
                isLocal = true,
                localPath = dest.absolutePath,
                isDownloaded = true,
                downloadState = ROMDownloadState.READY,
            )

            _localRoms.value = _localRoms.value + rom
            saveLocalRoms()
            rom
        }
    }

    private fun readVromManifest(vromFile: File): VromManifestEntry {
        ZipFile(vromFile).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: error("manifest.json not found in archive")
            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
            return json.decodeFromString(text)
        }
    }

    private fun loadLocalRoms(): List<ROMImage> {
        if (!localRomsFile.exists()) return emptyList()
        return runCatching { json.decodeFromString<List<ROMImage>>(localRomsFile.readText()) }.getOrDefault(emptyList())
    }

    private fun saveLocalRoms() {
        runCatching { localRomsFile.writeText(json.encodeToString(_localRoms.value)) }
    }

    fun getROMFile(romId: String): File? {
        val f = File(romsDir, "$romId.vrom")
        return if (f.exists()) f else null
    }

    fun getRom(romId: String): ROMImage? = (_manifestRoms.value + _localRoms.value).find { it.id == romId }

    private fun hashFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(BUFFER_SIZE).use { stream ->
            val buf = ByteArray(BUFFER_SIZE)
            var read: Int
            while (stream.read(buf).also { read = it } != -1) digest.update(buf, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verifyFile(file: File, expectedSha256: String): Boolean {
        if (!file.exists()) return false
        return hashFile(file).equals(expectedSha256, ignoreCase = true)
    }

    private fun updateProgress(romId: String, downloaded: Long, total: Long, state: ROMDownloadState) {
        _downloadProgress.value = _downloadProgress.value + (romId to DownloadProgress(romId, downloaded, total, state))
    }

    private fun refreshROM(romId: String, localFile: File?) {
        _manifestRoms.value = _manifestRoms.value.map { rom ->
            if (rom.id == romId) {
                rom.copy(
                    localPath = localFile?.absolutePath,
                    isDownloaded = localFile != null,
                    downloadState = if (localFile != null) ROMDownloadState.READY else ROMDownloadState.NOT_DOWNLOADED,
                )
            } else {
                rom
            }
        }
    }

    @Serializable
    private data class VromManifestEntry(
        val displayName: String,
        val androidVersion: String,
        val apiLevel: Int,
        val supportedAbis: List<String>,
        val has32BitSupport: Boolean = false,
        val releaseDate: String = "",
    )

    companion object {
        private const val MANIFEST_URL = "https://vineos.hexadecinull.dpdns.org/roms/manifest.json"
        private const val BUFFER_SIZE = 64 * 1024
    }
}
