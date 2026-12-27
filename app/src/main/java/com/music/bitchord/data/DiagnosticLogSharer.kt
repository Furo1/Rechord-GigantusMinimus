package com.music.bitchord.data

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.music.bitchord.BuildConfig
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.diagnostics.PlaybackTimeline
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal enum class DiagnosticOutputOption(val wireLabel: String) {
    HEADPHONE_JACK("Headphone Jack"),
    USB_DAC("USB DAC"),
    BLUETOOTH("Bluetooth"),
    PHONE_SPEAKER("Phone Speaker"),
    OTHER("Others"),
}

internal enum class DiagnosticCategory(val wireLabel: String, val wireKey: String) {
    PLAYBACK_AUDIO("Playback / Audio", "playback_audio"),
    USB_DAC("USB DAC", "usb_dac"),
    STREAMING_SOURCES("Streaming / Sources", "streaming_sources"),
    DOWNLOADS_LOCAL("Downloads / Local", "downloads_local"),
    CRASH_UI("Crash / UI", "crash_ui"),
    OTHER("Other", "other"),
}

internal data class DiagnosticUserReport(
    val phoneModel: String,
    val androidVersion: String,
    val outputUsed: DiagnosticOutputOption,
    val otherOutput: String = "",
    val category: DiagnosticCategory = DiagnosticCategory.OTHER,
    val description: String = "",
    val reporter: String = "",
)

@Immutable
internal data class DiagnosticAttachment(
    val id: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val stagedPath: String,
)

internal sealed interface DiagnosticAttachmentStageResult {
    data class Added(val attachment: DiagnosticAttachment) : DiagnosticAttachmentStageResult
    data object TooMany : DiagnosticAttachmentStageResult
    data object TooLarge : DiagnosticAttachmentStageResult
    data object Unsupported : DiagnosticAttachmentStageResult
}

internal sealed interface DiagnosticSubmitResult {
    data class Success(val referenceId: String) : DiagnosticSubmitResult

    enum class FailureKind {
        OFFLINE,
        RATE_LIMITED,
        TOO_LARGE,
        UNAVAILABLE,
        INVALID_REQUEST,
        SERVER_ERROR,
    }

    data class Failure(val kind: FailureKind, val httpStatus: Int? = null) : DiagnosticSubmitResult
}

internal sealed interface DiagnosticSubmitUiState {
    data object Idle : DiagnosticSubmitUiState
    data object Sending : DiagnosticSubmitUiState
    data class Sent(val referenceId: String) : DiagnosticSubmitUiState
    data class Failed(val kind: DiagnosticSubmitResult.FailureKind) : DiagnosticSubmitUiState
}

/**
 * Single owner for staging diagnostic .txt files for Android's Share sheet and submitting
 * structured diagnostic reports to the configured relay worker.
 */
internal object DiagnosticLogSharer {
    private const val SHARED_DIAGNOSTICS_SUBDIR = "shared/diagnostics"
    private const val STAGED_ATTACHMENTS_SUBDIR = "shared/diagnostics/attachments"
    private const val STAGED_SHARE_TTL_MS = 10 * 60 * 1000L
    private const val MAX_STAGED_SHARE_FILES = 5
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MEDIA_CONNECT_TIMEOUT_MS = 15_000
    private const val MEDIA_READ_TIMEOUT_MS = 35_000
    private const val MAX_RESPONSE_BYTES = 8 * 1024

    internal const val MAX_PHONE_MODEL_CHARS = 120
    internal const val MAX_ANDROID_VERSION_CHARS = 80
    internal const val MAX_OTHER_OUTPUT_CHARS = 120
    internal const val MAX_REPORTER_CHARS = 80
    internal const val MAX_DESCRIPTION_CHARS = 1_000
    internal const val MAX_REPORT_UTF8_BYTES = 245_000
    internal const val MAX_ATTACHMENTS = 3
    internal const val MAX_TOTAL_ATTACHMENT_BYTES = 7_864_320L // 7.5 MiB (leaves headroom for log + multipart under Discord 10 MB cap)
    private const val MAX_IMAGE_DIMENSION_PX = 1_920
    private const val MAX_SINGLE_IMAGE_BYTES = 1_500_000L
    private val ALLOWED_VIDEO_MIMES = setOf("video/mp4", "video/webm")
    internal val ALLOWED_ATTACHMENT_MIMES = setOf(
        "image/jpeg",
        "image/png",
        "image/webp",
        "video/mp4",
        "video/webm",
    )

    private val submitMutex = Mutex()
    private val submitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _submitUiState = MutableStateFlow<DiagnosticSubmitUiState>(DiagnosticSubmitUiState.Idle)
    val submitUiState: StateFlow<DiagnosticSubmitUiState> = _submitUiState.asStateFlow()

    private val fileStampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
        .withZone(ZoneOffset.UTC)
    private val json = Json { ignoreUnknownKeys = true }

    fun startSubmission(
        context: Context,
        userReport: DiagnosticUserReport,
        attachments: List<DiagnosticAttachment> = emptyList(),
        baseUrl: String = BuildConfig.DIAGNOSTICS_API_URL,
    ) {
        if (_submitUiState.value is DiagnosticSubmitUiState.Sending) return
        if (!isReadyToSend(userReport)) return
        val appContext = context.applicationContext
        val snapshotAttachments = attachments.toList()
        _submitUiState.value = DiagnosticSubmitUiState.Sending
        submitScope.launch {
            val result = submitDiagnosticReport(
                context = appContext,
                userReport = userReport,
                attachments = snapshotAttachments,
                baseUrl = baseUrl,
            )
            _submitUiState.value = when (result) {
                is DiagnosticSubmitResult.Success -> DiagnosticSubmitUiState.Sent(result.referenceId)
                is DiagnosticSubmitResult.Failure -> DiagnosticSubmitUiState.Failed(result.kind)
            }
        }
    }

    fun formatAttachmentSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe == 0L -> "0 KB"
            safe < 1024L * 1024L -> "${((safe + 512L) / 1024L).coerceAtLeast(1L)} KB"
            else -> String.format(Locale.US, "%.1f MB", safe.toDouble() / (1024.0 * 1024.0))
        }
    }

    suspend fun stageAttachment(
        context: Context,
        uri: Uri,
        existing: List<DiagnosticAttachment>,
    ): DiagnosticAttachmentStageResult {
        if (existing.size >= MAX_ATTACHMENTS) return DiagnosticAttachmentStageResult.TooMany
        val remainingBytes = MAX_TOTAL_ATTACHMENT_BYTES - existing.sumOf { it.sizeBytes }
        if (remainingBytes <= 0L) return DiagnosticAttachmentStageResult.TooLarge
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            val resolver = appContext.contentResolver
            val rawName = queryDisplayName(resolver, uri)
            val rawMime = runCatching { resolver.getType(uri) }.getOrNull()
            val mimeType = resolveAttachmentMime(rawMime, rawName)
                ?: return@withContext DiagnosticAttachmentStageResult.Unsupported
            val dir = File(appContext.cacheDir, STAGED_ATTACHMENTS_SUBDIR).apply { mkdirs() }
            if (mimeType.startsWith("image/")) {
                stageCompressedImage(resolver, uri, rawName, dir, remainingBytes)
            } else if (mimeType in ALLOWED_VIDEO_MIMES) {
                stageBoundedVideo(resolver, uri, mimeType, rawName, dir, remainingBytes)
            } else {
                DiagnosticAttachmentStageResult.Unsupported
            }
        }
    }

    fun deleteStagedAttachment(attachment: DiagnosticAttachment) {
        runCatching { File(attachment.stagedPath).delete() }
    }

    fun deleteStagedAttachments(attachments: List<DiagnosticAttachment>) {
        attachments.forEach(::deleteStagedAttachment)
    }

    internal fun resolveAttachmentMime(rawMime: String?, displayName: String?): String? {
        val normalized = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalized.startsWith("image/")) return normalized
        if (normalized in ALLOWED_VIDEO_MIMES) return normalized
        val ext = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            else -> null
        }
    }

    private fun queryDisplayName(resolver: android.content.ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()

    private fun queryReportedSize(resolver: android.content.ContentResolver, uri: Uri): Long? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()

    private fun stageCompressedImage(
        resolver: android.content.ContentResolver,
        uri: Uri,
        rawName: String?,
        dir: File,
        remainingBytes: Long,
    ): DiagnosticAttachmentStageResult {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }.onFailure { return DiagnosticAttachmentStageResult.Unsupported }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return DiagnosticAttachmentStageResult.Unsupported
        }
        var sample = 1
        while (
            (bounds.outWidth / sample) > MAX_IMAGE_DIMENSION_PX * 2 ||
            (bounds.outHeight / sample) > MAX_IMAGE_DIMENSION_PX * 2
        ) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        }.getOrNull() ?: return DiagnosticAttachmentStageResult.Unsupported

        var scaled: Bitmap = decoded
        return try {
            val maxDim = maxOf(decoded.width, decoded.height)
            if (maxDim > MAX_IMAGE_DIMENSION_PX) {
                val ratio = MAX_IMAGE_DIMENSION_PX.toFloat() / maxDim.toFloat()
                val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            }
            val byteLimit = minOf(MAX_SINGLE_IMAGE_BYTES, remainingBytes)
            val id = UUID.randomUUID().toString().take(8)
            val staged = File(dir, "att_$id.jpg")
            var finalSize = -1L
            for (quality in intArrayOf(82, 68, 52)) {
                staged.outputStream().use { out ->
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                        runCatching { staged.delete() }
                        return DiagnosticAttachmentStageResult.Unsupported
                    }
                }
                val size = staged.length()
                if (size in 1..byteLimit) {
                    finalSize = size
                    break
                }
            }
            if (finalSize <= 0L) {
                runCatching { staged.delete() }
                return DiagnosticAttachmentStageResult.TooLarge
            }
            val cleanStem = cleanSingleLine(
                rawName?.substringBeforeLast('.')?.ifBlank { null } ?: "screenshot-$id",
                48,
            ).ifEmpty { "screenshot-$id" }
            DiagnosticAttachmentStageResult.Added(
                DiagnosticAttachment(
                    id = id,
                    displayName = "$cleanStem.jpg",
                    mimeType = "image/jpeg",
                    sizeBytes = finalSize,
                    stagedPath = staged.absolutePath,
                ),
            )
        } catch (_: Throwable) {
            DiagnosticAttachmentStageResult.Unsupported
        } finally {
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
    }

    private fun stageBoundedVideo(
        resolver: android.content.ContentResolver,
        uri: Uri,
        mimeType: String,
        rawName: String?,
        dir: File,
        remainingBytes: Long,
    ): DiagnosticAttachmentStageResult {
        val reportedSize = queryReportedSize(resolver, uri)
        if (reportedSize != null && reportedSize > remainingBytes) {
            return DiagnosticAttachmentStageResult.TooLarge
        }
        val id = UUID.randomUUID().toString().take(8)
        val ext = if (mimeType == "video/webm") "webm" else "mp4"
        val staged = File(dir, "att_$id.$ext")
        val copyResult = runCatching {
            val input = resolver.openInputStream(uri) ?: return@runCatching -2L
            input.use { stream ->
                staged.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > remainingBytes) {
                            return@runCatching -1L
                        }
                        out.write(buf, 0, n)
                    }
                    total
                }
            }
        }.getOrDefault(-2L)

        if (copyResult == -1L) {
            runCatching { staged.delete() }
            return DiagnosticAttachmentStageResult.TooLarge
        }
        if (copyResult <= 0L) {
            runCatching { staged.delete() }
            return DiagnosticAttachmentStageResult.Unsupported
        }
        val cleanStem = cleanSingleLine(
            rawName?.substringBeforeLast('.')?.ifBlank { null } ?: "clip-$id",
            48,
        ).ifEmpty { "clip-$id" }
        return DiagnosticAttachmentStageResult.Added(
            DiagnosticAttachment(
                id = id,
                displayName = "$cleanStem.$ext",
                mimeType = mimeType,
                sizeBytes = copyResult,
                stagedPath = staged.absolutePath,
            ),
        )
    }

    fun clearSubmitError() {
        if (_submitUiState.value is DiagnosticSubmitUiState.Failed) {
            _submitUiState.value = DiagnosticSubmitUiState.Idle
        }
    }

    fun resetSubmitState() {
        if (_submitUiState.value !is DiagnosticSubmitUiState.Sending) {
            _submitUiState.value = DiagnosticSubmitUiState.Idle
        }
    }

    fun canSubmitToDeveloper(rawBaseUrl: String = BuildConfig.DIAGNOSTICS_API_URL): Boolean =
        httpsBaseUrl(rawBaseUrl) != null

    fun defaultPhoneModel(): String = formatPhoneModel(Build.MANUFACTURER, Build.MODEL)

    fun defaultAndroidVersion(): String = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"

    internal fun formatPhoneModel(manufacturer: String?, model: String?): String {
        val mfr = cleanSingleLine(manufacturer.orEmpty(), MAX_PHONE_MODEL_CHARS)
        val mdl = cleanSingleLine(model.orEmpty(), MAX_PHONE_MODEL_CHARS)
        val combined = when {
            mfr.isEmpty() -> mdl
            mdl.isEmpty() -> mfr
            mdl.startsWith(mfr, ignoreCase = true) -> mdl
            else -> "$mfr $mdl"
        }
        return combined.take(MAX_PHONE_MODEL_CHARS)
    }

    fun detectActiveOutput(context: Context): Pair<DiagnosticOutputOption, String> {
        val kind = runCatching {
            val manager = context.getSystemService(AudioManager::class.java) ?: return@runCatching null
            AudioRouting.outputs(manager).firstOrNull { it.isActive }?.kind
        }.getOrNull()
        return when (kind) {
            AudioRouting.Kind.WIRED -> DiagnosticOutputOption.HEADPHONE_JACK to ""
            AudioRouting.Kind.USB -> DiagnosticOutputOption.USB_DAC to ""
            AudioRouting.Kind.BLUETOOTH -> DiagnosticOutputOption.BLUETOOTH to ""
            AudioRouting.Kind.PHONE -> DiagnosticOutputOption.PHONE_SPEAKER to ""
            AudioRouting.Kind.HDMI -> DiagnosticOutputOption.OTHER to "HDMI"
            AudioRouting.Kind.OTHER -> DiagnosticOutputOption.OTHER to ""
            null -> DiagnosticOutputOption.PHONE_SPEAKER to ""
        }
    }

    fun resolvedOutputLabel(option: DiagnosticOutputOption, otherOutput: String): String {
        if (option != DiagnosticOutputOption.OTHER) return option.wireLabel
        val detail = cleanSingleLine(otherOutput, MAX_OTHER_OUTPUT_CHARS)
        return if (detail.isNotEmpty()) "Others: $detail" else option.wireLabel
    }

    fun isReadyToSend(userReport: DiagnosticUserReport): Boolean {
        if (userReport.description.trim().isEmpty()) return false
        if (userReport.outputUsed == DiagnosticOutputOption.OTHER && userReport.otherOutput.trim().isEmpty()) {
            return false
        }
        return true
    }

    fun formatUserReportHeader(userReport: DiagnosticUserReport): String {
        val reporter = redactSensitive(cleanSingleLine(userReport.reporter, MAX_REPORTER_CHARS))
            .ifEmpty { "Anonymous" }
        val phoneModel = redactSensitive(cleanSingleLine(userReport.phoneModel, MAX_PHONE_MODEL_CHARS))
            .ifEmpty { "Not specified" }
        val androidVersion = redactSensitive(cleanSingleLine(userReport.androidVersion, MAX_ANDROID_VERSION_CHARS))
            .ifEmpty { "Not specified" }
        val output = redactSensitive(resolvedOutputLabel(userReport.outputUsed, userReport.otherOutput))
        val description = redactSensitive(cleanMultiLine(userReport.description, MAX_DESCRIPTION_CHARS))
            .ifEmpty { "(none)" }
            .lines()
            .joinToString("\n") { "  $it" }
        return buildString {
            appendLine("=== User Report ===")
            appendLine("Reporter: $reporter")
            appendLine("Category: ${userReport.category.wireLabel}")
            appendLine("Phone Model: $phoneModel")
            appendLine("Android Version: $androidVersion")
            appendLine("Output Used: $output")
            appendLine("Description:")
            appendLine(description)
            append("===================")
        }
    }

    fun diagnosticFileName(nowMs: Long = System.currentTimeMillis()): String =
        "rechord-diagnostics-${fileStampFormat.format(Instant.ofEpochMilli(nowMs))}.txt"

    suspend fun buildFullReport(
        context: Context,
        userReport: DiagnosticUserReport? = null,
    ): String {
        val appContext = context.applicationContext
        // PlaybackTimeline.noteStatus() reads ExoPlayer properties and must run on the Main thread.
        withContext(Dispatchers.Main.immediate) {
            runCatching { PlaybackTimeline.shared.noteStatus() }
        }
        return withContext(Dispatchers.IO) {
            val header = userReport?.let(::formatUserReportHeader)
            runCatching {
                AppDiagnostics.fullReport(appContext, userReportHeader = header)
            }.getOrElse {
                redactSensitive(
                    listOfNotNull(
                        header,
                        runCatching { AppDiagnostics.report(appContext) }.getOrNull(),
                    ).joinToString("\n\n"),
                )
            }
        }
    }

    suspend fun shareDiagnosticLog(
        context: Context,
        chooserTitle: String,
        userReport: DiagnosticUserReport? = null,
        attachments: List<DiagnosticAttachment> = emptyList(),
        prebuiltReport: String? = null,
    ): Result<Unit> {
        val appContext = context.applicationContext
        val activityRef = WeakReference(findActivity(context))
        val stagedUriResult = withContext(Dispatchers.IO) {
            runCatching {
                val reportText = prebuiltReport ?: buildFullReport(appContext, userReport)
                val dir = File(appContext.cacheDir, SHARED_DIAGNOSTICS_SUBDIR).apply { mkdirs() }
                val now = System.currentTimeMillis()
                val existing = dir.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedByDescending { it.lastModified() }
                    .orEmpty()
                existing.forEachIndexed { index, old ->
                    if (index >= MAX_STAGED_SHARE_FILES - 1 || now - old.lastModified() > STAGED_SHARE_TTL_MS) {
                        runCatching { old.delete() }
                    }
                }
                val fileName = diagnosticFileName(now)
                val staged = File(dir, fileName)
                staged.writeText(reportText, Charsets.UTF_8)
                val authority = "${appContext.packageName}.fileprovider"
                val reportUri = FileProvider.getUriForFile(appContext, authority, staged)
                val attachmentUris = attachments.mapNotNull { item ->
                    val file = File(item.stagedPath)
                    if (!file.isFile || file.length() <= 0L) return@mapNotNull null
                    runCatching { FileProvider.getUriForFile(appContext, authority, file) }.getOrNull()
                }
                Triple(fileName, reportUri, attachmentUris)
            }
        }
        val (fileName, reportUri, attachmentUris) = stagedUriResult.getOrElse { return Result.failure(it) }
        return withContext(Dispatchers.Main) {
            runCatching {
                val targetContext: Context = activityRef.get()
                    ?.takeUnless { it.isFinishing || it.isDestroyed }
                    ?: appContext
                val sendIntent = if (attachmentUris.isEmpty()) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, reportUri)
                        putExtra(Intent.EXTRA_SUBJECT, fileName)
                        clipData = ClipData.newUri(appContext.contentResolver, fileName, reportUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } else {
                    val allUris = ArrayList<Uri>(1 + attachmentUris.size).apply {
                        add(reportUri)
                        addAll(attachmentUris)
                    }
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "*/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, allUris)
                        putExtra(Intent.EXTRA_SUBJECT, fileName)
                        val clip = ClipData.newUri(appContext.contentResolver, fileName, reportUri)
                        attachmentUris.forEach { extra -> clip.addItem(ClipData.Item(extra)) }
                        clipData = clip
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
                    if (targetContext !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                targetContext.startActivity(chooser)
            }
        }
    }

    suspend fun submitDiagnosticReport(
        context: Context,
        userReport: DiagnosticUserReport,
        attachments: List<DiagnosticAttachment> = emptyList(),
        prebuiltReport: String? = null,
        baseUrl: String = BuildConfig.DIAGNOSTICS_API_URL,
    ): DiagnosticSubmitResult = submitMutex.withLock {
        val validatedBase = httpsBaseUrl(baseUrl)
            ?: return@withLock DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.UNAVAILABLE)
        if (!isReadyToSend(userReport)) {
            return@withLock DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.INVALID_REQUEST)
        }
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) {
            val reportText = runCatching {
                prebuiltReport ?: buildFullReport(appContext, userReport)
            }.getOrElse {
                return@withContext DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.SERVER_ERROR)
            }
            val validAttachments = attachments.take(MAX_ATTACHMENTS).mapNotNull { item ->
                val file = File(item.stagedPath)
                if (!file.isFile || file.length() <= 0L || item.mimeType !in ALLOWED_ATTACHMENT_MIMES) {
                    null
                } else {
                    item to file
                }
            }
            if (validAttachments.sumOf { (_, file) -> file.length() } > MAX_TOTAL_ATTACHMENT_BYTES) {
                return@withContext DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.TOO_LARGE)
            }
            if (validAttachments.isEmpty()) {
                val payload = runCatching {
                    buildSubmitPayload(
                        userReport = userReport,
                        reportText = reportText,
                        appVersion = BuildConfig.VERSION_NAME,
                        buildType = BuildConfig.BUILD_TYPE,
                        buildNumber = BuildConfig.BUILD_NUMBER,
                        androidSdk = Build.VERSION.SDK_INT,
                    )
                }.getOrElse {
                    return@withContext DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.SERVER_ERROR)
                }
                postJsonPayload(validatedBase, payload)
            } else {
                val metadataBytes = buildMetadataJson(
                    userReport = userReport,
                    appVersion = BuildConfig.VERSION_NAME,
                    buildType = BuildConfig.BUILD_TYPE,
                    buildNumber = BuildConfig.BUILD_NUMBER,
                    androidSdk = Build.VERSION.SDK_INT,
                )
                val reportBytes = capUtf8Bytes(redactSensitive(reportText), MAX_REPORT_UTF8_BYTES)
                    .toByteArray(Charsets.UTF_8)
                postMultipartPayload(
                    baseUrl = validatedBase,
                    metadataBytes = metadataBytes,
                    reportBytes = reportBytes,
                    attachments = validAttachments,
                )
            }
        }
    }

    internal fun buildMetadataJson(
        userReport: DiagnosticUserReport,
        appVersion: String,
        buildType: String,
        buildNumber: String,
        androidSdk: Int,
    ): ByteArray {
        val safePhoneModel = redactSensitive(cleanSingleLine(userReport.phoneModel, MAX_PHONE_MODEL_CHARS))
        val safeAndroidVersion = redactSensitive(cleanSingleLine(userReport.androidVersion, MAX_ANDROID_VERSION_CHARS))
        val safeOutputUsed = redactSensitive(resolvedOutputLabel(userReport.outputUsed, userReport.otherOutput))
        val safeReporter = redactSensitive(cleanSingleLine(userReport.reporter, MAX_REPORTER_CHARS))
        val safeDescription = redactSensitive(cleanMultiLine(userReport.description, MAX_DESCRIPTION_CHARS))

        val payload = buildJsonObject {
            put("phoneModel", safePhoneModel)
            put("androidVersion", safeAndroidVersion)
            put("outputUsed", safeOutputUsed)
            put("category", userReport.category.wireLabel)
            put("categoryKey", userReport.category.wireKey)
            put("reporter", safeReporter)
            put("description", safeDescription)
            put("appVersion", cleanSingleLine(appVersion, 64))
            put("buildType", cleanSingleLine(buildType, 32))
            put("buildNumber", cleanSingleLine(buildNumber, 32))
            put("androidSdk", androidSdk)
        }
        return payload.toString().toByteArray(Charsets.UTF_8)
    }

    internal fun buildSubmitPayload(
        userReport: DiagnosticUserReport,
        reportText: String,
        appVersion: String,
        buildType: String,
        buildNumber: String,
        androidSdk: Int,
    ): ByteArray {
        val safePhoneModel = redactSensitive(cleanSingleLine(userReport.phoneModel, MAX_PHONE_MODEL_CHARS))
        val safeAndroidVersion = redactSensitive(cleanSingleLine(userReport.androidVersion, MAX_ANDROID_VERSION_CHARS))
        val safeOutputUsed = redactSensitive(resolvedOutputLabel(userReport.outputUsed, userReport.otherOutput))
        val safeReporter = redactSensitive(cleanSingleLine(userReport.reporter, MAX_REPORTER_CHARS))
        val safeDescription = redactSensitive(cleanMultiLine(userReport.description, MAX_DESCRIPTION_CHARS))
        val cappedReport = capUtf8Bytes(redactSensitive(reportText), MAX_REPORT_UTF8_BYTES)

        val payload = buildJsonObject {
            put("phoneModel", safePhoneModel)
            put("androidVersion", safeAndroidVersion)
            put("outputUsed", safeOutputUsed)
            put("category", userReport.category.wireLabel)
            put("categoryKey", userReport.category.wireKey)
            put("reporter", safeReporter)
            put("description", safeDescription)
            put("appVersion", cleanSingleLine(appVersion, 64))
            put("buildType", cleanSingleLine(buildType, 32))
            put("buildNumber", cleanSingleLine(buildNumber, 32))
            put("androidSdk", androidSdk)
            put("report", cappedReport)
        }
        return payload.toString().toByteArray(Charsets.UTF_8)
    }

    internal fun computeMultipartLength(
        boundary: String,
        metadataBytes: ByteArray,
        reportBytes: ByteArray,
        attachments: List<Pair<DiagnosticAttachment, File>>,
    ): Long {
        var total = 0L
        val crlf = 2L
        total += multipartHeader("metadata", null, "application/json; charset=utf-8", boundary).size +
            metadataBytes.size + crlf
        total += multipartHeader("report", "rechord-diagnostics.txt", "text/plain; charset=utf-8", boundary).size +
            reportBytes.size + crlf
        attachments.forEachIndexed { index, (meta, file) ->
            val safeFileName = safeMultipartFileName(index, meta.mimeType)
            total += multipartHeader("attachment", safeFileName, meta.mimeType, boundary).size +
                file.length() + crlf
        }
        total += "--$boundary--\r\n".toByteArray(Charsets.UTF_8).size
        return total
    }

    internal fun writeMultipartBody(
        out: OutputStream,
        boundary: String,
        metadataBytes: ByteArray,
        reportBytes: ByteArray,
        attachments: List<Pair<DiagnosticAttachment, File>>,
    ) {
        val crlf = "\r\n".toByteArray(Charsets.UTF_8)
        out.write(multipartHeader("metadata", null, "application/json; charset=utf-8", boundary))
        out.write(metadataBytes)
        out.write(crlf)

        out.write(multipartHeader("report", "rechord-diagnostics.txt", "text/plain; charset=utf-8", boundary))
        out.write(reportBytes)
        out.write(crlf)

        val buf = ByteArray(16 * 1024)
        attachments.forEachIndexed { index, (meta, file) ->
            val safeFileName = safeMultipartFileName(index, meta.mimeType)
            out.write(multipartHeader("attachment", safeFileName, meta.mimeType, boundary))
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            out.write(crlf)
        }
        out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun multipartHeader(
        name: String,
        fileName: String?,
        contentType: String,
        boundary: String,
    ): ByteArray {
        val disposition = if (fileName != null) {
            "Content-Disposition: form-data; name=\"$name\"; filename=\"$fileName\""
        } else {
            "Content-Disposition: form-data; name=\"$name\""
        }
        return "--$boundary\r\n$disposition\r\nContent-Type: $contentType\r\n\r\n".toByteArray(Charsets.UTF_8)
    }

    private fun safeMultipartFileName(index: Int, mimeType: String): String {
        val ext = when (mimeType) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            else -> "jpg"
        }
        return "attachment-${index + 1}.$ext"
    }

    internal fun parseSubmitResponse(httpStatus: Int, responseBody: String): DiagnosticSubmitResult {
        if (httpStatus in 200..299) {
            val refId = runCatching {
                json.parseToJsonElement(responseBody)
                    .jsonObject["referenceId"]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.trim()
            }.getOrNull()
            return if (!refId.isNullOrEmpty()) {
                DiagnosticSubmitResult.Success(refId)
            } else {
                DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.SERVER_ERROR, httpStatus)
            }
        }
        val kind = when (httpStatus) {
            400, 422 -> DiagnosticSubmitResult.FailureKind.INVALID_REQUEST
            413 -> DiagnosticSubmitResult.FailureKind.TOO_LARGE
            429 -> DiagnosticSubmitResult.FailureKind.RATE_LIMITED
            503 -> DiagnosticSubmitResult.FailureKind.UNAVAILABLE
            else -> DiagnosticSubmitResult.FailureKind.SERVER_ERROR
        }
        return DiagnosticSubmitResult.Failure(kind, httpStatus)
    }

    internal fun capUtf8Bytes(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val rawBytes = text.toByteArray(Charsets.UTF_8)
        if (rawBytes.size <= maxBytes) return text
        val suffix = "\n...(truncated)"
        val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
        val targetBytes = (maxBytes - suffixBytes).coerceAtLeast(0)
        if (targetBytes == 0) return ""
        val out = StringBuilder(minOf(text.length, targetBytes))
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val utf8Len = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + utf8Len > targetBytes) break
            out.appendCodePoint(cp)
            usedBytes += utf8Len
            i += charCount
        }
        return out.append(suffix).toString()
    }

    private fun postJsonPayload(baseUrl: URL, payload: ByteArray): DiagnosticSubmitResult {
        return try {
            val endpoint = URL(baseUrl.toString().trimEnd('/') + "/api/diagnostics/submit")
            val connection = endpoint.openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "ReChord/${BuildConfig.VERSION_NAME}")
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readBoundedUtf8(it, MAX_RESPONSE_BYTES) }.orEmpty()
                parseSubmitResponse(status, body)
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.OFFLINE)
        } catch (_: Throwable) {
            DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.SERVER_ERROR)
        }
    }

    private fun postMultipartPayload(
        baseUrl: URL,
        metadataBytes: ByteArray,
        reportBytes: ByteArray,
        attachments: List<Pair<DiagnosticAttachment, File>>,
    ): DiagnosticSubmitResult {
        return try {
            val boundary = "ReChordDiag-${UUID.randomUUID().toString().replace("-", "")}"
            val contentLength = computeMultipartLength(boundary, metadataBytes, reportBytes, attachments)
            val endpoint = URL(baseUrl.toString().trimEnd('/') + "/api/diagnostics/submit")
            val connection = endpoint.openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = MEDIA_CONNECT_TIMEOUT_MS
                connection.readTimeout = MEDIA_READ_TIMEOUT_MS
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "ReChord/${BuildConfig.VERSION_NAME}")
                connection.setFixedLengthStreamingMode(contentLength)
                connection.outputStream.use { out ->
                    writeMultipartBody(out, boundary, metadataBytes, reportBytes, attachments)
                }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readBoundedUtf8(it, MAX_RESPONSE_BYTES) }.orEmpty()
                parseSubmitResponse(status, body)
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.OFFLINE)
        } catch (_: Throwable) {
            DiagnosticSubmitResult.Failure(DiagnosticSubmitResult.FailureKind.SERVER_ERROR)
        }
    }

    private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
        val buffer = ByteArray(1024)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buffer, 0, minOf(buffer.size, maxBytes - total))
            if (n <= 0) break
            out.write(buffer, 0, n)
            total += n
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun httpsBaseUrl(raw: String): URL? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return@runCatching null
        val uri = URI(trimmed)
        require(
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                uri.query == null &&
                uri.fragment == null,
        )
        uri.toURL()
    }.getOrNull()

    private fun findActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }

    private fun cleanSingleLine(value: String, maxChars: Int): String =
        value
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .filter { it >= ' ' }
            .trim()
            .take(maxChars)

    private fun cleanMultiLine(value: String, maxChars: Int): String =
        value
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .filter { it == '\n' || it >= ' ' }
            .trim()
            .take(maxChars)
}
