package com.example.inappbrowser.browser

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.CookieManager
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Extracts audio from any playing video or audio stream using FFmpeg (MPEG/LAME).
 * Supports single files, HLS/DASH playlists (.m3u8/.mpd), byte-range chunks (&range=...),
 * and split media segments (.ts, .m4s, .aac, .mp4, etc.), joining them into a single
 * highest-quality MP3 (320 kbps) in the Downloads folder.
 */
object AudioExtractor {

    private const val TAG = "AudioExtractor"

    sealed class Result {
        data class Success(val fileName: String) : Result()
        data class Error(val message: String) : Result()
    }

    private data class DownloadedPiece(
        val file: File,
        val contentType: String,
        val rangeStart: Long?
    )

    suspend fun extractFromLocalFileToMp3Downloads(
        context: Context,
        inputFile: File,
        title: String
    ): Result = withContext(Dispatchers.IO) {
        if (!inputFile.exists() || inputFile.length() == 0L) {
            return@withContext Result.Error("Captured audio stream is empty")
        }
        val safeBaseName = sanitizeFileName(title).ifBlank {
            "audio_${System.currentTimeMillis()}"
        }
        val fileName = "$safeBaseName.mp3"
        val workDir = File(context.cacheDir, "extract_local_${System.currentTimeMillis()}").apply { mkdirs() }
        val tempOutput = File(workDir, "output.mp3")

        try {
            // Copy snapshot of the captured MSE stream so playback can keep appending safely
            val snapshotFile = File(workDir, "snapshot.${inputFile.extension.ifBlank { "m4a" }}")
            inputFile.copyTo(snapshotFile, overwrite = true)

            val err = extractFromSingleInput(snapshotFile.absolutePath, tempOutput, null)
            if (err != null) {
                return@withContext Result.Error(err)
            }
            val savedName = saveToDownloads(context, tempOutput, fileName)
            Result.Success(savedName)
        } catch (e: Exception) {
            Log.e(TAG, "Local MSE extraction exception", e)
            Result.Error(e.message ?: "Audio extraction failed")
        } finally {
            workDir.deleteRecursively()
        }
    }

    suspend fun extractHighestQualityMp3ToDownloads(
        context: Context,
        mediaInfo: ActiveMediaInfo,
        userAgent: String
    ): Result = withContext(Dispatchers.IO) {
        val rawUrl = mediaInfo.mediaUrl.trim()
        val allSegments = mediaInfo.segmentUrls
            .map { it.trim() }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()

        // Group segments by stream identity (strip range/sq/rn/rbuf) so we never mix
        // chunks from different bitrates, tracks, or preview videos.
        val grouped = allSegments.groupBy { stripByteRangeParams(it) }
        val segments = grouped.values.maxByOrNull { it.size }.orEmpty()

        Log.i(TAG, "Extract start: rawUrl=$rawUrl, totalSegs=${allSegments.size}, selectedGroupSize=${segments.size}")
        segments.take(3).forEachIndexed { idx, s -> Log.i(TAG, "  seg[$idx]=$s") }

        val isPlaylist = isPlaylistUrl(rawUrl)
        val hasDirectUrl = rawUrl.startsWith("http://", ignoreCase = true) ||
            rawUrl.startsWith("https://", ignoreCase = true)

        if (!hasDirectUrl && segments.isEmpty()) {
            return@withContext Result.Error("Unable to access direct stream URL for this media")
        }

        val safeBaseName = sanitizeFileName(mediaInfo.title).ifBlank {
            "audio_${System.currentTimeMillis()}"
        }
        val fileName = "$safeBaseName.mp3"
        val workDir = File(context.cacheDir, "extract_${System.currentTimeMillis()}").apply { mkdirs() }
        val tempOutput = File(workDir, "output.mp3")

        try {
            val cookies = CookieManager.getInstance().getCookie(mediaInfo.pageUrl).orEmpty()

            // If we have a byte-range URL (e.g., YouTube videoplayback?range=...), first try
            // downloading the complete stream by stripping range/rn/rbuf query params.
            val rangeSampleUrl = segments.firstOrNull { hasByteRangeParam(it) }
                ?: rawUrl.takeIf { hasByteRangeParam(it) }

            var errorMsg: String? = null
            var succeeded = false

            if (!isPlaylist && rangeSampleUrl != null) {
                val fullStreamUrl = stripByteRangeParams(rangeSampleUrl)
                val fullExt = guessExtension(fullStreamUrl, null)
                val fullFile = File(workDir, "full_stream$fullExt")
                val downloaded = downloadPiece(
                    urlStr = fullStreamUrl,
                    dest = fullFile,
                    userAgent = userAgent,
                    referer = mediaInfo.pageUrl,
                    cookies = cookies,
                    rangeStart = null
                )
                if (downloaded != null && downloaded.file.length() > 1024L) {
                    val err = extractFromSingleInput(downloaded.file.absolutePath, tempOutput, null)
                    if (err == null && tempOutput.exists() && tempOutput.length() > 0L) {
                        succeeded = true
                    }
                }
            }

            if (!succeeded) {
                errorMsg = if (!isPlaylist && segments.size > 1) {
                    extractFromSplitSegments(
                        workDir = workDir,
                        segmentUrls = segments,
                        outputFile = tempOutput,
                        userAgent = userAgent,
                        referer = mediaInfo.pageUrl,
                        cookies = cookies
                    )
                } else {
                    val targetUrl = if (hasDirectUrl) rawUrl else segments.first()
                    val headers = buildHeadersString(userAgent, mediaInfo.pageUrl, cookies)
                    extractFromSingleInput(targetUrl, tempOutput, headers)
                }
            }

            if (!succeeded && errorMsg != null) {
                return@withContext Result.Error(errorMsg)
            }

            if (!tempOutput.exists() || tempOutput.length() == 0L) {
                return@withContext Result.Error("FFmpeg produced an empty audio file")
            }

            val savedName = saveToDownloads(context, tempOutput, fileName)
            Result.Success(savedName)
        } catch (e: Exception) {
            Log.e(TAG, "Extraction exception", e)
            Result.Error(e.message ?: "Audio extraction failed")
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun extractFromSingleInput(
        input: String,
        outputFile: File,
        headers: String?
    ): String? {
        val escapedIn = input.replace("\"", "\\\"")
        val escapedOut = outputFile.absolutePath.replace("\"", "\\\"")

        val command = buildString {
            append("-y ")
            if (!headers.isNullOrBlank() &&
                (input.startsWith("http://", ignoreCase = true) ||
                    input.startsWith("https://", ignoreCase = true))
            ) {
                append("-headers \"").append(headers.replace("\"", "\\\"")).append("\" ")
            }
            append("-i \"").append(escapedIn).append("\" ")
            append("-vn -acodec libmp3lame -b:a 320k -f mp3 ")
            append("\"").append(escapedOut).append("\"")
        }

        val session = FFmpegKit.execute(command)
        return if (ReturnCode.isSuccess(session.returnCode) && outputFile.exists() && outputFile.length() > 0L) {
            null
        } else {
            Log.e(TAG, "FFmpeg single input failed: ${session.allLogsAsString}")
            "FFmpeg failed (code ${session.returnCode})"
        }
    }

    private fun extractFromSplitSegments(
        workDir: File,
        segmentUrls: List<String>,
        outputFile: File,
        userAgent: String,
        referer: String,
        cookies: String
    ): String? {
        val downloaded = mutableListOf<DownloadedPiece>()
        segmentUrls.forEachIndexed { index, segUrl ->
            val rangeStart = parseRangeStart(segUrl)
            val ext = guessExtension(segUrl, null)
            val segFile = File(workDir, "seg_${index.toString().padStart(4, '0')}$ext")
            val piece = downloadPiece(
                urlStr = segUrl,
                dest = segFile,
                userAgent = userAgent,
                referer = referer,
                cookies = cookies,
                rangeStart = rangeStart
            )
            if (piece != null && piece.file.length() > 0L) {
                downloaded.add(piece)
            }
        }

        if (downloaded.isEmpty()) {
            return "Failed to download media segments"
        }

        // Sort by byte range if chunks carry &range=start-end
        val sorted = if (downloaded.any { it.rangeStart != null }) {
            downloaded.sortedBy { it.rangeStart ?: Long.MAX_VALUE }
        } else {
            downloaded
        }

        if (sorted.size == 1) {
            return extractFromSingleInput(sorted.first().file.absolutePath, outputFile, null)
        }

        // Strategy A: If byte-range chunks or fMP4/WebM fragments, binary-append into one file
        if (sorted.any { it.rangeStart != null } || sorted.all { it.file.extension in listOf("m4s", "m4f", "ts") }) {
            val firstPiece = sorted.first()
            val mergedExt = guessExtension(segmentUrls.first(), firstPiece.contentType)
            val mergedFile = File(workDir, "merged_stream$mergedExt")
            FileOutputStream(mergedFile).use { out ->
                sorted.forEach { piece ->
                    FileInputStream(piece.file).use { input ->
                        input.copyTo(out)
                    }
                }
            }
            val mergedErr = extractFromSingleInput(mergedFile.absolutePath, outputFile, null)
            if (mergedErr == null) {
                return null
            }
            outputFile.delete()
            mergedFile.delete()
        }

        // Strategy B: FFmpeg concat demuxer
        val listFile = File(workDir, "concat_list.txt")
        listFile.writeText(
            sorted.joinToString("\n") { piece ->
                val escapedPath = piece.file.absolutePath.replace("'", "'\\''")
                "file '$escapedPath'"
            }
        )

        val demuxerCmd = "-y -f concat -safe 0 -i \"${listFile.absolutePath.replace("\"", "\\\"")}\" " +
            "-vn -acodec libmp3lame -b:a 320k -f mp3 \"${outputFile.absolutePath.replace("\"", "\\\"")}\""

        val demuxerSession = FFmpegKit.execute(demuxerCmd)
        if (ReturnCode.isSuccess(demuxerSession.returnCode) && outputFile.exists() && outputFile.length() > 0L) {
            return null
        }
        Log.e(TAG, "Concat demuxer failed: ${demuxerSession.allLogsAsString}")

        // Strategy C: FFmpeg concat audio filter (cap inputs to avoid huge command lines)
        outputFile.delete()
        val filterPieces = sorted.take(32)
        val filterInputs = filterPieces.joinToString(" ") { "-i \"${it.file.absolutePath.replace("\"", "\\\"")}\"" }
        val streamLabels = filterPieces.indices.joinToString("") { "[$it:a]" }
        val filterCmd = "-y $filterInputs -filter_complex \"${streamLabels}concat=n=${filterPieces.size}:v=0:a=1[outa]\" " +
            "-map \"[outa]\" -acodec libmp3lame -b:a 320k -f mp3 \"${outputFile.absolutePath.replace("\"", "\\\"")}\""

        val filterSession = FFmpegKit.execute(filterCmd)
        if (ReturnCode.isSuccess(filterSession.returnCode) && outputFile.exists() && outputFile.length() > 0L) {
            return null
        }
        Log.e(TAG, "Concat filter failed: ${filterSession.allLogsAsString}")

        // Strategy D: Binary-join all pieces as a last resort and decode with FFmpeg
        outputFile.delete()
        val fallbackExt = guessExtension(segmentUrls.first(), sorted.first().contentType)
        val fallbackMerged = File(workDir, "fallback_merged$fallbackExt")
        FileOutputStream(fallbackMerged).use { out ->
            sorted.forEach { piece ->
                FileInputStream(piece.file).use { input ->
                    input.copyTo(out)
                }
            }
        }
        val fallbackErr = extractFromSingleInput(fallbackMerged.absolutePath, outputFile, null)
        if (fallbackErr == null) {
            return null
        }

        return "FFmpeg failed to join segments (code ${filterSession.returnCode})"
    }

    private fun downloadPiece(
        urlStr: String,
        dest: File,
        userAgent: String,
        referer: String,
        cookies: String,
        rangeStart: Long?
    ): DownloadedPiece? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                if (cookies.isNotBlank()) setRequestProperty("Cookie", cookies)
            }
            if (connection.responseCode !in 200..299) {
                Log.w(TAG, "Segment HTTP ${connection.responseCode} for $urlStr")
                return null
            }
            val contentType = connection.contentType.orEmpty().lowercase()
            if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
                Log.w(TAG, "Skipping non-media response ($contentType) for $urlStr")
                return null
            }

            val properExt = guessExtension(urlStr, contentType)
            val finalDest = if (dest.extension.isEmpty() || dest.name.endsWith(".part")) {
                File(dest.parentFile, "${dest.nameWithoutExtension}$properExt")
            } else {
                dest
            }

            connection.inputStream.use { input ->
                finalDest.outputStream().use { out ->
                    input.copyTo(out)
                }
            }
            val headHex = finalDest.inputStream().use { ins ->
                val buf = ByteArray(16)
                val n = ins.read(buf)
                if (n > 0) buf.take(n).joinToString(" ") { "%02x".format(it) } else "empty"
            }
            Log.i(TAG, "Downloaded ${finalDest.name} (${finalDest.length()} bytes, ct=$contentType, head=$headHex)")
            DownloadedPiece(finalDest, contentType, rangeStart)
        } catch (e: Exception) {
            Log.w(TAG, "Download error for $urlStr: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun hasByteRangeParam(url: String): Boolean {
        return url.contains("range=", ignoreCase = true)
    }

    private fun parseRangeStart(url: String): Long? {
        return try {
            val range = Uri.parse(url).getQueryParameter("range") ?: return null
            range.substringBefore('-').toLongOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun stripByteRangeParams(url: String): String {
        return try {
            val uri = Uri.parse(url)
            val builder = uri.buildUpon().clearQuery()
            for (name in uri.queryParameterNames) {
                if (name.equals("range", ignoreCase = true) ||
                    name.equals("rn", ignoreCase = true) ||
                    name.equals("rbuf", ignoreCase = true) ||
                    name.equals("sq", ignoreCase = true)
                ) {
                    continue
                }
                uri.getQueryParameters(name).forEach { value ->
                    builder.appendQueryParameter(name, value)
                }
            }
            builder.build().toString()
        } catch (_: Exception) {
            url
        }
    }

    private fun buildHeadersString(userAgent: String, referer: String, cookies: String): String {
        return buildString {
            append("User-Agent: ").append(userAgent).append("\r\n")
            if (referer.isNotBlank()) {
                append("Referer: ").append(referer).append("\r\n")
            }
            if (cookies.isNotBlank()) {
                append("Cookie: ").append(cookies).append("\r\n")
            }
        }
    }

    private fun isPlaylistUrl(url: String): Boolean {
        val path = url.lowercase().substringBefore('?')
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    private fun guessExtension(url: String, contentType: String?): String {
        val lowerCt = contentType.orEmpty().lowercase()
        when {
            lowerCt.contains("audio/mp4") -> return ".m4a"
            lowerCt.contains("video/mp4") -> return ".mp4"
            lowerCt.contains("webm") -> return ".webm"
            lowerCt.contains("mp2t") -> return ".ts"
            lowerCt.contains("audio/mpeg") -> return ".mp3"
            lowerCt.contains("audio/aac") -> return ".aac"
            lowerCt.contains("ogg") -> return ".ogg"
        }
        val lowerUrl = url.lowercase()
        val path = lowerUrl.substringBefore('?')
        return when {
            path.endsWith(".ts") -> ".ts"
            path.endsWith(".m4s") -> ".m4s"
            path.endsWith(".m4f") -> ".m4f"
            path.endsWith(".m4a") -> ".m4a"
            path.endsWith(".mp4") -> ".mp4"
            path.endsWith(".aac") -> ".aac"
            path.endsWith(".mp3") -> ".mp3"
            path.endsWith(".webm") -> ".webm"
            path.endsWith(".ogg") -> ".ogg"
            path.endsWith(".opus") -> ".opus"
            lowerUrl.contains("mime=audio%2fmp4") || lowerUrl.contains("mime=audio/mp4") -> ".m4a"
            lowerUrl.contains("mime=video%2fmp4") || lowerUrl.contains("mime=video/mp4") -> ".mp4"
            lowerUrl.contains("webm") -> ".webm"
            else -> ".mp4"
        }
    }

    private fun saveToDownloads(context: Context, sourceFile: File, desiredName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, desiredName)
                put(MediaStore.Downloads.MIME_TYPE, "audio/mpeg")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create Downloads entry")

            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out)
                }
            } ?: throw IllegalStateException("Failed to open Downloads output stream")

            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            return desiredName
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            var target = File(downloadsDir, desiredName)
            if (target.exists()) {
                val base = desiredName.removeSuffix(".mp3")
                target = File(downloadsDir, "${base}_${System.currentTimeMillis()}.mp3")
            }
            FileInputStream(sourceFile).use { input ->
                target.outputStream().use { out ->
                    input.copyTo(out)
                }
            }
            return target.name
        }
    }

    private fun sanitizeFileName(raw: String): String {
        return raw
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), " ")
            .trim()
            .take(80)
            .trim()
    }
}
