package com.jarvis.assistant.audio

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.Locale

/**
 * Local-only, crash-safe meme/dialogue audio playback engine.
 *
 * Two-layer storage architecture (no APK re-signing needed for updates):
 * 1. Primary (MT Manager editable): `context.getExternalFilesDir("memes")`
 *    (fallback to `File(context.filesDir, "memes")` if external storage is unavailable).
 * 2. Fallback (bundled in APK): `assets/memes/` via [android.content.res.AssetManager].
 *
 * Backup support: `_backup` directory inside the external memes folder.
 * Strict local rule: never queries MediaStore, never opens YouTube, never launches external apps.
 */
class MemeAudioManager(context: Context) {

    companion object {
        private const val TAG = "MemeAudioManager"
        private const val MEMES_DIR_NAME = "memes"
        private const val BACKUP_DIR_NAME = "_backup"
        private const val ASSETS_MEMES_PATH = "memes"
        private const val ASSET_CACHE_DIR_NAME = "meme_asset_cache"

        private val SUPPORTED_EXTENSIONS = setOf("mp3", "wav", "ogg", "m4a")

        private val FILLER_WORDS = setOf(
            // English / Hinglish
            "audio", "mp3", "wav", "ogg", "m4a",
            "meme", "dialogue", "sound", "clip",
            "wali", "wala", "play", "karo", "chalao",
            // Hindi (Devanagari)
            "ऑडियो", "मीम", "डायलॉग", "वाली", "वाला", "प्ले", "करो", "चलाओ"
        )

        private val EXTENSION_REGEX = Regex("\\.(mp3|wav|ogg|m4a)$", RegexOption.IGNORE_CASE)
        // Preserve letters (\p{L}), combining marks / Devanagari matras (\p{M}), digits (\p{N}), and spaces.
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{M}\\p{N}\\s]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
    }

    sealed class MemeSource(val displayName: String, val normalizedName: String) {
        class ExternalFile(
            val file: File,
            displayName: String,
            normalizedName: String
        ) : MemeSource(displayName, normalizedName)

        class BundledAsset(
            val assetPath: String,
            val fileName: String,
            displayName: String,
            normalizedName: String
        ) : MemeSource(displayName, normalizedName)
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var mediaPlayer: MediaPlayer? = null
    private var durationStopRunnable: Runnable? = null
    private var activeFollowUpSpeech: String? = null
    private val playlistQueue = ArrayDeque<MemeSource>()

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var isPlaylistMode: Boolean = false
        private set

    @Volatile
    var currentTrackName: String? = null
        private set

    var onPlaybackStarted: ((trackName: String) -> Unit)? = null
    var onPlaybackStopped: ((reason: String, pendingFollowUpSpeech: String?) -> Unit)? = null

    init {
        ensureDirectories()
    }

    // ---------------------------------------------------------------------
    // Two-Layer Storage & Backup Helpers
    // ---------------------------------------------------------------------

    /**
     * Returns the primary user-editable memes directory (accessible via MT Manager without re-signing).
     * Automatically creates the directory if it does not exist.
     */
    fun getExternalMemesDir(): File {
        val baseDir = try {
            appContext.getExternalFilesDir(MEMES_DIR_NAME)
        } catch (e: Exception) {
            Log.w(TAG, "getExternalFilesDir failed, falling back to internal filesDir: ${e.message}")
            null
        } ?: File(appContext.filesDir, MEMES_DIR_NAME)

        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }
        return baseDir
    }

    /**
     * Returns the `_backup` directory inside the external memes folder.
     * Automatically creates the directory if it does not exist.
     */
    fun getBackupMemesDir(): File {
        val backupDir = File(getExternalMemesDir(), BACKUP_DIR_NAME)
        if (!backupDir.exists()) {
            backupDir.mkdirs()
        }
        return backupDir
    }

    /**
     * Copies all supported audio files from the external memes folder into `_backup`.
     * Returns the number of files backed up.
     */
    fun backupExternalMemes(): Int {
        return try {
            val sourceDir = getExternalMemesDir()
            val backupDir = getBackupMemesDir()
            val files = listExternalAudioFiles(sourceDir)
            var copiedCount = 0
            for (file in files) {
                try {
                    val dest = File(backupDir, file.name)
                    file.copyTo(dest, overwrite = true)
                    copiedCount++
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to backup file ${file.name}: ${e.message}")
                }
            }
            Log.i(TAG, "Backed up $copiedCount meme audio file(s) to ${backupDir.absolutePath}")
            copiedCount
        } catch (e: Exception) {
            Log.e(TAG, "backupExternalMemes failed: ${e.message}", e)
            0
        }
    }

    /**
     * Restores all supported audio files from `_backup` into the external memes folder.
     * Returns the number of files restored.
     */
    fun restoreFromBackup(): Int {
        return try {
            val backupDir = getBackupMemesDir()
            val targetDir = getExternalMemesDir()
            val files = listExternalAudioFiles(backupDir)
            var restoredCount = 0
            for (file in files) {
                try {
                    val dest = File(targetDir, file.name)
                    file.copyTo(dest, overwrite = true)
                    restoredCount++
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to restore file ${file.name}: ${e.message}")
                }
            }
            Log.i(TAG, "Restored $restoredCount meme audio file(s) from ${backupDir.absolutePath}")
            restoredCount
        } catch (e: Exception) {
            Log.e(TAG, "restoreFromBackup failed: ${e.message}", e)
            0
        }
    }

    /**
     * Returns `(externalCount, bundledAssetCount)` of supported meme audio files.
     */
    fun getMemeCounts(): Pair<Int, Int> {
        val externalCount = listExternalAudioFiles(getExternalMemesDir()).size
        val assetCount = listAssetSources().size
        return Pair(externalCount, assetCount)
    }

    private fun ensureDirectories() {
        try {
            getExternalMemesDir()
            getBackupMemesDir()
        } catch (e: Exception) {
            Log.w(TAG, "Could not pre-create meme directories: ${e.message}")
        }
    }

    private fun isSupportedAudioFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUPPORTED_EXTENSIONS
    }

    private fun listExternalAudioFiles(dir: File): List<File> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return try {
            dir.listFiles()
                ?.filter { it.isFile && isSupportedAudioFile(it.name) }
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to list files in ${dir.absolutePath}: ${e.message}")
            emptyList()
        }
    }

    private fun listExternalSources(): List<MemeSource.ExternalFile> {
        return listExternalAudioFiles(getExternalMemesDir()).map { file ->
            val display = stripExtension(file.name)
            MemeSource.ExternalFile(
                file = file,
                displayName = display,
                normalizedName = normalizeName(display)
            )
        }
    }

    private fun listAssetSources(): List<MemeSource.BundledAsset> {
        return try {
            val entries = appContext.assets.list(ASSETS_MEMES_PATH) ?: return emptyList()
            entries
                .filter { isSupportedAudioFile(it) }
                .sortedBy { it.lowercase(Locale.ROOT) }
                .map { fileName ->
                    val display = stripExtension(fileName)
                    MemeSource.BundledAsset(
                        assetPath = "$ASSETS_MEMES_PATH/$fileName",
                        fileName = fileName,
                        displayName = display,
                        normalizedName = normalizeName(display)
                    )
                }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to list assets/$ASSETS_MEMES_PATH: ${e.message}")
            emptyList()
        }
    }

    // ---------------------------------------------------------------------
    // Smart Filename Normalization & Matching
    // ---------------------------------------------------------------------

    private fun stripExtension(fileName: String): String {
        return fileName.replace(EXTENSION_REGEX, "").trim()
    }

    /**
     * Normalizes a query or filename:
     * 1. Strips supported audio extensions (.mp3, .wav, .ogg, .m4a).
     * 2. Normalizes Unicode to NFC.
     * 3. Lowercases with [Locale.ROOT].
     * 4. Removes punctuation/underscores while preserving Devanagari letters & matras.
     * 5. Strips Hindi/Hinglish/English filler words.
     */
    fun normalizeName(raw: String): String {
        val withoutExt = stripExtension(raw)
        val nfc = Normalizer.normalize(withoutExt, Normalizer.Form.NFC)
        val cleaned = nfc
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        if (cleaned.isEmpty()) return ""

        val filteredTokens = cleaned
            .split(' ')
            .filter { token -> token.isNotBlank() && token !in FILLER_WORDS }

        return filteredTokens.joinToString(" ").trim()
    }

    /**
     * Resolves a query strictly against local sources.
     * Priority: External MT Manager folder first, then bundled `assets/memes/`.
     */
    private fun findBestMatch(query: String): MemeSource? {
        val normalizedQuery = normalizeName(query)
        val rawFallback = Normalizer.normalize(stripExtension(query), Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        val target = normalizedQuery.ifBlank { rawFallback }
        if (target.isBlank()) return null

        val externalSources = listExternalSources()
        matchInList(target, externalSources)?.let { return it }

        val assetSources = listAssetSources()
        return matchInList(target, assetSources)
    }

    /**
     * Match order:
     * 1. Exact normalized match
     * 2. startsWith
     * 3. contains
     * 4. Token overlap match
     */
    private fun matchInList(normalizedQuery: String, candidates: List<MemeSource>): MemeSource? {
        if (candidates.isEmpty()) return null

        // 1. Exact normalized match
        candidates.firstOrNull {
            val cand = it.normalizedName.ifBlank { it.displayName.lowercase(Locale.ROOT) }
            cand == normalizedQuery
        }?.let { return it }

        // 2. startsWith
        candidates.firstOrNull {
            val cand = it.normalizedName.ifBlank { it.displayName.lowercase(Locale.ROOT) }
            cand.startsWith(normalizedQuery)
        }?.let { return it }

        // 3. contains
        candidates.firstOrNull {
            val cand = it.normalizedName.ifBlank { it.displayName.lowercase(Locale.ROOT) }
            cand.contains(normalizedQuery)
        }?.let { return it }

        // 4. Token overlap match
        val queryTokens = normalizedQuery.split(' ').filter { it.isNotBlank() }.toSet()
        if (queryTokens.isEmpty()) return null

        var bestMatch: MemeSource? = null
        var bestOverlapCount = 0
        var bestScore = 0f

        for (candidate in candidates) {
            val candText = candidate.normalizedName.ifBlank { candidate.displayName.lowercase(Locale.ROOT) }
            val candTokens = candText.split(' ').filter { it.isNotBlank() }.toSet()
            if (candTokens.isEmpty()) continue

            val overlapCount = queryTokens.intersect(candTokens).size
            if (overlapCount == 0) continue

            val unionSize = queryTokens.union(candTokens).size.toFloat()
            val score = overlapCount.toFloat() / unionSize
            if (overlapCount > bestOverlapCount || (overlapCount == bestOverlapCount && score > bestScore)) {
                bestOverlapCount = overlapCount
                bestScore = score
                bestMatch = candidate
            }
        }

        return bestMatch
    }

    // ---------------------------------------------------------------------
    // Playback Modes
    // ---------------------------------------------------------------------

    /**
     * Plays a single matching meme audio clip from local storage.
     *
     * @param query Spoken or text name (no file extension required).
     * @param durationSeconds Optional max playback duration in seconds; stops automatically with `"duration_reached"`.
     * @param pendingFollowUpSpeech Optional follow-up text forwarded to [onPlaybackStopped].
     * @return `true` if a matching track was found and playback started, `false` otherwise.
     */
    fun playMeme(
        query: String,
        durationSeconds: Int? = null,
        pendingFollowUpSpeech: String? = null
    ): Boolean {
        val source = findBestMatch(query)
        if (source == null) {
            Log.w(TAG, "No local meme found for query='$query'")
            return false
        }

        synchronized(lock) {
            stopInternal(reason = "replaced", notifyStopped = false)
            isPlaylistMode = false
            activeFollowUpSpeech = pendingFollowUpSpeech
            playlistQueue.clear()

            val started = startSourceLocked(source)
            if (!started) {
                activeFollowUpSpeech = null
                currentTrackName = null
                isPlaying = false
                return false
            }

            if (durationSeconds != null && durationSeconds > 0) {
                scheduleDurationStopLocked(durationSeconds * 1000L)
            }
            return true
        }
    }

    /**
     * Builds a deduplicated, alphabetically sorted queue combining external MT Manager files
     * and bundled `assets/memes/` files, and plays them sequentially.
     * External files take precedence when names match.
     *
     * @return `true` if at least one track was found and playback started, `false` otherwise.
     */
    fun playAllMemes(): Boolean {
        val combined = buildDeduplicatedPlaylist()
        if (combined.isEmpty()) {
            Log.w(TAG, "playAllMemes: no local meme files found in external folder or assets/memes")
            return false
        }

        synchronized(lock) {
            stopInternal(reason = "replaced", notifyStopped = false)
            isPlaylistMode = true
            activeFollowUpSpeech = null
            playlistQueue.clear()
            for (source in combined) {
                playlistQueue.addLast(source)
            }
            return playNextInQueueLocked()
        }
    }

    /**
     * Immediately stops playback, cancels any active duration timer, clears the playlist queue,
     * releases [MediaPlayer], and invokes [onPlaybackStopped] cleanly.
     */
    fun stop(reason: String = "user_stop") {
        val followUp: String?
        val shouldNotify: Boolean
        synchronized(lock) {
            shouldNotify = isPlaying || mediaPlayer != null || isPlaylistMode || playlistQueue.isNotEmpty() || durationStopRunnable != null
            followUp = stopInternal(reason = reason, notifyStopped = false)
        }
        if (shouldNotify) {
            dispatchStopped(reason, followUp)
        }
    }

    /**
     * Alias for releasing resources when owner service/activity is destroyed.
     */
    fun release() {
        stop(reason = "released")
    }

    private fun buildDeduplicatedPlaylist(): List<MemeSource> {
        val dedupMap = LinkedHashMap<String, MemeSource>()

        // External MT Manager files take precedence
        for (ext in listExternalSources()) {
            val key = ext.normalizedName.ifBlank { ext.displayName.lowercase(Locale.ROOT) }
            dedupMap.putIfAbsent(key, ext)
        }

        // Add bundled assets only if not overridden by an external file
        for (asset in listAssetSources()) {
            val key = asset.normalizedName.ifBlank { asset.displayName.lowercase(Locale.ROOT) }
            dedupMap.putIfAbsent(key, asset)
        }

        return dedupMap.values.sortedBy {
            it.displayName.lowercase(Locale.ROOT)
        }
    }

    private fun playNextInQueueLocked(): Boolean {
        while (playlistQueue.isNotEmpty()) {
            val next = playlistQueue.removeFirst()
            if (startSourceLocked(next)) {
                return true
            }
            Log.w(TAG, "Skipping unreadable track in playlist: ${next.displayName}")
        }
        isPlaylistMode = false
        currentTrackName = null
        isPlaying = false
        return false
    }

    private fun startSourceLocked(source: MemeSource): Boolean {
        releasePlayerLocked()

        val player = MediaPlayer()
        return try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            player.setAudioAttributes(attributes)

            when (source) {
                is MemeSource.ExternalFile -> {
                    player.setDataSource(source.file.absolutePath)
                }
                is MemeSource.BundledAsset -> {
                    setAssetDataSource(player, source)
                }
            }

            player.setOnCompletionListener { completedPlayer ->
                handleTrackCompleted(completedPlayer)
            }

            player.setOnErrorListener { erroredPlayer, what, extra ->
                Log.e(TAG, "MediaPlayer error (what=$what, extra=$extra) for track='${source.displayName}'")
                handleTrackError(erroredPlayer)
                true
            }

            player.prepare()
            player.start()

            mediaPlayer = player
            isPlaying = true
            currentTrackName = source.displayName
            Log.i(TAG, "Playing meme track: '${source.displayName}' (playlistMode=$isPlaylistMode)")
            dispatchStarted(source.displayName)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start meme '${source.displayName}': ${e.message}", e)
            safeReleasePlayer(player)
            false
        }
    }

    private fun setAssetDataSource(player: MediaPlayer, asset: MemeSource.BundledAsset) {
        var afd: AssetFileDescriptor? = null
        try {
            afd = appContext.assets.openFd(asset.assetPath)
            player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
        } catch (e: FileNotFoundException) {
            // If AAPT compressed the asset inside the APK, fall back to a private cache copy.
            Log.w(TAG, "Asset ${asset.assetPath} is compressed; copying to cache for playback")
            val cachedFile = copyAssetToCache(asset)
            player.setDataSource(cachedFile.absolutePath)
        } finally {
            try {
                afd?.close()
            } catch (_: Exception) {}
        }
    }

    private fun copyAssetToCache(asset: MemeSource.BundledAsset): File {
        val cacheDir = File(appContext.cacheDir, ASSET_CACHE_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
        val outFile = File(cacheDir, asset.fileName)
        if (!outFile.exists() || outFile.length() == 0L) {
            appContext.assets.open(asset.assetPath).use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            }
        }
        return outFile
    }

    private fun handleTrackCompleted(completedPlayer: MediaPlayer) {
        var notifyStopReason: String? = null
        var followUp: String? = null

        synchronized(lock) {
            if (mediaPlayer !== completedPlayer) {
                safeReleasePlayer(completedPlayer)
                return
            }

            if (isPlaylistMode && playlistQueue.isNotEmpty()) {
                val startedNext = playNextInQueueLocked()
                if (!startedNext) {
                    followUp = stopInternal(reason = "playlist_completed", notifyStopped = false)
                    notifyStopReason = "playlist_completed"
                }
            } else {
                val reason = if (isPlaylistMode) "playlist_completed" else "completed"
                followUp = stopInternal(reason = reason, notifyStopped = false)
                notifyStopReason = reason
            }
        }

        if (notifyStopReason != null) {
            dispatchStopped(notifyStopReason, followUp)
        }
    }

    private fun handleTrackError(erroredPlayer: MediaPlayer) {
        var notifyStopReason: String? = null
        var followUp: String? = null

        synchronized(lock) {
            if (mediaPlayer !== erroredPlayer) {
                safeReleasePlayer(erroredPlayer)
                return
            }

            if (isPlaylistMode && playlistQueue.isNotEmpty()) {
                val startedNext = playNextInQueueLocked()
                if (!startedNext) {
                    followUp = stopInternal(reason = "error", notifyStopped = false)
                    notifyStopReason = "error"
                }
            } else {
                followUp = stopInternal(reason = "error", notifyStopped = false)
                notifyStopReason = "error"
            }
        }

        if (notifyStopReason != null) {
            dispatchStopped(notifyStopReason, followUp)
        }
    }

    private fun scheduleDurationStopLocked(delayMs: Long) {
        cancelDurationTimerLocked()
        val runnable = Runnable {
            val followUp: String?
            val shouldStop: Boolean
            synchronized(lock) {
                shouldStop = isPlaying || mediaPlayer != null
                followUp = if (shouldStop) {
                    stopInternal(reason = "duration_reached", notifyStopped = false)
                } else {
                    null
                }
            }
            if (shouldStop) {
                dispatchStopped("duration_reached", followUp)
            }
        }
        durationStopRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelDurationTimerLocked() {
        durationStopRunnable?.let { mainHandler.removeCallbacks(it) }
        durationStopRunnable = null
    }

    private fun stopInternal(reason: String, notifyStopped: Boolean): String? {
        cancelDurationTimerLocked()
        playlistQueue.clear()
        releasePlayerLocked()

        val followUp = activeFollowUpSpeech
        activeFollowUpSpeech = null
        isPlaying = false
        isPlaylistMode = false
        currentTrackName = null

        if (notifyStopped) {
            dispatchStopped(reason, followUp)
        }
        return followUp
    }

    private fun releasePlayerLocked() {
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) {
            safeReleasePlayer(player)
        }
    }

    private fun safeReleasePlayer(player: MediaPlayer) {
        try {
            if (player.isPlaying) {
                player.stop()
            }
        } catch (_: IllegalStateException) {
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping MediaPlayer: ${e.message}")
        }

        try {
            player.reset()
        } catch (_: IllegalStateException) {
        } catch (e: Exception) {
            Log.w(TAG, "Error resetting MediaPlayer: ${e.message}")
        }

        try {
            player.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing MediaPlayer: ${e.message}")
        }
    }

    private fun dispatchStarted(trackName: String) {
        val callback = onPlaybackStarted ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(trackName)
        } else {
            mainHandler.post { callback(trackName) }
        }
    }

    private fun dispatchStopped(reason: String, pendingFollowUpSpeech: String?) {
        val callback = onPlaybackStopped ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(reason, pendingFollowUpSpeech)
        } else {
            mainHandler.post { callback(reason, pendingFollowUpSpeech) }
        }
    }
}
