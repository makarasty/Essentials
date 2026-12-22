package essential.core.service.web.maps

import arc.Core
import arc.files.Fi
import arc.util.Log
import essential.common.database.data.getMapRatings
import essential.common.database.data.getPlayerDataByAccountID
import essential.common.log.LogType
import essential.common.log.writeLog
import essential.common.rootPath
import essential.core.service.web.MapRenderTuning
import essential.core.service.web.WebServerTuning
import essential.core.service.web.refuseBodyOver
import essential.core.service.web.WebService.Companion.conf
import essential.core.service.web.auth.UserSession
import essential.core.service.web.auth.isBanned
import essential.common.onGameThread
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mindustry.Vars
import mindustry.io.MapIO
import mindustry.io.SaveIO
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.InflaterInputStream
import kotlin.time.Duration.Companion.seconds

/** Far above any map of the largest editor size; a few kilobytes of zeros can inflate to gigabytes. */
private const val MAX_INFLATED_MAP_BYTES = 64L * 1024 * 1024

/** Whether the zlib stream in [bytes] unpacks to more than [limit] bytes, found without keeping any of it. */
internal fun inflatesPast(bytes: ByteArray, limit: Long = MAX_INFLATED_MAP_BYTES): Boolean =
    InflaterInputStream(bytes.inputStream()).use { input ->
        val scratch = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (total <= limit) {
            val read = input.read(scratch)
            if (read == -1) break
            total += read
        }
        total > limit
    }

/**
 * Width and height the game will allocate when it loads the save in [bytes]. They sit in the map region; the
 * width and height tags [MapIO.createMap] reports are free text the uploader can set to anything.
 */
internal fun mapSize(bytes: ByteArray): Pair<Int, Int> =
    DataInputStream(InflaterInputStream(bytes.inputStream()).buffered()).use { input ->
        input.skipNBytes(SaveIO.header.size.toLong())
        val version = input.readInt()
        // Regions are length-prefixed: meta and content, plus data patches since save version 11.
        repeat(if (version >= 11) 3 else 2) { input.skipNBytes(input.readInt().toLong()) }
        input.readInt()
        input.readUnsignedShort() to input.readUnsignedShort()
    }

@Serializable
data class MapInfo(
    val name: String,
    val author: String,
    val description: String,
    val planet: String,
    val preview: String? = null,
    val thumbnail: String? = null,
    val votes: Int = 0,
    val uploader: String? = null
)

/**
 * Who uploaded a map. [accountID] decides who may delete or replace it, since player names are not unique;
 * [name] is only shown in the panel, so the account ID - the web login - is never sent to other players.
 * Records from before account IDs were kept have a null [accountID]: they still reserve their map but match
 * no one, so those maps are left for an operator to remove on disk rather than guessed back to an account by name.
 */
@Serializable
data class MapUploader(val accountID: String?, val name: String)

class MapController {
    /**
     * `Vars.maps.all()` hands back the engine's own live Seq, and this module's upload and delete
     * handlers post `Vars.maps.reload()` - which clears it - to the game thread. Searching a copy
     * also keeps the file hashing that some of those searches do off the game thread.
     */
    private suspend fun allMaps(): List<mindustry.maps.Map> = onGameThread { Vars.maps.all().toList() }

    private sealed interface RenderJobSubmission {
        data class Submitted(val jobId: String) : RenderJobSubmission
        data object Unsupported : RenderJobSubmission
        data object Failed : RenderJobSubmission
    }

    private class FetchTask(
        val hash: String,
        val msavBytes: ByteArray,
        val fileName: String,
        val mapName: String,
        val width: Int?,
        val deferred: CompletableDeferred<ByteArray?>
    )

    private class MapHashCacheEntry(val lastModified: Long, val size: Long, val hash: String)

    private val activeTasks = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()
    // A task the worker never gets to, one a cancellation catches between send and receive included, is answered null
    private val fetchChannel = Channel<FetchTask>(MapRenderTuning.MAX_QUEUED_FETCHES, onUndeliveredElement = ::finishTask)
    private val fetchSemaphore = Semaphore(MapRenderTuning.CONCURRENT_FETCHES)
    private val mapHashCache = ConcurrentHashMap<String, MapHashCacheEntry>()
    private val directRenderEndpoints = ConcurrentHashMap.newKeySet<String>()
    internal val uploadersMap = Collections.synchronizedMap(mutableMapOf<String, MapUploader>())

    val webCacheDir = File(rootPath.child("data/webCache").absolutePath())
    val uploadersFile = File(rootPath.child("data/map_uploaders.json").absolutePath())

    fun init(scope: CoroutineScope) {
        // Create upload directory if it doesn't exist
        val uploadDir = File(conf.uploadPath)
        if (!uploadDir.exists()) {
            uploadDir.mkdirs()
        }

        // Create web image cache directory if it doesn't exist
        if (!webCacheDir.exists()) {
            webCacheDir.mkdirs()
        }

        // Load map uploaders JSON if it exists
        if (uploadersFile.exists()) {
            try {
                val jsonText = uploadersFile.readText()
                // Older files map each map name straight to the uploader's player name.
                val loadedMap = Json.parseToJsonElement(jsonText).jsonObject.mapValues { (_, value) ->
                    if (value is JsonPrimitive) MapUploader(null, value.content) else Json.decodeFromJsonElement<MapUploader>(value)
                }
                uploadersMap.putAll(loadedMap)
                Log.info("Loaded ${loadedMap.size} map uploaders from JSON")
            } catch (e: Exception) {
                Log.err("Failed to load map uploaders JSON", e)
            }
        }

        // on completion, not inside the worker: also when the scope is cancelled before the worker ever ran
        scope.launch {
            processFetchQueue()
        }.invokeOnCompletion { fetchChannel.cancel() }
        scope.launch {
            delay(MapRenderTuning.CACHE_WARMUP_DELAY_MS)
            warmupMapImageCache()
        }
    }

    private fun getMapHash(mapFile: File): String? {
        if (!mapFile.exists()) return null
        val path = mapFile.absolutePath
        val lastModified = mapFile.lastModified()
        val size = mapFile.length()
        val entry = mapHashCache[path]
        if (entry != null && entry.lastModified == lastModified && entry.size == size) {
            return entry.hash
        }
        try {
            val bytes = mapFile.readBytes()
            val hash = sha256Hex(bytes)
            mapHashCache[path] = MapHashCacheEntry(lastModified, size, hash)
            return hash
        } catch (e: Exception) {
            Log.err("Failed to calculate map hash for ${mapFile.name}", e)
            return null
        }
    }

    /**
     * Whether this uploader may write over what is already under these two keys. Split out of the handler
     * so the rule can be exercised without a multipart request carrying a valid .msav.
     */
    internal fun mayReplaceExisting(accountID: String, fileExists: Boolean, fileOwner: MapUploader?, nameTaken: Boolean, nameOwner: MapUploader?): Boolean {
        val clobbersFile = fileExists && fileOwner?.accountID != accountID
        val clobbersName = nameTaken && nameOwner?.accountID != accountID
        return !clobbersFile && !clobbersName
    }

    suspend fun handleMapUpload(call: ApplicationCall) {
        // The uploader's account decides who may delete this map later, so it has to be a real caller
        // rather than a placeholder standing in for the absence of one.
        val session = call.sessions.get<UserSession>()
            ?: return call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
        if (isBanned(getPlayerDataByAccountID(session.accountID))) {
            return call.respond(HttpStatusCode.Forbidden, "You are banned")
        }

        // the whole request: the per-file limit below bounds neither extra parts nor form fields
        if (call.refuseBodyOver(conf.maxFileSize + WebServerTuning.UPLOAD_FRAMING_LIMIT)) return

        val multipart = call.receiveMultipart()
        var fileName = ""
        var fileBytes: ByteArray? = null
        var fileTooLarge = false

        multipart.forEachPart { part ->
            when (part) {
                is PartData.FileItem -> {
                    fileName = part.originalFileName ?: "unknown.msav"
                    val bytes = readLimitedBytes(part.provider(), conf.maxFileSize)
                    if (bytes == null) {
                        fileTooLarge = true
                    } else {
                        fileBytes = bytes
                    }
                }
                else -> {}
            }
            part.release()
        }

        if (fileTooLarge) {
            call.respond(HttpStatusCode.BadRequest, "File too large")
            return
        }

        val bytes = fileBytes
        if (bytes == null) {
            call.respond(HttpStatusCode.BadRequest, "No file uploaded")
            return
        }

        // Validate file extension
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') ||
            !fileName.endsWith(".msav", ignoreCase = true)
        ) {
            call.respond(HttpStatusCode.BadRequest, "Invalid file type. Only .msav files are allowed")
            return
        }

        // Create temporary file for validation
        val tempFile = File.createTempFile("map_", ".msav")
        tempFile.writeBytes(bytes)

        // Validate map file without affecting the current game state
        try {
            // before the game parses it: the parser allocates whatever the stream unpacks to
            require(!inflatesPast(bytes)) { "Map unpacks to more than $MAX_INFLATED_MAP_BYTES bytes" }
            val parsedMap = MapIO.createMap(Fi(tempFile.absolutePath), true)
            val (width, height) = mapSize(bytes)
            val sides = 1..WebServerTuning.MAX_MAP_SIDE
            if (listOf(parsedMap.width, parsedMap.height, width, height).any { it !in sides }) {
                throw IllegalArgumentException("Invalid map dimensions: ${parsedMap.width}x${parsedMap.height}, really ${width}x$height")
            }

            // Save the file
            val uploadDir = File(conf.uploadPath).canonicalFile
            val targetFile = File(uploadDir, fileName).canonicalFile
            if (targetFile.parentFile != uploadDir) {
                tempFile.delete()
                call.respond(HttpStatusCode.BadRequest, "Invalid upload filename")
                return
            }

            val mapName = parsedMap.name()

            // Ownership is recorded under the map's own name while the file is stored under the uploaded
            // file name, so an upload can clobber either one on its own. Both are refused unless the
            // caller already owns what is being replaced, because taking over the record is what gives
            // the delete endpoint its answer. A file with no uploader record - one predating the record,
            // or a map shipped with the server - belongs to nobody here and cannot be claimed by
            // re-uploading over it; replacing those stays an operator's job on disk. The same goes for its
            // name: delete finds maps by name, so a second file under it would let its uploader delete the first.
            //
            // A record whose map is no longer loaded reserves nothing: it would otherwise let one account
            // squat unbounded names by re-uploading one file under edited internal names.
            val maps = allMaps()
            val fileOwner = maps.find { it.file.name().equals(fileName, ignoreCase = true) }
                ?.let { uploadersMap[it.name()] }
            val nameTaken = maps.any { it.name() == mapName }
            if (!mayReplaceExisting(session.accountID, targetFile.exists(), fileOwner, nameTaken, uploadersMap[mapName])) {
                tempFile.delete()
                call.respond(HttpStatusCode.Forbidden, "A map by that name already exists and is not yours")
                return
            }

            Files.copy(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            tempFile.delete()

            // Fetch and cache map image immediately on upload using the local map render API (async queueing)
            essential.core.Main.scope.launch {
                try {
                    val hash = sha256Hex(bytes)
                    queueFetchMapImage(hash, bytes, fileName, mapName)
                } catch (e: Exception) {
                    Log.err("Error pre-generating map image on upload", e)
                }
            }

            // Save uploader to JSON file
            try {
                uploadersMap[mapName] = MapUploader(session.accountID, session.username)
                withContext(Dispatchers.IO) {
                    synchronized(uploadersMap) {
                        val jsonText = Json.encodeToString(uploadersMap.toMap())
                        uploadersFile.writeText(jsonText)
                    }
                }
            } catch (e: Exception) {
                Log.err("Failed to save map uploader to JSON file", e)
            }

            // Log the upload details
            try {
                writeLog(
                    LogType.Web,
                    "User '${session.username}' uploaded file '$fileName' (Map name: '${parsedMap.plainName()}', Author: '${parsedMap.plainAuthor()}', Version: ${parsedMap.version}, Build: ${parsedMap.build}, Size: ${parsedMap.width}x${parsedMap.height})"
                )
            } catch (le: Exception) {
                Log.err("Error writing upload log", le)
            }

            // Reload maps
            Core.app.post {
                Vars.maps.reload()
                Log.info("Maps reloaded after upload: $fileName")
            }

            call.respond(HttpStatusCode.OK, "Map uploaded successfully")
        } catch (e: Exception) {
            tempFile.delete()
            Log.err("Map validation error", e)
            call.respond(HttpStatusCode.BadRequest, "Invalid map file: ${e.message}")
        }
    }

    suspend fun handleMapDelete(call: ApplicationCall, mapName: String) {
        val session = call.sessions.get<UserSession>()
        if (session == null) {
            call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
            return
        }
        if (isBanned(getPlayerDataByAccountID(session.accountID))) {
            call.respond(HttpStatusCode.Forbidden, "You are banned")
            return
        }

        val map = allMaps().find { it.name() == mapName }
        if (map == null) {
            call.respond(HttpStatusCode.NotFound, "Map not found")
            return
        }

        if (!map.custom) {
            call.respond(HttpStatusCode.Forbidden, "Cannot delete default maps")
            return
        }

        if (uploadersMap[map.name()]?.accountID != session.accountID) {
            call.respond(HttpStatusCode.Forbidden, "You can only delete maps that you uploaded")
            return
        }

        val mapFile = File(map.file.absolutePath())
        val hash = getMapHash(mapFile)
        val plainName = map.plainName()

        // Remove uploader record
        try {
            uploadersMap.remove(map.name())
            withContext(Dispatchers.IO) {
                synchronized(uploadersMap) {
                    val jsonText = Json.encodeToString(uploadersMap.toMap())
                    uploadersFile.writeText(jsonText)
                }
            }
        } catch (e: Exception) {
            Log.err("Failed to update map uploaders JSON after deletion", e)
        }

        // Remove cache entries and image files
        mapHashCache.remove(mapFile.absolutePath)
        if (hash != null) {
            withContext(Dispatchers.IO) {
                try {
                    webCacheDir.listFiles { _, name -> name.startsWith(hash) }?.forEach { it.delete() }
                } catch (e: Exception) {
                    Log.err("Failed to delete cached map images for hash $hash", e)
                }
            }
        }

        // Remove map from Mindustry and reload
        Core.app.post {
            Vars.maps.removeMap(map)
            Vars.maps.reload()
            Log.info("Map deleted: ${map.name()} by user '${session.username}'")
        }

        // Log the deletion
        try {
            writeLog(
                LogType.Web,
                "User '${session.username}' deleted map '$plainName' (file: '${mapFile.name}')"
            )
        } catch (le: Exception) {
            Log.err("Error writing map delete log", le)
        }

        call.respond(HttpStatusCode.OK, "Map deleted successfully")
    }

    suspend fun handleMapDownload(call: ApplicationCall, mapName: String) {
        val map = allMaps().find { it.name() == mapName }
        if (map == null) {
            call.respond(HttpStatusCode.NotFound, "Map not found")
            return
        }

        val file = File(map.file.absolutePath())
        if (!file.exists()) {
            call.respond(HttpStatusCode.NotFound, "Map file not found")
            return
        }

        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "${map.name()}.msav")
                .toString()
        )
        call.respondFile(file)
    }

    suspend fun handleMapImage(call: ApplicationCall, nameOrHash: String) {
        val widthParameter = call.request.queryParameters["width"]
        val width = if (widthParameter == null) {
            null
        } else {
            widthParameter.toIntOrNull()?.takeIf { it in 1..conf.maxImageWidth }
                ?: return call.respond(HttpStatusCode.BadRequest, "Invalid image width")
        }
        val suffix = width?.let { "_w$it" } ?: ""

        val isHash = nameOrHash.length == 64 && nameOrHash.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        if (isHash) {
            val cacheFile = File(webCacheDir, "${nameOrHash.lowercase()}$suffix.avif")
            if (withContext(Dispatchers.IO) { cacheFile.exists() }) {
                call.respondFile(cacheFile)
                return
            }
        }

        val maps = allMaps()
        val map = if (isHash) {
            maps.find { map ->
                val hash = getMapHash(File(map.file.absolutePath()))
                hash.equals(nameOrHash, ignoreCase = true)
            }
        } else {
            maps.find { it.name() == nameOrHash }
        }

        if (map == null) {
            call.respond(HttpStatusCode.NotFound, "Map not found")
            return
        }

        val msavFile = File(map.file.absolutePath())
        if (!msavFile.exists()) {
            call.respond(HttpStatusCode.NotFound, "Map file not found")
            return
        }

        val msavBytes = withContext(Dispatchers.IO) { msavFile.readBytes() }
        val hash = sha256Hex(msavBytes)
        val cacheFile = File(webCacheDir, "$hash$suffix.avif")

        // Fetch and cache image if missing
        if (!withContext(Dispatchers.IO) { cacheFile.exists() }) {
            try {
                // A render job's own deadline is ten minutes, three attempts deep. Nothing waiting on an
                // HTTP request should be held for that; the queue worker keeps rendering either way and
                // writes the result to the cache, so a later request for the same image picks it up.
                val image = withTimeoutOrNull(MapRenderTuning.REQUEST_WAIT_SECONDS.seconds) {
                    queueFetchMapImage(hash, msavBytes, map.file.name(), map.name(), width)
                }
                if (image == null) {
                    call.respond(HttpStatusCode.BadGateway, "Failed to fetch map image")
                    return
                }
            } catch (e: Exception) {
                Log.err("Failed to fetch/cache map image for '${map.name()}'", e)
                call.respond(HttpStatusCode.BadGateway, "Failed to fetch map image")
                return
            }
        }

        call.respondFile(cacheFile)
    }

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private suspend fun readLimitedBytes(channel: ByteReadChannel, maxSize: Long): ByteArray? {
        if (maxSize < 0) return null

        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val remaining = maxSize - output.size().toLong()
            val requested = minOf(buffer.size.toLong(), remaining + 1).toInt()
            val read = channel.readAvailable(buffer, 0, requested)
            if (read == -1) break

            output.write(buffer, 0, read)
            if (output.size().toLong() > maxSize) return null
        }
        return output.toByteArray()
    }

    private suspend fun warmupMapImageCache() {
        try {
            val maps = allMaps().filter { it.custom }
            if (maps.isEmpty()) {
                Log.debug("Warmup: no custom maps found")
                return
            }
            Log.info("Warmup: checking ${maps.size} custom maps for missing image cache")
            var queued = 0
            for (map in maps) {
                val msavFile = File(map.file.absolutePath())
                if (!msavFile.exists()) {
                    Log.debug("Warmup: map '${map.name()}' msav file missing, skipping")
                    continue
                }
                val msavBytes = withContext(Dispatchers.IO) { msavFile.readBytes() }
                val hash = sha256Hex(msavBytes)
                val cacheFile = File(webCacheDir, "$hash.avif")
                if (!cacheFile.exists()) {
                    Log.info("Warmup: queuing image fetch for map '${map.name()}' (cache missing)")
                    queueFetchMapImage(hash, msavBytes, map.file.name(), map.name())
                    queued++
                }
            }
            Log.info("Warmup: queued $queued missing map image(s) for rendering")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.err("Warmup: failed to pre-generate missing map images", e)
        }
    }

    private suspend fun processFetchQueue() = coroutineScope {
        var submitted = 0
        for (task in fetchChannel) {
            // Taken before the next receive, so waiting tasks and their map bytes stay in the bounded channel
            try {
                fetchSemaphore.acquire()
            } catch (e: CancellationException) {
                finishTask(task)
                throw e
            }
            submitted++
            Log.debug("Fetch queue: submitted task #$submitted for map '${task.mapName}' (width: ${task.width})")
            // invokeOnCompletion, not finally: a job cancelled before it starts never runs its body
            launch(Dispatchers.IO) { render(task) }.invokeOnCompletion {
                finishTask(task)
                fetchSemaphore.release()
            }
        }
    }

    private suspend fun render(task: FetchTask) {
        try {
            Log.debug("Processing map image fetch request for map: ${task.mapName} (file: ${task.fileName}, width: ${task.width})")
            val result = fetchMapImageWithRetry(task.msavBytes, task.fileName, task.mapName, task.width)
            if (result != null) {
                val key = renderKey(task.hash, task.width)
                val cacheFile = File(webCacheDir, "$key.avif")
                val tmp = File(webCacheDir, "$key.avif.tmp")
                tmp.writeBytes(result)
                Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            task.deferred.complete(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.err("Error processing fetch task for map '${task.mapName}'", e)
        }
    }

    /** Answers null to whoever still waits for [task] and lets the same image be asked for again. */
    private fun finishTask(task: FetchTask) {
        activeTasks.remove(renderKey(task.hash, task.width), task.deferred)
        task.deferred.complete(null)
    }

    private fun renderKey(hash: String, width: Int?): String =
        if (width != null && width > 0) "${hash}_w$width" else hash

    /** Null when the image could not be rendered, or the queue is full. */
    internal suspend fun queueFetchMapImage(hash: String, msavBytes: ByteArray, fileName: String, mapName: String, width: Int? = null): ByteArray? {
        val taskKey = renderKey(hash, width)
        val cacheFile = File(webCacheDir, "$taskKey.avif")
        if (cacheFile.exists()) {
            return withContext(Dispatchers.IO) {
                cacheFile.readBytes()
            }
        }

        val deferred = CompletableDeferred<ByteArray?>()
        val running = activeTasks.putIfAbsent(taskKey, deferred)
        if (running != null) return running.await()

        val task = FetchTask(hash, msavBytes, fileName, mapName, width, deferred)
        if (fetchChannel.trySend(task).isFailure) finishTask(task)
        return deferred.await()
    }

    private suspend fun fetchMapImageWithRetry(msavBytes: ByteArray, fileName: String, mapName: String, width: Int? = null): ByteArray? {
        var attempts = 0
        val maxAttempts = MapRenderTuning.MAX_ATTEMPTS
        val retryDelay = MapRenderTuning.RETRY_DELAY_SECONDS.seconds

        while (attempts < maxAttempts) {
            attempts++
            try {
                Log.debug("Requesting a rendered image for map '$mapName' (width: $width, attempt $attempts/$maxAttempts)")
                val result = withContext(Dispatchers.IO) {
                    fetchMapImage(msavBytes, fileName, mapName, width)
                }
                if (result != null) {
                    return result
                }
                Log.warn("Map render request returned null for map '$mapName' (width: $width, attempt $attempts/$maxAttempts)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.err("Exception while rendering map '$mapName' (width: $width): ${e.message} (attempt $attempts/$maxAttempts)")
            }
            if (attempts < maxAttempts) {
                delay(retryDelay)
            }
        }
        return null
    }

    internal suspend fun fetchMapImage(
        msavBytes: ByteArray,
        fileName: String,
        mapName: String,
        width: Int? = null,
        renderServer: String = conf.mapRenderServer
    ): ByteArray? {
        val renderEndpoint = renderServer.trim()
        if (renderEndpoint in directRenderEndpoints) {
            return fetchMapImageDirect(renderEndpoint, msavBytes, fileName)
        }

        val baseUrl = renderEndpoint.trimEnd('/')
        val jobId = when (val submission = submitRenderJob(baseUrl, msavBytes, fileName, mapName, width)) {
            is RenderJobSubmission.Submitted -> submission.jobId
            RenderJobSubmission.Unsupported -> {
                directRenderEndpoints += renderEndpoint
                Log.debug("Map render server does not support the /jobs API; sending '$fileName' directly to '$renderEndpoint'")
                return fetchMapImageDirect(renderEndpoint, msavBytes, fileName)
            }
            RenderJobSubmission.Failed -> return null
        }

        Log.debug("Render job submitted for map '$mapName' (width: $width): jobId=$jobId")

        val pollIntervalMs = MapRenderTuning.JOB_POLL_INTERVAL_MS
        val maxWaitMs = MapRenderTuning.JOB_MAX_WAIT_MS
        val deadline = System.currentTimeMillis() + maxWaitMs

        while (System.currentTimeMillis() < deadline) {
            val status = pollJobStatus(baseUrl, jobId)
            if (status == null) {
                Log.err("Failed to poll job status for map '$mapName' (jobId=$jobId)")
                return null
            }
            when (status) {
                "done" -> {
                    Log.debug("Render job done for map '$mapName' (jobId=$jobId), fetching result")
                    return fetchJobResult(baseUrl, jobId)
                }
                "failed" -> {
                    Log.err("Render job failed for map '$mapName' (jobId=$jobId)")
                    return null
                }
                "queued", "rendering" -> {
                    // delay releases the IO thread; Thread.sleep held one for the whole render.
                    delay(pollIntervalMs)
                }
                else -> {
                    Log.err("Unknown job status '$status' for map '$mapName' (jobId=$jobId)")
                    return null
                }
            }
        }
        Log.err("Render job timed out for map '$mapName' (jobId=$jobId) after ${maxWaitMs / 1000}s")
        return null
    }

    private fun submitRenderJob(baseUrl: String, msavBytes: ByteArray, fileName: String, mapName: String, width: Int? = null): RenderJobSubmission {
        val boundary = "----EssentialBoundary${System.nanoTime()}"
        val url = URI.create(if (width != null && width > 0) "$baseUrl/jobs?width=$width" else "$baseUrl/jobs").toURL()
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = MapRenderTuning.SUBMIT_CONNECT_TIMEOUT_MS
            conn.readTimeout = MapRenderTuning.SUBMIT_READ_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Connection", "close")

            DataOutputStream(conn.outputStream).use { out ->
                writeMsavPart(out, boundary, msavBytes, fileName)
                out.write("--$boundary\r\n".toByteArray())
                out.write("Content-Disposition: form-data; name=\"mapName\"\r\n".toByteArray())
                out.write("Content-Type: text/plain; charset=UTF-8\r\n\r\n".toByteArray())
                out.write(mapName.toByteArray(Charsets.UTF_8))
                out.write("\r\n".toByteArray())
                out.write("--$boundary--\r\n".toByteArray())
                out.flush()
            }

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                val errorBody = try { conn.errorStream?.use { it.readBytes().decodeToString() } } catch (_: Exception) { null }
                if (responseCode == HttpURLConnection.HTTP_NOT_FOUND ||
                    responseCode == HttpURLConnection.HTTP_BAD_METHOD ||
                    responseCode == HttpURLConnection.HTTP_NOT_IMPLEMENTED
                ) {
                    return RenderJobSubmission.Unsupported
                }
                Log.err("Failed to submit render job for map '$mapName' (HTTP $responseCode): $errorBody")
                return RenderJobSubmission.Failed
            }

            val body = conn.inputStream.use { it.readBytes().decodeToString() }
            val jobId = runCatching {
                Json.parseToJsonElement(body).jsonObject["jobId"]?.jsonPrimitive?.content
            }.getOrNull()
            return if (jobId.isNullOrBlank()) {
                RenderJobSubmission.Unsupported
            } else {
                RenderJobSubmission.Submitted(jobId)
            }
        } catch (e: Exception) {
            Log.err("Exception submitting render job for map '$mapName': ${e.message}")
            return RenderJobSubmission.Failed
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchMapImageDirect(baseUrl: String, msavBytes: ByteArray, fileName: String): ByteArray? {
        val boundary = "----EssentialBoundary${System.nanoTime()}"
        val conn = URI.create(baseUrl).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = MapRenderTuning.DIRECT_CONNECT_TIMEOUT_MS
            conn.readTimeout = MapRenderTuning.DIRECT_READ_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setRequestProperty("Connection", "close")

            DataOutputStream(conn.outputStream).use { out ->
                writeMsavPart(out, boundary, msavBytes, fileName)
                out.write("--$boundary--\r\n".toByteArray())
                out.flush()
            }

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                val errorBody = try { conn.errorStream?.use { it.readBytes().decodeToString() } } catch (_: Exception) { null }
                Log.err("Direct map render request failed for '$fileName' (HTTP $responseCode): $errorBody")
                return null
            }
            return conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            Log.err("Exception sending '$fileName' directly to the map render server: ${e.message}")
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun writeMsavPart(
        out: DataOutputStream,
        boundary: String,
        msavBytes: ByteArray,
        fileName: String
    ) {
        out.write("--$boundary\r\n".toByteArray())
        out.write("Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: application/octet-stream\r\n\r\n".toByteArray())
        out.write(msavBytes)
        out.write("\r\n".toByteArray())
    }

    private fun pollJobStatus(baseUrl: String, jobId: String): String? {
        val url = URI.create("$baseUrl/jobs/$jobId").toURL()
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = MapRenderTuning.POLL_CONNECT_TIMEOUT_MS
            conn.readTimeout = MapRenderTuning.POLL_READ_TIMEOUT_MS
            conn.setRequestProperty("Connection", "close")

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                return null
            }
            val body = conn.inputStream.use { it.readBytes().decodeToString() }
            val json = Json.parseToJsonElement(body).jsonObject
            return json["status"]?.jsonPrimitive?.content
        } catch (e: Exception) {
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchJobResult(baseUrl: String, jobId: String): ByteArray? {
        val url = URI.create("$baseUrl/jobs/$jobId/result").toURL()
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = MapRenderTuning.RESULT_CONNECT_TIMEOUT_MS
            conn.readTimeout = MapRenderTuning.RESULT_READ_TIMEOUT_MS
            conn.setRequestProperty("Connection", "close")

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                val errorBody = try { conn.errorStream?.use { it.readBytes().decodeToString() } } catch (_: Exception) { null }
                Log.err("Failed to fetch render result (jobId=$jobId, HTTP $responseCode): $errorBody")
                return null
            }
            return conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            Log.err("Exception fetching render result (jobId=$jobId): ${e.message}")
            return null
        } finally {
            conn.disconnect()
        }
    }

    suspend fun getMaps(): List<MapInfo> {
        val mapsList = mutableListOf<MapInfo>()
        allMaps().filter { it.custom }.forEach { map ->
            val mapName = map.name()
            val ratings = getMapRatings(mapName)
            val upvotes = ratings.count { it.rating >= 3 }
            val downvotes = ratings.count { it.rating < 3 }
            val netVotes = upvotes - downvotes
            val uploader = uploadersMap[mapName]?.name

            val hash = getMapHash(File(map.file.absolutePath()))
            val previewUrl = hash ?: URLEncoder.encode(mapName, "UTF-8")

            mapsList.add(
                MapInfo(
                    name = mapName,
                    author = map.author(),
                    description = map.description(),
                    planet = map.tags.get("planet", "serpulo"),
                    preview = "api/maps/image/$previewUrl",
                    thumbnail = "api/maps/image/$previewUrl?width=480",
                    votes = netVotes,
                    uploader = uploader
                )
            )
        }
        return mapsList
    }
}

fun Route.mapRoutes(controller: MapController) {
    route("/api/maps") {
        authenticate("auth-session") {
            get {
                val maps = controller.getMaps()
                call.respond(maps)
            }

            post("/upload") {
                controller.handleMapUpload(call)
            }

            delete("/{name}") {
                val mapName = call.parameters["name"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
                controller.handleMapDelete(call, mapName)
            }

            get("/download/{name}") {
                val mapName = call.parameters["name"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                controller.handleMapDownload(call, mapName)
            }

            get("/image/{name}") {
                val nameOrHash = call.parameters["name"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                controller.handleMapImage(call, nameOrHash)
            }
        }
    }
}
