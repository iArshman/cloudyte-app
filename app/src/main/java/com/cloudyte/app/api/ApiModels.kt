package com.cloudyte.app.api
import androidx.compose.runtime.Stable

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import java.util.Locale

@JsonClass(generateAdapter = true)
data class RegisterRequest(
    val username: String,
    val password: String
)

@JsonClass(generateAdapter = true)
data class LoginRequest(
    val username: String,
    val password: String
)

@JsonClass(generateAdapter = true)
data class LoginResponse(
    val success: Boolean? = null,
    val token: String? = null,
    val username: String? = null,
    val isAdmin: Boolean? = false,
    val error: String? = null,
    val message: String? = null
)

@JsonClass(generateAdapter = true)
data class UserSettingsRequest(
    val backupEnabled: Boolean? = null,
    val backupAccId: String? = null,
    val isDefaultAccId: String? = null
)

@JsonClass(generateAdapter = true)
data class AccountRenameRequest(
    val name: String,
    val driveName: String = name
)

@JsonClass(generateAdapter = true)
data class TgDriveRegisterRequest(
    val channelId: String,
    val driveName: String
)

@JsonClass(generateAdapter = true)
data class TgDriveImportResponse(
    val success: Boolean? = false,
    val isForum: Boolean? = null,
    val importedTopics: Int? = 0,
    val updatedTopics: Int? = 0,
    val importedFiles: Int? = 0,
    val skippedDuplicates: Int? = 0,
    val invalidCount: Int? = 0,
    val totalFiles: Int? = 0,
    val error: String? = null
)

@JsonClass(generateAdapter = true)
data class OAuthLinkResponse(
    val url: String? = null
)

@JsonClass(generateAdapter = true)
data class PublicSettingsResponse(
    val registrationEnabled: Boolean? = true,
    val webRegistrationEnabled: Boolean? = true,
    val botRegistrationEnabled: Boolean? = true
)

@JsonClass(generateAdapter = true)
data class FolderRequest(
    val name: String,
    val parentId: String? = null
)

@JsonClass(generateAdapter = true)
data class RenameRequest(
    val name: String
)

@JsonClass(generateAdapter = true)
data class MoveCopyRequest(
    val sourceAccountId: String,
    val fileId: String,
    val targetAccountId: String,
    val targetFolderId: String? = null
)

@JsonClass(generateAdapter = true)
data class ShareRequest(
    val accountId: String,
    val fileId: String,
    val expiresInHours: Int? = null,
    val maxDownloads: Int? = null,
    val pin: String? = null,
    val allowDownload: Boolean? = null
)

@JsonClass(generateAdapter = true)
data class ShareResponse(
    val shareUrl: String? = null,
    val url: String? = null,
    val shareId: String? = null,
    val expiresAt: String? = null,
    val maxDownloads: Int? = null,
    val hasPin: Boolean? = null,
    val allowDownload: Boolean? = null,
    val success: Boolean? = null,
    val error: String? = null
) {
    val effectiveUrl: String
        get() = shareUrl?.takeIf { it.isNotBlank() }
            ?: url?.takeIf { it.isNotBlank() }
            ?: shareId?.takeIf { it.isNotBlank() }?.let { "${ApiClient.API_BASE_URL}/s/$it" }
            ?: ""
}

@JsonClass(generateAdapter = true)
data class ActiveShareDto(
    val shareId: String? = null,
    val id: String? = null,
    val accountId: String? = null,
    val fileId: String? = null,
    val fileName: String? = null,
    val shareUrl: String? = null,
    val createdAt: String? = null,
    val expiresAt: String? = null,
    val maxDownloads: Int? = null,
    val downloadCount: Int? = 0,
    val hasPin: Boolean? = false,
    val allowDownload: Boolean? = true
) {
    val effectiveShareId: String get() = shareId?.takeIf { it.isNotBlank() } ?: id.orEmpty()
    val effectiveDownloadCount: Int get() = downloadCount ?: 0
    val effectiveHasPin: Boolean get() = hasPin == true
    val effectiveAllowDownload: Boolean get() = allowDownload != false
    val effectiveShareUrl: String
        get() = shareUrl?.takeIf { it.isNotBlank() }
            ?: effectiveShareId.takeIf { it.isNotBlank() }?.let { "${ApiClient.API_BASE_URL}/s/$it" }
            ?: ""
}

@JsonClass(generateAdapter = true)
data class UserProfile(
    val id: String? = null,
    val _id: String? = null,
    val username: String? = null,
    val email: String? = null,
    val isAdmin: Boolean? = false,
    val settings: UserSettings? = null
) {
    val displayUsername: String get() = username ?: "User"
}

@JsonClass(generateAdapter = true)
data class UserSettings(
    val backupEnabled: Boolean? = false,
    val backupAccId: String? = null,
    val isDefaultAccId: String? = null
)

@JsonClass(generateAdapter = true)
data class Account(
    val id: String? = null,
    val _id: String? = null,
    val name: String? = null,
    val driveName: String? = null,
    val email: String? = null,
    val accountType: String? = null,
    val type: String? = null,
    val provider: String? = null,
    val usage: Any? = null,
    val total: Any? = null,
    val percentage: Float? = null,
    val fileCount: Int? = null,
    val isDefault: Boolean? = false,
    val channelId: String? = null,
    val error: Any? = null,
    val errorMessage: String? = null,
    val errorCode: Any? = null,
    val isForum: Boolean? = null,
    val chatType: String? = null
) {
    val effectiveId: String get() = id ?: _id ?: ""
    val effectiveName: String get() = name ?: driveName ?: "Drive"
    val effectiveType: String get() = accountType ?: type ?: provider ?: "TG Drive"
    val errorAsString: String?
        get() = when (val e = error) {
            is Boolean -> if (e) "true" else null
            is String -> e.takeIf { it.isNotBlank() && !it.equals("false", ignoreCase = true) }
            else -> e?.toString()?.takeIf { it.isNotBlank() && !it.equals("false", ignoreCase = true) }
        }
    val errorCodeString: String?
        get() = errorCode?.toString()?.takeIf { it.isNotBlank() }
    val hasError: Boolean
        get() = errorAsString != null || !errorMessage.isNullOrBlank() || !errorCodeString.isNullOrBlank()
    val effectiveErrorMessage: String?
        get() = errorMessage?.takeIf { it.isNotBlank() }
            ?: errorAsString?.takeIf { !it.equals("true", ignoreCase = true) }
            ?: errorCodeString
            ?: if (hasError) "Connection expired — reconnect required" else null
    val isForumGroup: Boolean get() = isForum == true

    val usageBytes: Long get() = parseBytes(usage)
    val totalBytes: Long get() = parseBytes(total)
    
    val effectivePercentage: Float get() {
        if (percentage != null && percentage > 0f) return percentage
        val u = usageBytes
        val t = totalBytes
        if (u > 0L && t > 0L) {
            return (u.toFloat() / t.toFloat()) * 100f
        }
        return 0f
    }
}

@Stable
@JsonClass(generateAdapter = true)
data class StorageCategories(
    val images: Long = 0L,
    val documents: Long = 0L,
    val videos: Long = 0L,
    val archives: Long = 0L,
    val audio: Long = 0L,
    val other: Long = 0L
) {
    val totalCategoryBytes: Long
        get() = images.coerceAtLeast(0L) +
            documents.coerceAtLeast(0L) +
            videos.coerceAtLeast(0L) +
            archives.coerceAtLeast(0L) +
            audio.coerceAtLeast(0L) +
            other.coerceAtLeast(0L)
}

@Stable
@JsonClass(generateAdapter = true)
data class StorageSummary(
    val accountId: String = "",
    val accountType: String = "",
    val usedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val fileCount: Int? = null,
    val categories: StorageCategories? = null
) {
    val isUnlimited: Boolean
        get() = totalBytes == null ||
            totalBytes <= 0L ||
            accountType.contains("telegram", ignoreCase = true) ||
            accountType.contains("tg", ignoreCase = true)

    val percentage: Float
        get() {
            val total = totalBytes ?: return 0f
            if (isUnlimited || total <= 0L || usedBytes <= 0L) return 0f
            return ((usedBytes.toFloat() / total.toFloat()) * 100f).coerceIn(0f, 100f)
        }
}

@Stable
@JsonClass(generateAdapter = true)
data class EncryptedMetadataEnvelope(
    val metadataVersion: Int = 1,
    val algorithm: String = "AES-256-GCM",
    val keyId: String,
    val nonce: String,
    val ciphertext: String
)

@Stable
@JsonClass(generateAdapter = true)
data class CloudFile(
    val id: String? = null,
    val _id: String? = null,
    val fileId: String? = null,
    val name: String? = null,
    val fileName: String? = null,
    val title: String? = null,
    val type: String? = null,
    val fileType: String? = null,
    val mimeType: String? = null,
    val size: Any? = null,
    val time: Long? = null,
    val createdAt: String? = null,
    val updatedAt: Long? = null,
    val thumbUrl: String? = null,
    val location: String? = null,
    val path: String? = null,
    val resolution: String? = null,
    val isFolder: Boolean? = false,
    val is_dir: Boolean? = false,
    val isDirectory: Boolean? = false,
    val accountId: String? = null,
    val isEncrypted: Boolean = false,
    val encryptionFormatVersion: Int? = null,
    val encryptionKeyId: String? = null,
    val encryptedMetadata: EncryptedMetadataEnvelope? = null,
    val encryptedSizeBytes: Long? = null,
    val encryptedChecksum: String? = null,
    val opaqueRemoteName: String? = null,
    val plaintextSizeBytes: Long? = null,
    val originalMetadataAvailable: Boolean = false,
    val metadataStatus: String? = null,
    val isNote: Boolean? = false
) {
    val isNoteItem: Boolean get() = isNote == true
    val effectiveId: String get() = id ?: _id ?: fileId ?: ""
    val effectiveName: String
        get() {
            if (isEncrypted && !originalMetadataAvailable) {
                return "Encrypted file"
            }
            return name ?: fileName ?: title ?: "Unnamed File"
        }
    val isFolderItem: Boolean get() = isFolder == true || is_dir == true || isDirectory == true || type.equals("folder", ignoreCase = true)
    
    val effectiveAccountId: String
        get() {
            if (!accountId.isNullOrBlank() && accountId != "all" && accountId != "root") {
                return accountId
            }
            if (!thumbUrl.isNullOrBlank()) {
                val match = Regex("""/api/(?:thumb|download)/([^/?#]+)""").find(thumbUrl)
                val extracted = match?.groupValues?.getOrNull(1)
                if (!extracted.isNullOrBlank() && extracted != "all" && extracted != "root") {
                    return extracted
                }
            }
            return ""
        }
    
    val fileExtension: String
        get() {
            if (isEncrypted && !originalMetadataAvailable) return ""
            return effectiveName.substringAfterLast('.', "").lowercase(Locale.US)
        }

    val allTypeCandidates: List<String>
        get() {
            if (isEncrypted && !originalMetadataAvailable) return emptyList()
            return listOfNotNull(
                type?.lowercase(Locale.US),
                fileType?.lowercase(Locale.US),
                mimeType?.lowercase(Locale.US),
                mimeType?.substringAfterLast('/')?.lowercase(Locale.US),
                fileExtension.takeIf { it.isNotBlank() }
            )
        }

    val effectiveType: String get() {
        if (isFolderItem) return "folder"
        if (isEncrypted && !originalMetadataAvailable) return "encrypted"
        val ext = fileExtension
        if (ext.isNotBlank() && ext.length <= 6 && !effectiveName.startsWith(".trashed")) {
            return ext
        }
        val rawType = type ?: fileType ?: mimeType?.substringAfterLast('/') ?: ext
        return if (rawType.isNotBlank()) rawType.lowercase(Locale.US) else "file"
    }

    val isImage: Boolean get() = !isFolderItem && !isNoteItem && (!isEncrypted || originalMetadataAvailable) && (
        allTypeCandidates.any {
            it in listOf("image", "photo", "jpg", "jpeg", "png", "webp", "gif", "bmp", "svg", "heic", "heif", "ico", "jfif", "avif") ||
                it.startsWith("image/")
        } || (
            fileExtension.isBlank() &&
                (effectiveName.contains("IMG_", ignoreCase = true) || effectiveName.contains("Screenshot", ignoreCase = true))
            )
    )

    val isVideo: Boolean get() = !isFolderItem && !isNoteItem && (!isEncrypted || originalMetadataAvailable) && (
        allTypeCandidates.any {
            it in listOf("video", "mp4", "mkv", "avi", "mov", "flv", "wmv", "3gp", "webm", "m4v", "ts", "mpeg", "mpg") ||
                it.startsWith("video/")
        } || (
            fileExtension.isBlank() &&
                effectiveName.contains("VID_", ignoreCase = true)
            )
    )

    val isAudio: Boolean get() = !isFolderItem && !isNoteItem && (!isEncrypted || originalMetadataAvailable) && allTypeCandidates.any {
        it in listOf("audio", "mp3", "wav", "ogg", "m4a", "flac", "aac", "opus", "wma") ||
            it.startsWith("audio/")
    }

    val isTextOrCode: Boolean get() = !isFolderItem && (!isEncrypted || originalMetadataAvailable) && (
        isNoteItem || allTypeCandidates.any {
            it in listOf("note", "txt", "text", "json", "js", "ts", "py", "java", "kt", "c", "cpp", "h", "cs", "html", "css", "xml", "yml", "yaml", "sh", "sql", "log", "csv", "env", "md", "markdown", "properties", "gradle", "toml", "conf") ||
                it.startsWith("text/") || it.contains("json")
        }
    )

    val isPdf: Boolean get() = !isFolderItem && (!isEncrypted || originalMetadataAvailable) && allTypeCandidates.any {
        it == "pdf" || it.contains("pdf")
    }
    
    val sizeBytes: Long
        get() {
            if (isEncrypted) {
                if (originalMetadataAvailable && plaintextSizeBytes != null && plaintextSizeBytes >= 0L) {
                    return plaintextSizeBytes
                }
                if (encryptedSizeBytes != null && encryptedSizeBytes > 0L) {
                    return encryptedSizeBytes
                }
            }
            return parseBytes(size)
        }
    
    val formattedSize: String get() {
        val s = sizeBytes
        if (s > 0L) return formatByteCount(s)
        if (!isEncrypted && size is String && size.contains(Regex("[a-zA-Z]"))) return size.toString()
        return "0 B"
    }
}

fun formatByteCount(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return when {
        bytes >= 1024L * 1024 * 1024 * 1024 -> String.format(Locale.US, "%.2f TB", bytes.toDouble() / (1024L * 1024 * 1024 * 1024))
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes.toDouble() / (1024L * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024L * 1024))
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes.toDouble() / 1024)
        else -> "$bytes B"
    }
}

fun parseBytes(value: Any?): Long {
    when (value) {
        is Number -> return value.toLong()
        is String -> {
            val v = value.lowercase(Locale.US).replace(" ", "").replace(",", "")
            return when {
                v.endsWith("tb") -> (v.removeSuffix("tb").toDoubleOrNull() ?: 0.0).times(1024L * 1024 * 1024 * 1024).toLong()
                v.endsWith("gb") -> (v.removeSuffix("gb").toDoubleOrNull() ?: 0.0).times(1024L * 1024 * 1024).toLong()
                v.endsWith("mb") -> (v.removeSuffix("mb").toDoubleOrNull() ?: 0.0).times(1024L * 1024).toLong()
                v.endsWith("kb") -> (v.removeSuffix("kb").toDoubleOrNull() ?: 0.0).times(1024L).toLong()
                v.endsWith("b") -> v.removeSuffix("b").toLongOrNull() ?: 0L
                else -> v.toLongOrNull() ?: 0L
            }
        }
        else -> return 0L
    }
}

@JsonClass(generateAdapter = true)
data class UploadSessionRequest(
    val fileName: String,
    val opaqueRemoteName: String? = null,
    val mimeType: String,
    val size: Long,
    val folderId: String? = null,
    val checksum: String? = null,
    val idempotencyKey: String,
    val providerType: String? = null,
    val desiredChunkSize: Long? = null,
    val isEncrypted: Boolean = false,
    val encryptionFormatVersion: Int? = null,
    val encryptionKeyId: String? = null,
    val encryptedSizeBytes: Long? = null,
    val encryptedMetadata: EncryptedMetadataEnvelope? = null,
    val deduplicate: Boolean? = null
)

@JsonClass(generateAdapter = true)
data class UploadSessionResponse(
    val sessionId: String,
    val status: String,
    val receivedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val chunkSize: Long = 8L * 1024L * 1024L,
    val checksum: String? = null,
    val providerType: String? = null,
    val providerResumable: Boolean? = null,
    val providerCancellable: Boolean? = null,
    val isEncrypted: Boolean = false,
    val encryptionFormatVersion: Int? = null,
    val encryptionKeyId: String? = null,
    val encryptedMetadata: EncryptedMetadataEnvelope? = null,
    val encryptedSizeBytes: Long? = null,
    val opaqueRemoteName: String? = null,
    val deduplicated: Boolean? = null,
    val existingFileId: String? = null,
    val file: CloudFile? = null
)

@JsonClass(generateAdapter = true)
data class EncryptionKeyBackup(
    val backupVersion: Int,
    val keyId: String,
    val kdfAlgorithm: String,
    val kdfIterations: Int,
    val salt: String,
    val wrapAlgorithm: String,
    val nonce: String,
    val wrappedKey: String
)

@JsonClass(generateAdapter = true)
data class UploadChunkResponse(
    val sessionId: String,
    val receivedBytes: Long,
    val totalBytes: Long,
    val nextOffset: Long,
    val complete: Boolean = false
)

@JsonClass(generateAdapter = true)
data class UploadCompleteResponse(
    val success: Boolean = false,
    val sessionId: String,
    val checksum: String? = null
)

@JsonClass(generateAdapter = true)
data class TrashRestoreRequest(
    val accountId: String,
    val fileId: String
)

@JsonClass(generateAdapter = true)
data class ActiveSessionDto(
    val id: String = "",
    val sessionId: String? = null,
    val deviceName: String = "Cloudyte Client",
    val userAgent: String? = null,
    val ip: String? = null,
    val ipHistory: List<String>? = null,
    val createdAt: String? = null,
    val lastActiveAt: String? = null,
    val lastUsedAt: String? = null,
    val expiresAt: String? = null,
    val isCurrent: Boolean = false
) {
    val effectiveId: String get() = sessionId?.takeIf { it.isNotBlank() } ?: id
    val effectiveLastSeenRaw: String?
        get() = lastUsedAt?.takeIf { it.isNotBlank() }
            ?: lastActiveAt?.takeIf { it.isNotBlank() }
            ?: createdAt?.takeIf { it.isNotBlank() }
}

@JsonClass(generateAdapter = true)
data class TransferActionResponse(
    val success: Boolean = false,
    val async: Boolean? = null,
    val jobId: String? = null,
    val status: String? = null,
    val error: String? = null
)

@JsonClass(generateAdapter = true)
data class JobEndpointRef(
    val accountId: String? = null,
    val fileId: String? = null,
    val folderId: String? = null,
    val driveName: String? = null
)

@JsonClass(generateAdapter = true)
data class JobStatusResponse(
    val id: String = "",
    val jobId: String? = null,
    val accountId: String? = null,
    val type: String? = null,
    val status: String = "",
    val stage: String? = null,
    val progress: Int? = null,
    val progressPct: Int? = null,
    val bytesProcessed: Long? = null,
    val totalBytes: Long? = null,
    val itemsProcessed: Int? = null,
    val totalItems: Int? = null,
    val source: JobEndpointRef? = null,
    val destination: JobEndpointRef? = null,
    val sourceAccountName: String? = null,
    val targetAccountName: String? = null,
    val destinationAccountName: String? = null,
    val isMove: Boolean? = null,
    val attempts: Int? = null,
    val maxAttempts: Int? = null,
    val deadLettered: Boolean? = null,
    val error: String? = null,
    val lastError: String? = null,
    val createdAt: String? = null,
    val startedAt: String? = null,
    val completedAt: String? = null
) {
    val effectiveId: String
        get() = jobId?.takeIf { it.isNotBlank() } ?: id

    val effectiveSourceDriveName: String?
        get() = source?.driveName?.takeIf { it.isNotBlank() }
            ?: sourceAccountName?.takeIf { it.isNotBlank() }

    val effectiveDestDriveName: String?
        get() = destination?.driveName?.takeIf { it.isNotBlank() }
            ?: targetAccountName?.takeIf { it.isNotBlank() }
            ?: destinationAccountName?.takeIf { it.isNotBlank() }

    val effectiveProgressPct: Int
        get() = (progressPct ?: progress ?: run {
            val total = totalBytes ?: 0L
            val processed = bytesProcessed ?: 0L
            if (total > 0L) ((processed * 100L) / total).toInt()
            else {
                val ti = totalItems ?: 0
                val ip = itemsProcessed ?: 0
                if (ti > 0) ((ip * 100) / ti) else 0
            }
        }).coerceIn(0, 100)

    val effectiveError: String?
        get() = error?.takeIf { it.isNotBlank() } ?: lastError?.takeIf { it.isNotBlank() }

    val normalizedStatus: String
        get() = status.lowercase()

    val isActiveStatus: Boolean
        get() = normalizedStatus in setOf("queued", "running", "retrying", "pending")

    val isCompletedStatus: Boolean
        get() = normalizedStatus == "completed"

    val isFailedOrCancelledStatus: Boolean
        get() = normalizedStatus in setOf("failed", "cancelled", "completed_with_errors", "dead_letter")
}

@JsonClass(generateAdapter = true)
data class DriveManifestFile(
    val id: String = "",
    val name: String = "",
    val folderPath: String = "",
    val relativePath: String = "",
    val sizeBytes: Long = 0L,
    val mimeType: String? = null,
    val updatedAt: String? = null,
    val isEncrypted: Boolean = false,
    val isNote: Boolean? = false
)

@JsonClass(generateAdapter = true)
data class DriveManifestResponse(
    val accountId: String = "",
    val accountType: String = "",
    val driveName: String = "",
    val rootFolderId: String = "root",
    val generatedAt: String? = null,
    val truncated: Boolean = false,
    val totalFolders: Int = 0,
    val totalFiles: Int = 0,
    val totalBytes: Long = 0L,
    val folders: List<String> = emptyList(),
    val files: List<DriveManifestFile> = emptyList()
)

@JsonClass(generateAdapter = true)
data class DriveTransferRequest(
    val sourceAccountId: String,
    val targetAccountId: String,
    val sourceFolderId: String = "root",
    val targetFolderId: String = "root",
    val isMove: Boolean = false,
    val conflictStrategy: String = "skip"
)

@JsonClass(generateAdapter = true)
data class MediaLinkResponse(
    val url: String = "",
    val expiresAt: Long = 0L
)

@JsonClass(generateAdapter = true)
data class BatchBackupRequest(
    val sourceAccountId: String,
    val targetAccountId: String,
    val targetFolderId: String = "root",
    val fileIds: List<String>,
    val conflictStrategy: String = "rename"
)

@JsonClass(generateAdapter = true)
data class BackupVerifyResponse(
    val jobId: String = "",
    val verified: Boolean = false,
    val totalItems: Int = 0,
    val verifiedCount: Int = 0,
    val failedVerifications: List<String> = emptyList(),
    val verifiedAt: String? = null
)

@JsonClass(generateAdapter = true)
data class BackupRestoreRequest(
    val targetAccountId: String,
    val targetFolderId: String = "root",
    val conflictStrategy: String = "rename"
)

data class ParsedApiError(
    val message: String,
    val code: String? = null,
    val requestId: String? = null,
    val retryable: Boolean? = null
)

// --- Health & Readiness Models ---

@JsonClass(generateAdapter = true)
data class HealthResponse(
    val ok: Boolean = true,
    val uptimeSec: Long = 0L
)

@JsonClass(generateAdapter = true)
data class ReadyResponse(
    val ok: Boolean = true,
    val status: String = "ready",
    val mongo: Boolean = true,
    val diskHeadroom: Boolean = true
)

// --- Personal Access Tokens (PATs) ---

@JsonClass(generateAdapter = true)
data class PersonalAccessTokenDto(
    val id: String? = null,
    val tokenId: String = "",
    val name: String = "",
    val tokenPreview: String? = null,
    val scopes: List<String> = emptyList(),
    val accountId: String? = null,
    val rootFolderId: String? = null,
    val createdAt: String? = null,
    val lastUsedAt: String? = null,
    val expiresAt: String? = null
)

@JsonClass(generateAdapter = true)
data class CreateTokenRequest(
    val name: String,
    val scopes: List<String>,
    val accountId: String? = null,
    val rootFolderId: String? = null,
    val expiresInDays: Int? = null
)

@JsonClass(generateAdapter = true)
data class CreateTokenResponse(
    val tokenId: String = "",
    val name: String = "",
    val token: String = "",
    val scopes: List<String> = emptyList(),
    val accountId: String? = null,
    val rootFolderId: String? = null,
    val createdAt: String? = null,
    val expiresAt: String? = null
)

@JsonClass(generateAdapter = true)
data class RevokeTokenResponse(
    val success: Boolean = false,
    val revokedTokenId: String? = null
)

// --- Download Tickets ---

@JsonClass(generateAdapter = true)
data class DownloadTicketRequest(
    val accountId: String,
    val fileId: String,
    val singleUse: Boolean = false,
    val ttlSeconds: Int = 3600
)

@JsonClass(generateAdapter = true)
data class DownloadTicketResponse(
    val ticket: String = "",
    val downloadUrl: String = "",
    val expiresAt: String? = null,
    val singleUse: Boolean = false
)

@JsonClass(generateAdapter = true)
data class RevokeDownloadTicketResponse(
    val success: Boolean = false,
    val revokedTicket: String? = null
)

// --- Job Queue Health ---

@JsonClass(generateAdapter = true)
data class JobQueueTotals(
    val queued: Int = 0,
    val running: Int = 0,
    val failed: Int = 0,
    val deadLettered: Int = 0
)

@JsonClass(generateAdapter = true)
data class JobQueueHealthResponse(
    val ok: Boolean = false,
    val workerId: String? = null,
    val activeWorkers: Int? = null,
    val maxConcurrentWorkers: Int? = null,
    val maxQueueDepth: Int? = null,
    val lastWorkerHeartbeatAt: String? = null,
    val workerHeartbeats: Int? = null,
    val totals: JobQueueTotals? = null,
    val queues: Map<String, Any?>? = null
)

// --- Admin Endpoints ---

@JsonClass(generateAdapter = true)
data class AdminStatsResponse(
    val totalUsers: Int = 0,
    val totalAccounts: Int = 0,
    val totalFiles: Int = 0
)

@JsonClass(generateAdapter = true)
data class AdminUserDto(
    val id: String? = null,
    val _id: String? = null,
    val username: String = "",
    val isAdmin: Boolean = false,
    val isActive: Boolean = true,
    val accountCount: Int = 0,
    val createdAt: String? = null
)

@JsonClass(generateAdapter = true)
data class AdminUserDetailResponse(
    val id: String? = null,
    val _id: String? = null,
    val username: String = "",
    val isAdmin: Boolean = false,
    val isActive: Boolean = true,
    val createdAt: String? = null,
    val accounts: List<Account> = emptyList(),
    val storageStats: StorageSummary? = null
)

@JsonClass(generateAdapter = true)
data class AdminToggleUserResponse(
    val success: Boolean = false,
    val isActive: Boolean = false
)

@JsonClass(generateAdapter = true)
data class AdminGlobalSettingsResponse(
    val registrationEnabled: Boolean = true,
    val webRegistrationEnabled: Boolean = true,
    val botRegistrationEnabled: Boolean = true
)

@JsonClass(generateAdapter = true)
data class UpdateAdminSettingRequest(
    val key: String,
    val value: Any
)

@JsonClass(generateAdapter = true)
data class AdminMetricsMemory(
    val rss: Long = 0L,
    val heapTotal: Long = 0L,
    val heapUsed: Long = 0L
)

@JsonClass(generateAdapter = true)
data class AdminMetricsDisk(
    val tempFreeHeadroomOk: Boolean = true,
    val tempDirBytes: Long = 0L,
    val tempFileCount: Int = 0,
    val thumbDirBytes: Long = 0L
)

@JsonClass(generateAdapter = true)
data class AdminMetricsUploads(
    val activeGlobal: Int = 0,
    val completed: Int = 0,
    val failed: Int = 0,
    val bytesTotal: Long = 0L
)

@JsonClass(generateAdapter = true)
data class AdminMetricsDownloads(
    val activeGlobal: Int = 0,
    val bytesTotal: Long = 0L
)

@JsonClass(generateAdapter = true)
data class AdminMetricsJobs(
    val queued: Int = 0,
    val running: Int = 0,
    val failed: Int = 0,
    val deadLetter: Int = 0,
    val transfersCompleted: Int = 0,
    val transfersFailed: Int = 0,
    val workerHeartbeats: Int = 0,
    val lastWorkerHeartbeatAt: String? = null
)

@JsonClass(generateAdapter = true)
data class AdminMetricsCache(
    val driveCacheKeys: Int = 0,
    val driveCacheHits: Int = 0,
    val driveCacheMisses: Int = 0,
    val thumbCacheKeys: Int = 0,
    val failedThumbCacheKeys: Int = 0,
    val authCacheKeys: Int = 0
)

@JsonClass(generateAdapter = true)
data class AdminMetricsResponse(
    val uptimeSeconds: Long = 0L,
    val activeConnections: Int = 0,
    val eventLoopLagMs: Double = 0.0,
    val openFileDescriptors: Int = 0,
    val memoryUsage: AdminMetricsMemory? = null,
    val disk: AdminMetricsDisk? = null,
    val uploads: AdminMetricsUploads? = null,
    val downloads: AdminMetricsDownloads? = null,
    val jobs: AdminMetricsJobs? = null,
    val cache: AdminMetricsCache? = null,
    val alerts: List<String> = emptyList()
)

@JsonClass(generateAdapter = true)
data class AuditLogDto(
    val id: String? = null,
    val _id: String? = null,
    val userId: String? = null,
    val username: String? = null,
    val action: String = "",
    val details: Map<String, Any?>? = null,
    val ip: String? = null,
    val userAgent: String? = null,
    val timestamp: String? = null,
    val createdAt: String? = null
)


