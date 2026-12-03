package com.cloudyte.app.core.transfer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.cloudyte.app.api.ApiClient
import com.cloudyte.app.api.EncryptedMetadataEnvelope
import com.cloudyte.app.core.security.ContentKeyManager
import com.cloudyte.app.core.security.ContentKeyMaterial
import com.cloudyte.app.core.security.ContentKeyProvider
import com.cloudyte.app.core.security.CorruptedCiphertextException
import com.cloudyte.app.core.security.CryptoConstants
import com.cloudyte.app.core.security.CryptoException
import com.cloudyte.app.core.security.EncryptedMetadataCodec
import com.cloudyte.app.core.security.FrameAuthenticationException
import com.cloudyte.app.core.security.InvalidEncryptedHeaderException
import com.cloudyte.app.core.security.KeyUnavailableException
import com.cloudyte.app.core.security.KeyUnwrapException
import com.cloudyte.app.core.security.MetadataDecryptionException
import com.cloudyte.app.core.security.PlaintextFileMetadata
import com.cloudyte.app.core.security.SecureFileCleanup
import com.cloudyte.app.core.security.StreamFileCrypto
import com.cloudyte.app.core.security.UnsupportedEncryptionVersionException
import com.cloudyte.app.core.security.WrongKeyIdException
import com.cloudyte.app.data.TransferRepository
import com.cloudyte.app.data.UserPreferences
import com.cloudyte.app.data.providers.ProviderRegistry
import com.cloudyte.app.data.providers.UnsupportedProviderOperation
import com.cloudyte.app.db.AppDatabase
import com.cloudyte.app.db.LocalTransfer
import com.cloudyte.app.db.TransferDirection
import com.cloudyte.app.ui.screens.UploadHelper
import com.cloudyte.app.ui.screens.UploadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import okhttp3.ResponseBody
import retrofit2.HttpException
import retrofit2.Response
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Executes persisted transfer rows through the account-selected provider/API path. */
class CloudTransferOperationExecutor @JvmOverloads constructor(
    private val context: Context,
    private val database: AppDatabase,
    private val transfers: TransferRepository,
    private val providers: ProviderRegistry,
    private val contentKeyProvider: ContentKeyProvider = ContentKeyManager(context),
    private val streamFileCrypto: StreamFileCrypto = StreamFileCrypto(),
    private val metadataCodec: EncryptedMetadataCodec = EncryptedMetadataCodec(),
    private val shouldEncryptNewUploads: suspend () -> Boolean = {
        runCatching { UserPreferences.observe(context).first().isUploadEncryptionEnabled }.getOrDefault(false)
    },
    private val shouldEncryptOfflineFiles: suspend () -> Boolean = {
        runCatching { UserPreferences.observe(context).first().isOfflineEncryptionEnabled }.getOrDefault(false)
    },
    private val shouldDeleteAfterBackupUpload: suspend () -> Boolean = {
        runCatching { UserPreferences.observe(context).first().deleteAfterUpload }.getOrDefault(false)
    },
    private val onLocalDeletionFailed: (suspend (LocalTransfer, String) -> Unit)? = null,
    private val isNetworkConnected: () -> Boolean = { true },
    private val inlineIoRetryDelayMs: (Int) -> Long = { attempt -> 250L * attempt }
) : TransferOperationExecutor {

    private val inFlightPlaintextHashes = ConcurrentHashMap<String, String>()
    private val lastInterruptionDbCheckMs = ConcurrentHashMap<String, Long>()

    override suspend fun onCompleted(transfer: LocalTransfer) {
        val latest = database.transferDao().getById(transfer.id) ?: transfer
        val cachedPlaintextHash = inFlightPlaintextHashes.remove(transfer.id)
        lastInterruptionDbCheckMs.remove(transfer.id)
        SecureFileCleanup.cleanupTransferStaging(
            context = context,
            transferId = latest.id,
            customStagePath = latest.encryptedStagePath ?: transfer.encryptedStagePath
        )
        SecureFileCleanup.cleanupDownloadTemp(
            context = context,
            transferId = latest.id,
            removePartFile = true
        )
        val rawUri = latest.localUri ?: latest.localPath ?: return
        val uri = Uri.parse(rawUri)
        if (isQueuedTextTempFile(uri)) {
            cleanupTemporaryUploadSourceIfApplicable(uri)
            return
        }

        if (latest.direction != TransferDirection.DOWNLOAD.name) {
            val plaintextSize = latest.plaintextSizeBytes ?: latest.totalBytes
            val lastModified = resolveSourceLastModified(uri, latest.createdAt)
            val contentHash = cachedPlaintextHash
                ?: if (!latest.isEncrypted && !latest.checksum.isNullOrBlank()) {
                    latest.checksum
                } else {
                    computeSha256Safely(uri)
                }
            runCatching {
                database.uploadRecordDao().insertRecord(
                    com.cloudyte.app.db.LocalUploadRecord(
                        localUri = rawUri,
                        fileName = latest.fileName,
                        fileSize = plaintextSize,
                        lastModified = lastModified,
                        targetAccountId = latest.accountId,
                        targetFolderId = latest.parentFolderId ?: latest.remotePath ?: "root",
                        cloudFileId = latest.remoteId ?: latest.fileId,
                        uploadedAt = System.currentTimeMillis(),
                        status = "SUCCESS",
                        contentHash = contentHash
                    )
                )
            }

            if (latest.direction == TransferDirection.BACKUP.name && runCatching { shouldDeleteAfterBackupUpload() }.getOrDefault(false)) {
                deleteEligibleLocalBackupSource(latest, uri, expectedSha256 = contentHash)
            }

            cleanupTemporaryUploadSourceIfApplicable(uri)
        }
    }

    private fun isQueuedTextTempFile(uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        val filePath = uri.path ?: return false
        val queueDirectory = runCatching { File(context.filesDir, "queued-text").canonicalFile }.getOrNull() ?: return false
        val canonical = runCatching { File(filePath).canonicalFile }.getOrNull() ?: return false
        return canonical.name.startsWith("cloudyte-queued-text-") && canonical.parentFile == queueDirectory
    }

    private fun cleanupTemporaryUploadSourceIfApplicable(uri: Uri) {
        if (uri.scheme != "file") return
        val filePath = uri.path ?: return
        val canonical = runCatching { File(filePath).canonicalFile }.getOrNull() ?: return
        val queueDirectory = runCatching { File(context.filesDir, "queued-text").canonicalFile }.getOrNull()
        val safStageDir = runCatching { File(context.cacheDir, "saf_upload_staging").canonicalFile }.getOrNull()
        val shareStageDir = runCatching { File(context.cacheDir, "share_upload_staging").canonicalFile }.getOrNull()
        val shouldDelete = (queueDirectory != null && canonical.name.startsWith("cloudyte-queued-text-") && canonical.parentFile == queueDirectory) ||
            (safStageDir != null && canonical.parentFile == safStageDir) ||
            (shareStageDir != null && canonical.parentFile == shareStageDir)
        if (shouldDelete) {
            runCatching { canonical.delete() }
        }
    }

    private suspend fun deleteEligibleLocalBackupSource(
        transfer: LocalTransfer,
        uri: Uri,
        expectedSha256: String? = null
    ) {
        val expectedSize = (transfer.plaintextSizeBytes ?: transfer.totalBytes).takeIf { it > 0L }
        val normalizedExpectedHash = expectedSha256?.trim()?.takeIf { it.isNotEmpty() }
            ?: transfer.checksum?.trim()?.takeIf { it.isNotEmpty() }

        val scheme = uri.scheme
        if (scheme == "file" || scheme.isNullOrBlank()) {
            val path = if (scheme == "file") uri.path.orEmpty() else uri.toString()
            if (path.isBlank()) return
            val file = File(path)
            val canonical = runCatching { file.canonicalFile }.getOrDefault(file)
            val appFiles = runCatching { context.filesDir.canonicalFile }.getOrNull()
            val appCache = runCatching { context.cacheDir.canonicalFile }.getOrNull()
            val vaultDirs = runCatching {
                com.cloudyte.app.api.OfflineFileManager.getAllVaultDirs(context).map { it.canonicalFile }
            }.getOrDefault(emptyList())
            if ((appFiles != null && canonical.path.startsWith(appFiles.path)) ||
                (appCache != null && canonical.path.startsWith(appCache.path)) ||
                vaultDirs.any { canonical.path.startsWith(it.path) }
            ) {
                return
            }
            if (!file.exists() || !file.isFile) return

            val actualSize = file.length()
            if (expectedSize != null && actualSize != expectedSize) {
                val reason = "Skipped deleting local copy '${transfer.fileName}': file size changed after upload."
                com.cloudyte.app.sync.SyncLogger.log(reason, com.cloudyte.app.sync.SyncLogLevel.WARNING)
                runCatching { onLocalDeletionFailed?.invoke(transfer, reason) }
                return
            }

            if (normalizedExpectedHash != null && actualSize <= MAX_DELETE_VERIFY_HASH_BYTES) {
                val actualHash = computeSha256Safely(uri)
                if (actualHash != null && !actualHash.equals(normalizedExpectedHash, ignoreCase = true)) {
                    val reason = "Skipped deleting local copy '${transfer.fileName}': file content changed after upload (SHA-256 mismatch)."
                    com.cloudyte.app.sync.SyncLogger.log(reason, com.cloudyte.app.sync.SyncLogLevel.WARNING)
                    runCatching { onLocalDeletionFailed?.invoke(transfer, reason) }
                    return
                }
            }

            val deleted = runCatching { file.delete() }.getOrDefault(false)
            if (!deleted) {
                val reason = "Could not delete local file '${transfer.fileName}' after verified upload."
                com.cloudyte.app.sync.SyncLogger.log(reason, com.cloudyte.app.sync.SyncLogLevel.WARNING)
                runCatching { onLocalDeletionFailed?.invoke(transfer, reason) }
            } else {
                com.cloudyte.app.sync.SyncLogger.log("Deleted local copy after verified upload: '${transfer.fileName}'.", com.cloudyte.app.sync.SyncLogLevel.INFO)
            }
            return
        }

        if (scheme == "content") {
            if (uri.authority?.startsWith(context.packageName) == true) {
                return
            }
            val result = runCatching {
                val doc = androidx.documentfile.provider.DocumentFile.fromSingleUri(context, uri)
                    ?: throw IOException("Local document URI is unavailable")
                if (!doc.exists()) return
                val resolvedActualSize = queryContentUriSizeOnly(uri)
                if (expectedSize != null && resolvedActualSize != null && resolvedActualSize >= 0L && resolvedActualSize != expectedSize) {
                    throw IOException("Local file size changed after upload")
                }
                val hashCheckCapOk = (resolvedActualSize ?: expectedSize ?: 0L) <= MAX_DELETE_VERIFY_HASH_BYTES
                if (normalizedExpectedHash != null && hashCheckCapOk) {
                    val actualHash = computeSha256Safely(uri)
                    if (actualHash != null && !actualHash.equals(normalizedExpectedHash, ignoreCase = true)) {
                        throw IOException("Local file content changed after upload (SHA-256 mismatch)")
                    }
                }
                if (!doc.delete()) throw IOException("Provider refused local file deletion")
                true
            }
            result.onSuccess {
                com.cloudyte.app.sync.SyncLogger.log("Deleted local copy after verified upload: '${transfer.fileName}'.", com.cloudyte.app.sync.SyncLogLevel.INFO)
            }.onFailure { err ->
                val reason = "Uploaded '${transfer.fileName}', but failed to delete local copy: ${err.message ?: "permission or provider error"}"
                com.cloudyte.app.sync.SyncLogger.log(reason, com.cloudyte.app.sync.SyncLogLevel.WARNING)
                runCatching { onLocalDeletionFailed?.invoke(transfer, reason) }
            }
        }
    }

    private fun queryContentUriSizeOnly(uri: Uri): Long? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) {
                        val value = cursor.getLong(index)
                        if (value >= 0L) return@use value
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun computeSha256Safely(uri: Uri): String? {
        return runCatching {
            val stream = if (uri.scheme == "file" || uri.scheme.isNullOrBlank()) {
                val path = if (uri.scheme == "file") uri.path.orEmpty() else uri.toString()
                File(path).takeIf { it.isFile }?.inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
            } ?: return null
            stream.use { input ->
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
                digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
        }.getOrNull()
    }

    override suspend fun onCancelled(transfer: LocalTransfer) {
        inFlightPlaintextHashes.remove(transfer.id)
        lastInterruptionDbCheckMs.remove(transfer.id)
        val latest = database.transferDao().getById(transfer.id) ?: transfer
        SecureFileCleanup.cleanupTransferStaging(
            context = context,
            transferId = transfer.id,
            customStagePath = latest.encryptedStagePath ?: transfer.encryptedStagePath
        )
        SecureFileCleanup.cleanupDownloadTemp(
            context = context,
            transferId = transfer.id,
            removePartFile = true
        )
        if (latest.direction != TransferDirection.DOWNLOAD.name) {
            val sessionId = latest.providerSessionId ?: transfer.providerSessionId
            if (!sessionId.isNullOrBlank()) {
                val accountType = latest.providerType
                    ?: database.accountDao().getAccountById(latest.accountId)?.accountType
                    ?: "cloudyte"
                runCatching {
                    providers.forAccountType(accountType).cancelUploadSession(sessionId)
                }
            }
            val rawUri = latest.localUri ?: latest.localPath
            if (!rawUri.isNullOrBlank()) {
                cleanupTemporaryUploadSourceIfApplicable(Uri.parse(rawUri))
            }
        } else {
            val dest = latest.localUri ?: latest.localPath
            if (!dest.isNullOrBlank()) {
                resolvePartFileForDestination(latest.id, dest, latest.isEncrypted)?.let { part ->
                    if (part.exists()) part.delete()
                }
            }
        }
    }

    override suspend fun execute(
        transfer: LocalTransfer,
        leaseOwner: String,
        onProgress: suspend (bytes: Long, total: Long, speed: Long, etaSeconds: Long?) -> Unit
    ): TransferOutcome = try {
        checkInterruptedOutcome(transfer.id)?.let { return it }
        when (TransferDirection.valueOf(transfer.direction)) {
            TransferDirection.UPLOAD, TransferDirection.BACKUP -> upload(transfer, leaseOwner, onProgress)
            TransferDirection.DOWNLOAD -> download(transfer, leaseOwner, onProgress)
        }
    } catch (interrupted: TransferInterruptedException) {
        if (interrupted.outcome == TransferOutcome.Cancelled) {
            runCatching { onCancelled(transfer) }
        }
        interrupted.outcome
    } catch (cancelled: CancellationException) {
        val interrupted = checkInterruptedOutcome(transfer.id)
        if (interrupted != null) {
            if (interrupted == TransferOutcome.Cancelled) {
                runCatching { onCancelled(transfer) }
            }
            interrupted
        } else {
            throw cancelled
        }
    } catch (error: CryptoException) {
        mapCryptoOutcome(transfer, error)
    } catch (error: HttpException) {
        val retryAfterSec = UploadHelper.parseRetryAfterSeconds(error.response()?.headers())
        mapHttpOutcome(error.code(), error.message(), retryAfterSeconds = retryAfterSec)
    } catch (error: FileNotFoundException) {
        TransferOutcome.Permanent("SOURCE_MISSING", error.message ?: "Local source file is missing")
    } catch (error: SecurityException) {
        TransferOutcome.Permanent("PERMISSION_DENIED", error.message ?: "Local permission denied")
    } catch (error: IllegalArgumentException) {
        TransferOutcome.Permanent("INVALID_PARAMETERS", error.message ?: "Invalid transfer parameters")
    } catch (error: UnsupportedProviderOperation) {
        TransferOutcome.Permanent("PROVIDER_UNSUPPORTED_OPERATION", error.message ?: "Provider does not support this transfer operation")
    } catch (error: PlaintextChecksumMismatchException) {
        TransferOutcome.Permanent("CHECKSUM_MISMATCH", error.message ?: "Downloaded file failed checksum verification")
    } catch (error: IOException) {
        if (isExplicitlyUnrecoverableIo(error)) {
            TransferOutcome.Permanent("UNRECOVERABLE_IO", error.message ?: "Unrecoverable I/O error")
        } else {
            TransferOutcome.Retryable("IO_FAILURE", error.message ?: "I/O failure")
        }
    } catch (error: Exception) {
        if (isExplicitlyUnrecoverableException(error)) {
            TransferOutcome.Permanent("TRANSFER_PERMANENT_ERROR", error.message ?: "Unrecoverable transfer error")
        } else {
            TransferOutcome.Retryable("TRANSFER_EXECUTION_ERROR", error.message ?: "Transient transfer execution error")
        }
    }

    private suspend fun upload(
        transfer: LocalTransfer,
        leaseOwner: String,
        onProgress: suspend (Long, Long, Long, Long?) -> Unit
    ): TransferOutcome {
        val source = transfer.localUri ?: transfer.localPath
            ?: return TransferOutcome.Permanent("SOURCE_MISSING", "No local source URI was saved")
        val sourceUri = Uri.parse(source)
        if (sourceUri.scheme == "file" || sourceUri.scheme.isNullOrBlank()) {
            val localFile = File(if (sourceUri.scheme == "file") sourceUri.path.orEmpty() else source)
            if (!localFile.exists() || !localFile.isFile) {
                return TransferOutcome.Permanent("SOURCE_MISSING", "Local source file does not exist")
            }
        }

        val encryptThisUpload = transfer.isEncrypted || shouldEncryptNewUploads()
        if (encryptThisUpload) {
            return uploadEncrypted(transfer, sourceUri, leaseOwner, onProgress)
        }

        val size = resolveSize(sourceUri, transfer.totalBytes)
        if (size < 0L) return TransferOutcome.Permanent("SOURCE_SIZE_UNKNOWN", "Could not determine source size")
        val accountType = transfer.providerType
            ?: database.accountDao().getAccountById(transfer.accountId)?.accountType
            ?: "cloudyte"
        val provider = providers.forAccountType(accountType)
        val progressCalculator = TransferProgressCalculator()
        val key = transfer.idempotencyKey ?: ResumableTransfer.newIdempotencyKey(transfer.id)
        var activeSessionId: String? = transfer.providerSessionId

        val result = UploadHelper.uploadFileResumable(
            context = context,
            accountId = transfer.accountId,
            folderId = transfer.parentFolderId ?: transfer.remotePath,
            uri = sourceUri,
            explicitFileName = transfer.fileName,
            explicitMimeType = resolveSourceMimeType(sourceUri, transfer.fileName),
            explicitFileSize = size,
            idempotencyKey = key,
            provider = provider,
            knownChecksum = transfer.checksum,
            isEncrypted = false,
            onSessionReady = { sessionId, chunkSize, checksum, bytes, chunkIndex ->
                activeSessionId = sessionId
                checkInterruptedOutcome(transfer.id)?.let { outcome ->
                    when (outcome) {
                        TransferOutcome.Cancelled -> runCatching { provider.cancelUploadSession(sessionId) }
                        TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(sessionId) }
                        else -> Unit
                    }
                    throw TransferInterruptedException(outcome)
                }
                if (!transfers.saveResumeMetadataOwned(transfer.id, leaseOwner, sessionId, chunkSize, chunkIndex, checksum, key) ||
                    !transfers.updateResumableProgressOwned(transfer.id, leaseOwner, bytes, chunkIndex)
                ) {
                    val interrupted = checkInterruptedOutcome(transfer.id)
                    if (interrupted != null) {
                        when (interrupted) {
                            TransferOutcome.Cancelled -> runCatching { provider.cancelUploadSession(sessionId) }
                            TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(sessionId) }
                            else -> Unit
                        }
                        throw TransferInterruptedException(interrupted)
                    }
                    throw CancellationException("Transfer lease lost before upload session checkpoint")
                }
            },
            onProgress = { bytes, chunkIndex ->
                currentCoroutineContext().ensureActive()
                checkInterruptedOutcome(transfer.id)?.let { outcome ->
                    if (!activeSessionId.isNullOrBlank()) {
                        when (outcome) {
                            TransferOutcome.Cancelled -> runCatching { provider.cancelUploadSession(activeSessionId!!) }
                            TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                            else -> Unit
                        }
                    }
                    throw TransferInterruptedException(outcome)
                }
                val metrics = progressCalculator.update(bytes, size)
                onProgress(bytes, size, metrics.bytesPerSecond, metrics.etaSeconds)
                if (!transfers.updateResumableProgressOwned(transfer.id, leaseOwner, bytes, chunkIndex)) {
                    val interrupted = checkInterruptedOutcome(transfer.id)
                    if (interrupted != null) {
                        if (!activeSessionId.isNullOrBlank()) {
                            when (interrupted) {
                                TransferOutcome.Cancelled -> runCatching { provider.cancelUploadSession(activeSessionId!!) }
                                TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                                else -> Unit
                            }
                        }
                        throw TransferInterruptedException(interrupted)
                    }
                    throw CancellationException("Transfer lease lost before upload progress checkpoint")
                }
            },
            onStreamProgress = { streamedBytes ->
                currentCoroutineContext().ensureActive()
                checkInterruptedOutcome(transfer.id)?.let { outcome ->
                    if (!activeSessionId.isNullOrBlank()) {
                        when (outcome) {
                            TransferOutcome.Cancelled -> runCatching { provider.cancelUploadSession(activeSessionId!!) }
                            TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                            else -> Unit
                        }
                    }
                    throw TransferInterruptedException(outcome)
                }
                val metrics = progressCalculator.update(streamedBytes, size)
                onProgress(streamedBytes, size, metrics.bytesPerSecond, metrics.etaSeconds)
            }
        )

        checkInterruptedOutcome(transfer.id)?.let { outcome ->
            if (!activeSessionId.isNullOrBlank()) {
                when (outcome) {
                    TransferOutcome.Cancelled -> runCatching { provider.cancelUploadSession(activeSessionId!!) }
                    TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                    else -> Unit
                }
            }
            return outcome
        }

        return mapUploadResultOutcome(result)
    }

    private suspend fun uploadEncrypted(
        transfer: LocalTransfer,
        sourceUri: Uri,
        leaseOwner: String,
        onProgress: suspend (Long, Long, Long, Long?) -> Unit
    ): TransferOutcome {
        val keyMaterial = contentKeyProvider.getOrCreateContentKey()
        try {
            val prepared = prepareOrReuseEncryptedStaging(
                transfer = transfer,
                sourceUri = sourceUri,
                keyMaterial = keyMaterial
            )

            val accountType = transfer.providerType
                ?: database.accountDao().getAccountById(transfer.accountId)?.accountType
                ?: "cloudyte"
            val provider = providers.forAccountType(accountType)
            val progressCalculator = TransferProgressCalculator()
            val idempotencyKey = transfer.idempotencyKey ?: ResumableTransfer.newIdempotencyKey(transfer.id)
            var activeSessionId: String? = transfer.providerSessionId
            val encryptedTotalBytes = prepared.encryptedSizeBytes

            val result = UploadHelper.uploadFileResumable(
                context = context,
                accountId = transfer.accountId,
                folderId = transfer.parentFolderId ?: transfer.remotePath,
                uri = Uri.fromFile(prepared.stagingFile),
                explicitFileName = prepared.opaqueRemoteName,
                explicitMimeType = CryptoConstants.ENCRYPTED_MIME_TYPE,
                explicitFileSize = encryptedTotalBytes,
                idempotencyKey = idempotencyKey,
                provider = provider,
                knownChecksum = prepared.encryptedChecksum,
                isEncrypted = true,
                encryptionFormatVersion = CryptoConstants.FORMAT_VERSION_V1,
                encryptionKeyId = keyMaterial.keyId,
                encryptedSizeBytes = encryptedTotalBytes,
                encryptedMetadata = prepared.envelope,
                onSessionReady = { sessionId, chunkSize, checksum, bytes, chunkIndex ->
                    activeSessionId = sessionId
                    checkInterruptedOutcome(transfer.id)?.let { outcome ->
                        when (outcome) {
                            TransferOutcome.Cancelled -> {
                                runCatching { provider.cancelUploadSession(sessionId) }
                                SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
                            }
                            TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(sessionId) }
                            else -> Unit
                        }
                        throw TransferInterruptedException(outcome)
                    }
                    if (!transfers.saveResumeMetadataOwned(transfer.id, leaseOwner, sessionId, chunkSize, chunkIndex, checksum, idempotencyKey) ||
                        !transfers.updateResumableProgressOwned(transfer.id, leaseOwner, bytes, chunkIndex)
                    ) {
                        val interrupted = checkInterruptedOutcome(transfer.id)
                        if (interrupted != null) {
                            when (interrupted) {
                                TransferOutcome.Cancelled -> {
                                    runCatching { provider.cancelUploadSession(sessionId) }
                                    SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
                                }
                                TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(sessionId) }
                                else -> Unit
                            }
                            throw TransferInterruptedException(interrupted)
                        }
                        throw CancellationException("Transfer lease lost before encrypted upload session checkpoint")
                    }
                },
                onProgress = { bytes, chunkIndex ->
                    currentCoroutineContext().ensureActive()
                    checkInterruptedOutcome(transfer.id)?.let { outcome ->
                        if (!activeSessionId.isNullOrBlank()) {
                            when (outcome) {
                                TransferOutcome.Cancelled -> {
                                    runCatching { provider.cancelUploadSession(activeSessionId!!) }
                                    SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
                                }
                                TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                                else -> Unit
                            }
                        }
                        throw TransferInterruptedException(outcome)
                    }
                    val metrics = progressCalculator.update(bytes, encryptedTotalBytes)
                    onProgress(bytes, encryptedTotalBytes, metrics.bytesPerSecond, metrics.etaSeconds)
                    if (!transfers.updateResumableProgressOwned(transfer.id, leaseOwner, bytes, chunkIndex)) {
                        val interrupted = checkInterruptedOutcome(transfer.id)
                        if (interrupted != null) {
                            if (!activeSessionId.isNullOrBlank()) {
                                when (interrupted) {
                                    TransferOutcome.Cancelled -> {
                                        runCatching { provider.cancelUploadSession(activeSessionId!!) }
                                        SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
                                    }
                                    TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                                    else -> Unit
                                }
                            }
                            throw TransferInterruptedException(interrupted)
                        }
                        throw CancellationException("Transfer lease lost before encrypted upload progress checkpoint")
                    }
                },
                onStreamProgress = { streamedBytes ->
                    currentCoroutineContext().ensureActive()
                    checkInterruptedOutcome(transfer.id)?.let { outcome ->
                        if (!activeSessionId.isNullOrBlank()) {
                            when (outcome) {
                                TransferOutcome.Cancelled -> {
                                    runCatching { provider.cancelUploadSession(activeSessionId!!) }
                                    SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
                                }
                                TransferOutcome.Paused -> runCatching { provider.pauseUploadSession(activeSessionId!!) }
                                else -> Unit
                            }
                        }
                        throw TransferInterruptedException(outcome)
                    }
                    val metrics = progressCalculator.update(streamedBytes, encryptedTotalBytes)
                    onProgress(streamedBytes, encryptedTotalBytes, metrics.bytesPerSecond, metrics.etaSeconds)
                }
            )

            checkInterruptedOutcome(transfer.id)?.let { outcome ->
                when (outcome) {
                    TransferOutcome.Cancelled -> {
                        if (!activeSessionId.isNullOrBlank()) {
                            runCatching { provider.cancelUploadSession(activeSessionId!!) }
                        }
                        SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
                    }
                    TransferOutcome.Paused -> {
                        if (!activeSessionId.isNullOrBlank()) {
                            runCatching { provider.pauseUploadSession(activeSessionId!!) }
                        }
                    }
                    else -> Unit
                }
                return outcome
            }

            val outcome = mapUploadResultOutcome(result)
            if (outcome is TransferOutcome.Completed || outcome is TransferOutcome.Permanent || outcome is TransferOutcome.Cancelled) {
                SecureFileCleanup.cleanupTransferStaging(context, transfer.id, prepared.stagingFile.absolutePath)
            }
            return outcome
        } finally {
            keyMaterial.destroy()
        }
    }

    private data class PreparedEncryptedUpload(
        val stagingFile: File,
        val opaqueRemoteName: String,
        val encryptedSizeBytes: Long,
        val encryptedChecksum: String,
        val plaintextSizeBytes: Long,
        val envelope: EncryptedMetadataEnvelope,
        val envelopeJson: String
    )

    private suspend fun prepareOrReuseEncryptedStaging(
        transfer: LocalTransfer,
        sourceUri: Uri,
        keyMaterial: ContentKeyMaterial
    ): PreparedEncryptedUpload {
        val existingStageFile = transfer.encryptedStagePath?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: SecureFileCleanup.getStagingFileForTransfer(context, transfer.id)

        if (existingStageFile.isFile && existingStageFile.length() > 0L && !transfer.encryptedMetadata.isNullOrBlank()) {
            try {
                val actualLength = existingStageFile.length()
                val expectedLength = transfer.encryptedSizeBytes ?: actualLength
                val envelope = metadataCodec.deserializeEnvelopeFromJson(transfer.encryptedMetadata)
                if (actualLength == expectedLength && envelope.keyId == keyMaterial.keyId) {
                    val header = streamFileCrypto.validateEncryptedFile(existingStageFile, expectedKeyId = keyMaterial.keyId)
                    val resolvedChecksum = if (transfer.encryptedSizeBytes != null && !transfer.encryptedChecksum.isNullOrBlank()) {
                        transfer.encryptedChecksum
                    } else {
                        streamFileCrypto.calculateFileSha256(existingStageFile)
                    }
                    runCatching {
                        metadataCodec.decryptMetadata(envelope, keyMaterial).plaintextChecksum
                    }.getOrNull()?.takeIf { it.isNotBlank() }?.let { checksum ->
                        inFlightPlaintextHashes[transfer.id] = checksum
                    }
                    val opaqueName = transfer.opaqueRemoteName?.takeIf {
                        it.startsWith(CryptoConstants.OPAQUE_FILE_PREFIX) && it.endsWith(CryptoConstants.OPAQUE_FILE_SUFFIX)
                    } ?: streamFileCrypto.generateOpaqueRemoteFileName()

                    return PreparedEncryptedUpload(
                        stagingFile = existingStageFile,
                        opaqueRemoteName = opaqueName,
                        encryptedSizeBytes = actualLength,
                        encryptedChecksum = resolvedChecksum,
                        plaintextSizeBytes = header.plaintextSize,
                        envelope = envelope,
                        envelopeJson = transfer.encryptedMetadata
                    )
                }
            } catch (_: Exception) {
                // Staging file is invalid or incomplete; delete and re-stage cleanly
            }
        }

        // Remove any partial or invalid staging file before re-creating
        SecureFileCleanup.cleanupTransferStaging(context, transfer.id, transfer.encryptedStagePath)

        val stagingResult = streamFileCrypto.encryptUriToStagingFile(
            context = context,
            sourceUri = sourceUri,
            transferId = transfer.id,
            keyMaterial = keyMaterial,
            existingOpaqueRemoteName = transfer.opaqueRemoteName,
            checkCancelled = {
                if (ActiveTransferSignalRegistry.currentSignal(transfer.id) == ActiveTransferSignal.CANCEL) {
                    throw TransferInterruptedException(TransferOutcome.Cancelled)
                }
                if (ActiveTransferSignalRegistry.currentSignal(transfer.id) == ActiveTransferSignal.PAUSE) {
                    throw TransferInterruptedException(TransferOutcome.Paused)
                }
            }
        )

        val originalName = transfer.fileName.ifBlank { "file" }
        val originalExtension = originalName.substringAfterLast('.', "").lowercase(Locale.US)
        val originalMimeType = resolveSourceMimeType(sourceUri, originalName)
        val now = System.currentTimeMillis()
        val plaintextMetadata = PlaintextFileMetadata(
            version = CryptoConstants.METADATA_VERSION_V1,
            originalName = originalName,
            originalMimeType = originalMimeType,
            originalExtension = originalExtension,
            folderId = transfer.parentFolderId ?: transfer.remotePath,
            relativePath = null,
            plaintextSizeBytes = stagingResult.plaintextSizeBytes,
            plaintextChecksum = stagingResult.plaintextSha256,
            createdAt = transfer.createdAt.takeIf { it > 0L } ?: now,
            modifiedAt = resolveSourceLastModified(sourceUri, now)
        )

        val envelope = metadataCodec.encryptMetadata(plaintextMetadata, keyMaterial)
        val envelopeJson = metadataCodec.serializeEnvelopeToJson(envelope)

        transfers.saveEncryptionMetadata(
            id = transfer.id,
            isEncrypted = true,
            encryptionFormatVersion = CryptoConstants.FORMAT_VERSION_V1,
            encryptionKeyId = keyMaterial.keyId,
            encryptedMetadata = envelopeJson,
            encryptedSizeBytes = stagingResult.encryptedSizeBytes,
            encryptedChecksum = stagingResult.encryptedSha256,
            opaqueRemoteName = stagingResult.opaqueRemoteName,
            encryptedStagePath = stagingResult.stagingFile.absolutePath,
            plaintextSizeBytes = stagingResult.plaintextSizeBytes,
            originalMetadataAvailable = true
        )

        inFlightPlaintextHashes[transfer.id] = stagingResult.plaintextSha256

        return PreparedEncryptedUpload(
            stagingFile = stagingResult.stagingFile,
            opaqueRemoteName = stagingResult.opaqueRemoteName,
            encryptedSizeBytes = stagingResult.encryptedSizeBytes,
            encryptedChecksum = stagingResult.encryptedSha256,
            plaintextSizeBytes = stagingResult.plaintextSizeBytes,
            envelope = envelope,
            envelopeJson = envelopeJson
        )
    }

    private suspend fun download(
        transfer: LocalTransfer,
        leaseOwner: String,
        onProgress: suspend (Long, Long, Long, Long?) -> Unit
    ): TransferOutcome {
        val remoteId = transfer.remoteId ?: transfer.fileId
            ?: return TransferOutcome.Permanent("REMOTE_ID_MISSING", "No remote file ID was saved")
        val destination = transfer.localUri ?: transfer.localPath
            ?: return TransferOutcome.Permanent("DESTINATION_MISSING", "No local destination URI was saved")

        val cachedCloudFile = database.cloudFileDao().getFileById(remoteId)
        val isKnownEncrypted = transfer.isEncrypted || cachedCloudFile?.isEncrypted == true
        val expectedKeyId = transfer.encryptionKeyId ?: cachedCloudFile?.encryptionKeyId

        val accountType = transfer.providerType
            ?: database.accountDao().getAccountById(transfer.accountId)?.accountType
            ?: "cloudyte"
        val provider = providers.forAccountType(accountType)

        val uri = Uri.parse(destination)
        val isContentUri = uri.scheme == "content"
        val targetFile: File? = if (isContentUri) {
            null
        } else {
            val path = if (uri.scheme == "file") uri.path else destination
            if (path.isNullOrBlank()) {
                return TransferOutcome.Permanent("DESTINATION_UNAVAILABLE", "Invalid destination path")
            }
            File(path).also { it.parentFile?.mkdirs() }
        }

        val partFile = resolvePartFileForDestination(transfer.id, destination, isKnownEncrypted)
            ?: return TransferOutcome.Permanent("DESTINATION_UNAVAILABLE", "Could not allocate temporary download file")
        partFile.parentFile?.mkdirs()

        val supportsResume = provider.capabilities.supportsResumableDownload
        if (!supportsResume && partFile.exists()) {
            partFile.delete()
        }

        val expectedEncryptedOrRawTotal = transfer.encryptedSizeBytes
            ?: cachedCloudFile?.encryptedSizeBytes
            ?: transfer.totalBytes

        val maxAttempts = 1 + MAX_INLINE_DOWNLOAD_IO_RETRIES
        var lastIoError: IOException? = null
        for (attempt in 1..maxAttempts) {
            currentCoroutineContext().ensureActive()
            checkInterruptedOutcome(transfer.id)?.let { return it }
            try {
                return downloadAttempt(
                    transfer = transfer,
                    leaseOwner = leaseOwner,
                    remoteId = remoteId,
                    expectedEncryptedOrRawTotal = expectedEncryptedOrRawTotal,
                    provider = provider,
                    uri = uri,
                    isContentUri = isContentUri,
                    targetFile = targetFile,
                    partFile = partFile,
                    supportsResume = supportsResume,
                    isKnownEncrypted = isKnownEncrypted,
                    expectedKeyId = expectedKeyId,
                    onProgress = onProgress
                )
            } catch (ioError: IOException) {
                lastIoError = ioError
                checkInterruptedOutcome(transfer.id)?.let { return it }
                val canRetryInline = attempt < maxAttempts &&
                    isTransientNetworkAbort(ioError) &&
                    (supportsResume || partFile.length() == 0L)
                if (!canRetryInline) {
                    throw ioError
                }
                val delayMs = inlineIoRetryDelayMs(attempt)
                if (delayMs > 0L) {
                    kotlinx.coroutines.delay(delayMs)
                }
            }
        }
        throw lastIoError ?: IOException("Download interrupted")
    }

    private suspend fun downloadAttempt(
        transfer: LocalTransfer,
        leaseOwner: String,
        remoteId: String,
        expectedEncryptedOrRawTotal: Long,
        provider: com.cloudyte.app.data.providers.CloudProvider,
        uri: Uri,
        isContentUri: Boolean,
        targetFile: File?,
        partFile: File,
        supportsResume: Boolean,
        isKnownEncrypted: Boolean,
        expectedKeyId: String?,
        onProgress: suspend (Long, Long, Long, Long?) -> Unit
    ): TransferOutcome {
        var existingOffset = if (supportsResume && partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
        var rangeHeader = if (existingOffset > 0L) "bytes=$existingOffset-" else null

        var response: Response<ResponseBody> = provider.downloadFile(
            accountId = transfer.accountId,
            fileId = remoteId,
            range = rangeHeader
        )

        if (response.code() == 416) {
            val contentRangeTotal = parseContentRangeTotal(response.headers()["Content-Range"])
            runCatching { response.errorBody()?.close() }
            runCatching { response.body()?.close() }
            val knownTotal = contentRangeTotal?.takeIf { it > 0L }
                ?: expectedEncryptedOrRawTotal.takeIf { it > 0L }
            if (existingOffset > 0L && knownTotal != null && existingOffset == knownTotal) {
                finalizeDownloadedPartFile(
                    transfer = transfer,
                    partFile = partFile,
                    targetFile = targetFile,
                    uri = uri,
                    isContentUri = isContentUri,
                    isKnownEncrypted = isKnownEncrypted,
                    expectedKeyId = expectedKeyId
                )
                return TransferOutcome.Completed
            }
            if (partFile.exists()) {
                partFile.delete()
            }
            existingOffset = 0L
            rangeHeader = null
            transfers.updateResumableProgressOwned(transfer.id, leaseOwner, 0L, 0)
            response = provider.downloadFile(
                accountId = transfer.accountId,
                fileId = remoteId,
                range = null
            )
        }

        if (!response.isSuccessful) {
            val retryAfterSec = UploadHelper.parseRetryAfterSeconds(response.headers())
            val rawError = response.errorBody()?.string()
            val code = response.code()
            val message = ApiClient.parseError(rawError, code)
            if (code == 416) {
                if (partFile.exists()) partFile.delete()
                return TransferOutcome.Retryable("HTTP_416", message, httpStatus = 416)
            }
            return mapHttpOutcome(code, message, retryAfterSeconds = retryAfterSec)
        }

        var body = response.body()
            ?: return TransferOutcome.Retryable("EMPTY_DOWNLOAD_BODY", "Server returned empty download stream")

        var isPartialContent = response.code() == 206 && existingOffset > 0L
        var contentRangeTotal = parseContentRangeTotal(response.headers()["Content-Range"])
        val maxKnownRemoteTotal = contentRangeTotal?.takeIf { it > 0L }
            ?: expectedEncryptedOrRawTotal.takeIf { it > 0L }

        if (isPartialContent && maxKnownRemoteTotal != null && existingOffset > maxKnownRemoteTotal) {
            runCatching { body.close() }
            SecureFileCleanup.deleteFileSafely(partFile)
            existingOffset = 0L
            rangeHeader = null
            transfers.updateResumableProgressOwned(transfer.id, leaseOwner, 0L, 0)
            response = provider.downloadFile(
                accountId = transfer.accountId,
                fileId = remoteId,
                range = null
            )
            if (!response.isSuccessful) {
                val retryAfterSec = UploadHelper.parseRetryAfterSeconds(response.headers())
                val rawError = response.errorBody()?.string()
                val code = response.code()
                return mapHttpOutcome(code, ApiClient.parseError(rawError, code), retryAfterSeconds = retryAfterSec)
            }
            body = response.body()
                ?: return TransferOutcome.Retryable("EMPTY_DOWNLOAD_BODY", "Server returned empty download stream")
            isPartialContent = false
            contentRangeTotal = parseContentRangeTotal(response.headers()["Content-Range"])
        }

        val startOffset = if (isPartialContent) existingOffset else 0L
        if (!isPartialContent && partFile.exists() && existingOffset > 0L) {
            partFile.delete()
        }

        val contentLength = body.contentLength()
        val authoritativeExpectedTotal: Long? = when {
            contentRangeTotal != null && contentRangeTotal > 0L -> contentRangeTotal
            contentLength >= 0L -> startOffset + contentLength
            else -> null
        }
        val expectedTotal = authoritativeExpectedTotal
            ?: expectedEncryptedOrRawTotal.takeIf { it > 0L }
            ?: 0L

        val chunkSize = (transfer.chunkSize.takeIf { it > 0L } ?: (256L * 1024L)).coerceAtLeast(64L * 1024L)
        var lastCheckpointedIndex = if (chunkSize > 0L) (startOffset / chunkSize).toInt() else 0
        if (startOffset > 0L) {
            transfers.updateResumableProgressOwned(transfer.id, leaseOwner, startOffset, lastCheckpointedIndex)
        }

        body.use { responseBody ->
            responseBody.byteStream().use { input ->
                FileOutputStream(partFile, isPartialContent).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = startOffset
                    val progressCalculator = TransferProgressCalculator()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        checkInterruptedOutcomeInLoop(transfer.id)?.let { outcome ->
                            out.flush()
                            if (outcome == TransferOutcome.Cancelled) {
                                partFile.delete()
                            }
                            throw TransferInterruptedException(outcome)
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        copied += count
                        val effectiveProgressTotal = maxOf(expectedTotal, copied)
                        val currentChunkIndex = ((copied + chunkSize - 1L) / chunkSize).toInt()
                        val metrics = progressCalculator.update(copied, effectiveProgressTotal)
                        onProgress(copied, effectiveProgressTotal, metrics.bytesPerSecond, metrics.etaSeconds)
                        if (currentChunkIndex != lastCheckpointedIndex || (effectiveProgressTotal > 0L && copied >= effectiveProgressTotal)) {
                            lastCheckpointedIndex = currentChunkIndex
                            if (!transfers.updateResumableProgressOwned(transfer.id, leaseOwner, copied, currentChunkIndex)) {
                                checkInterruptedOutcome(transfer.id)?.let { throw TransferInterruptedException(it) }
                                throw CancellationException("Transfer lease lost before download progress checkpoint")
                            }
                        }
                    }
                    out.flush()
                    runCatching { out.fd.sync() }
                    if (authoritativeExpectedTotal != null && copied < authoritativeExpectedTotal) {
                        throw IOException("Download ended before the expected byte count ($copied / $authoritativeExpectedTotal)")
                    }
                    if (copied == 0L && expectedTotal > 0L) {
                        throw IOException("Download returned 0 bytes (expected $expectedTotal)")
                    }
                    if (copied > 0L && copied != expectedTotal) {
                        val metrics = progressCalculator.update(copied, copied)
                        onProgress(copied, copied, metrics.bytesPerSecond, 0L)
                    }
                }
            }
        }

        finalizeDownloadedPartFile(
            transfer = transfer,
            partFile = partFile,
            targetFile = targetFile,
            uri = uri,
            isContentUri = isContentUri,
            isKnownEncrypted = isKnownEncrypted,
            expectedKeyId = expectedKeyId
        )
        if (transfer.id.startsWith("offline:")) {
            com.cloudyte.app.api.OfflineFileManager.markDownloaded(remoteId)
        }
        return TransferOutcome.Completed
    }

    private suspend fun finalizeDownloadedPartFile(
        transfer: LocalTransfer,
        partFile: File,
        targetFile: File?,
        uri: Uri,
        isContentUri: Boolean,
        isKnownEncrypted: Boolean,
        expectedKeyId: String?
    ) {
        val hasCyteHeader = streamFileCrypto.hasCyteMagic(partFile)
        val shouldDecrypt = isKnownEncrypted || hasCyteHeader

        if (!shouldDecrypt) {
            val expectedChecksum = transfer.checksum?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedChecksum != null) {
                val actualChecksum = ResumableTransfer.sha256(partFile)
                if (!actualChecksum.equals(expectedChecksum, ignoreCase = true)) {
                    SecureFileCleanup.deleteFileSafely(partFile)
                    throw PlaintextChecksumMismatchException(
                        "Downloaded file checksum mismatch (expected $expectedChecksum, got $actualChecksum)"
                    )
                }
            }
            commitPartFile(partFile, targetFile, uri, isContentUri)
            return
        }

        val plaintextTempFile = SecureFileCleanup.getPlaintextDownloadTempFile(context, transfer.id)
        var keyMaterial: ContentKeyMaterial? = null
        try {
            val header = streamFileCrypto.validateEncryptedFile(partFile, expectedKeyId = expectedKeyId)
            keyMaterial = contentKeyProvider.getContentKeyForDecryption(expectedKeyId ?: header.keyId)

            streamFileCrypto.decryptEncryptedFileToPlaintext(
                encryptedFile = partFile,
                destinationTempFile = plaintextTempFile,
                keyMaterial = keyMaterial,
                checkCancelled = {
                    if (ActiveTransferSignalRegistry.currentSignal(transfer.id) == ActiveTransferSignal.CANCEL) {
                        throw TransferInterruptedException(TransferOutcome.Cancelled)
                    }
                    if (ActiveTransferSignalRegistry.currentSignal(transfer.id) == ActiveTransferSignal.PAUSE) {
                        throw TransferInterruptedException(TransferOutcome.Paused)
                    }
                }
            )

            val isOfflineVaultDest = !isContentUri && targetFile != null &&
                targetFile.absolutePath.contains("offline_vault")

            if (isOfflineVaultDest && shouldEncryptOfflineFiles()) {
                // Keep offline vault file encrypted at rest (CYTE1 format) after verifying all GCM tags
                SecureFileCleanup.deleteFileSafely(plaintextTempFile)
                commitPartFile(partFile, targetFile, uri, isContentUri = false)
            } else {
                // Commit verified plaintext to destination and delete both encrypted part and temp plaintext
                commitPartFile(plaintextTempFile, targetFile, uri, isContentUri)
                SecureFileCleanup.deleteFileSafely(partFile)
                SecureFileCleanup.deleteFileSafely(plaintextTempFile)
            }
        } catch (t: Throwable) {
            SecureFileCleanup.deleteFileSafely(plaintextTempFile)
            if (t is CryptoException) {
                SecureFileCleanup.deleteFileSafely(partFile)
            }
            throw t
        } finally {
            keyMaterial?.destroy()
        }
    }

    private fun resolvePartFileForDestination(
        transferId: String,
        destination: String,
        isEncrypted: Boolean = false
    ): File? {
        if (isEncrypted) {
            val safeId = transferId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return SecureFileCleanup.getEncryptedDownloadPartFile(context, safeId)
        }
        val uri = Uri.parse(destination)
        return if (uri.scheme == "content") {
            val stagingDir = SecureFileCleanup.getDownloadStagingDir(context)
            val safeId = transferId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            File(stagingDir, "$safeId.part")
        } else {
            val path = if (uri.scheme == "file") uri.path else destination
            if (path.isNullOrBlank()) return null
            val target = File(path)
            File(target.parentFile ?: context.cacheDir, "${target.name}.part")
        }
    }

    internal fun commitPartFile(partFile: File, targetFile: File?, uri: Uri, isContentUri: Boolean) {
        if (isContentUri) {
            val output = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw FileNotFoundException("Could not open destination URI: $uri")
            partFile.inputStream().use { input ->
                output.use { out ->
                    input.copyTo(out)
                    out.flush()
                }
            }
            partFile.delete()
        } else {
            val destinationFile = targetFile
                ?: throw IllegalArgumentException("Missing destination file")
            if (!partFile.exists() || !partFile.isFile) {
                throw IOException("Temporary download file is missing before commit")
            }
            destinationFile.parentFile?.mkdirs()
            if (!destinationFile.exists() && partFile.renameTo(destinationFile)) {
                return
            }
            val parentDir = destinationFile.parentFile ?: context.cacheDir
            val token = java.util.UUID.randomUUID().toString()
            val stageFile = File(parentDir, ".${destinationFile.name}.$token.commit.tmp")
            val backupFile = File(parentDir, ".${destinationFile.name}.$token.commit.bak")
            var movedPartToStage = false
            try {
                if (partFile.parentFile == parentDir && partFile.renameTo(stageFile)) {
                    movedPartToStage = true
                } else {
                    partFile.copyTo(stageFile, overwrite = true)
                }
                if (destinationFile.exists()) {
                    if (!destinationFile.renameTo(backupFile)) {
                        stageFile.copyTo(destinationFile, overwrite = true)
                        stageFile.delete()
                        if (partFile.exists()) partFile.delete()
                        return
                    }
                }
                if (!stageFile.renameTo(destinationFile)) {
                    stageFile.copyTo(destinationFile, overwrite = true)
                    stageFile.delete()
                }
                if (backupFile.exists()) {
                    backupFile.delete()
                }
                if (partFile.exists()) {
                    partFile.delete()
                }
            } catch (err: Throwable) {
                if (stageFile.exists()) {
                    if (movedPartToStage && !partFile.exists()) {
                        stageFile.renameTo(partFile)
                    }
                    stageFile.delete()
                }
                if (backupFile.exists()) {
                    if (!destinationFile.exists() || destinationFile.delete()) {
                        backupFile.renameTo(destinationFile)
                    }
                }
                throw err
            }
        }
    }

    private class PlaintextChecksumMismatchException(message: String) : IOException(message)

    private fun mapUploadResultOutcome(result: UploadResult): TransferOutcome {
        val retryAtFromHeader = result.retryAfterSeconds?.takeIf { it > 0L }?.let {
            System.currentTimeMillis() + it * 1000L
        }
        return when {
            result.isSuccess -> TransferOutcome.Completed
            result.isIoError -> {
                val msg = result.errorMessage ?: "Network interrupted"
                if (!isNetworkConnected()) {
                    TransferOutcome.WaitingForNetwork("NETWORK_IO", msg)
                } else {
                    TransferOutcome.Retryable("NETWORK_IO", msg, retryAt = retryAtFromHeader)
                }
            }
            result.statusCode == 401 -> TransferOutcome.WaitingForAuth("AUTH_REQUIRED", result.errorMessage ?: "Authentication required")
            result.serverRetryable == true || (result.errorCode != null && result.errorCode in UploadResult.RETRYABLE_ERROR_CODES) ->
                TransferOutcome.Retryable(
                    result.errorCode ?: "UPLOAD_RETRYABLE",
                    result.errorMessage ?: "Upload failed",
                    retryAt = retryAtFromHeader,
                    httpStatus = result.statusCode.takeIf { it > 0 }
                )
            result.serverRetryable == false ->
                TransferOutcome.Permanent(
                    result.errorCode ?: "UPLOAD_FAILED",
                    result.errorMessage ?: "Upload permanently failed",
                    httpStatus = result.statusCode.takeIf { it > 0 }
                )
            result.statusCode > 0 -> mapHttpOutcome(
                statusCode = result.statusCode,
                message = result.errorMessage ?: "Upload failed",
                serverCode = result.errorCode,
                retryAfterSeconds = result.retryAfterSeconds
            )
            isExplicitlyUnrecoverableMessage(result.errorMessage) ->
                TransferOutcome.Permanent(result.errorCode ?: "UPLOAD_FAILED", result.errorMessage ?: "Upload permanently failed")
            else -> TransferOutcome.Retryable(result.errorCode ?: "UPLOAD_RETRYABLE", result.errorMessage ?: "Upload failed", retryAt = retryAtFromHeader)
        }
    }

    private fun mapCryptoOutcome(transfer: LocalTransfer, error: CryptoException): TransferOutcome {
        if (transfer.direction != TransferDirection.DOWNLOAD.name) {
            SecureFileCleanup.cleanupTransferStaging(context, transfer.id, transfer.encryptedStagePath)
        } else {
            SecureFileCleanup.cleanupDownloadTemp(context, transfer.id, removePartFile = true)
        }
        val code = when (error) {
            is KeyUnavailableException, is KeyUnwrapException -> "KEY_UNAVAILABLE"
            is WrongKeyIdException -> "WRONG_KEY_ID"
            is UnsupportedEncryptionVersionException -> "UNSUPPORTED_ENCRYPTION_VERSION"
            is InvalidEncryptedHeaderException -> "INVALID_ENCRYPTED_HEADER"
            is FrameAuthenticationException -> "FRAME_AUTH_FAILED"
            is MetadataDecryptionException -> "METADATA_DECRYPTION_FAILED"
            is CorruptedCiphertextException -> "CORRUPTED_CIPHERTEXT"
            else -> "CRYPTO_ERROR"
        }
        return TransferOutcome.Permanent(code, error.message ?: "Encryption/decryption failed")
    }

    private fun resolveSourceMimeType(uri: Uri, fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotBlank()) {
            val fromExt = runCatching {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }.getOrNull()
            if (!fromExt.isNullOrBlank()) return fromExt
        }
        if (uri.scheme == "content") {
            val fromResolver = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            if (!fromResolver.isNullOrBlank()) return fromResolver
        }
        return "application/octet-stream"
    }

    private fun resolveSourceLastModified(uri: Uri, fallback: Long): Long {
        if (uri.scheme == "file" || uri.scheme.isNullOrBlank()) {
            val path = if (uri.scheme == "file") uri.path.orEmpty() else uri.toString()
            val file = File(path)
            if (file.isFile && file.lastModified() > 0L) return file.lastModified()
        }
        return fallback
    }

    private fun parseContentRangeTotal(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slashIndex = contentRange.lastIndexOf('/')
        if (slashIndex < 0 || slashIndex == contentRange.lastIndex) return null
        val totalPart = contentRange.substring(slashIndex + 1).trim()
        if (totalPart == "*") return null
        return totalPart.toLongOrNull()
    }

    private suspend fun checkInterruptedOutcomeInLoop(transferId: String): TransferOutcome? {
        when (ActiveTransferSignalRegistry.currentSignal(transferId)) {
            ActiveTransferSignal.CANCEL -> return TransferOutcome.Cancelled
            ActiveTransferSignal.PAUSE -> return TransferOutcome.Paused
            null -> Unit
        }
        val now = System.currentTimeMillis()
        val lastChecked = lastInterruptionDbCheckMs[transferId] ?: 0L
        if (lastChecked > 0L && now >= lastChecked && (now - lastChecked) < 250L) {
            return null
        }
        lastInterruptionDbCheckMs[transferId] = now
        return checkInterruptedOutcome(transferId)
    }

    private suspend fun checkInterruptedOutcome(transferId: String): TransferOutcome? {
        when (ActiveTransferSignalRegistry.currentSignal(transferId)) {
            ActiveTransferSignal.CANCEL -> return TransferOutcome.Cancelled
            ActiveTransferSignal.PAUSE -> return TransferOutcome.Paused
            null -> Unit
        }
        val row = database.transferDao().getById(transferId) ?: return null
        return when {
            row.state in setOf(TransferState.CANCELLING.name, TransferState.CANCELLED.name) ||
                row.status == "CANCELLED" -> TransferOutcome.Cancelled
            row.state in setOf(TransferState.PAUSING.name, TransferState.PAUSED.name) ||
                row.status == "PAUSED" -> TransferOutcome.Paused
            else -> null
        }
    }

    private fun mapHttpOutcome(
        statusCode: Int,
        message: String,
        serverCode: String? = null,
        retryAfterSeconds: Long? = null
    ): TransferOutcome {
        val retryAtFromHeader = retryAfterSeconds?.takeIf { it > 0L }?.let {
            System.currentTimeMillis() + it * 1000L
        }
        if (statusCode == 507 || serverCode == "INSUFFICIENT_STORAGE" || message.contains("quota", ignoreCase = true)) {
            return TransferOutcome.Permanent(serverCode ?: "QUOTA_EXCEEDED", message, httpStatus = statusCode)
        }
        if (serverCode != null && serverCode in UploadResult.RETRYABLE_ERROR_CODES) {
            return TransferOutcome.Retryable(serverCode, message, retryAt = retryAtFromHeader, httpStatus = statusCode)
        }
        return when (val mapped = TransferErrorMapper.fromHttp(statusCode)) {
            is TransferError.Authentication -> TransferOutcome.WaitingForAuth(serverCode ?: mapped.code, message)
            is TransferError.Network -> TransferOutcome.WaitingForNetwork(serverCode ?: mapped.code, message)
            is TransferError.Permission, is TransferError.InvalidRequest, is TransferError.Storage ->
                TransferOutcome.Permanent(serverCode ?: mapped.code, message, httpStatus = statusCode)
            else -> if (statusCode in UploadResult.PERMANENT_HTTP_CODES) {
                TransferOutcome.Permanent(serverCode ?: mapped.code, message, httpStatus = statusCode)
            } else {
                TransferOutcome.Retryable(serverCode ?: mapped.code, message, retryAt = retryAtFromHeader, httpStatus = statusCode)
            }
        }
    }

    private fun isTransientNetworkAbort(error: IOException): Boolean {
        if (error is PlaintextChecksumMismatchException || isExplicitlyUnrecoverableIo(error)) {
            return false
        }
        var cur: Throwable? = error
        while (cur != null) {
            when (cur) {
                is java.net.SocketException,
                is java.net.SocketTimeoutException,
                is java.io.InterruptedIOException,
                is java.io.EOFException,
                is java.net.ProtocolException,
                is java.net.UnknownHostException,
                is javax.net.ssl.SSLException -> return true
            }
            val msg = cur.message.orEmpty()
            if (msg.contains("connection abort", ignoreCase = true) ||
                msg.contains("connection reset", ignoreCase = true) ||
                msg.contains("broken pipe", ignoreCase = true) ||
                msg.contains("unexpected end of stream", ignoreCase = true) ||
                msg.contains("ended before the expected byte count", ignoreCase = true) ||
                msg.contains("stream was reset", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun isExplicitlyUnrecoverableIo(error: IOException): Boolean {
        val msg = error.message.orEmpty()
        return error is FileNotFoundException ||
            error is CryptoException ||
            msg.contains("Cannot open local file stream", ignoreCase = true) ||
            msg.contains("File size is required", ignoreCase = true) ||
            msg.contains("No such file or directory", ignoreCase = true)
    }

    private fun isExplicitlyUnrecoverableException(error: Exception): Boolean {
        return error is UnsupportedProviderOperation ||
            error is CryptoException ||
            error is IllegalArgumentException ||
            error is SecurityException ||
            error is FileNotFoundException ||
            isExplicitlyUnrecoverableMessage(error.message)
    }

    private fun isExplicitlyUnrecoverableMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("Cannot open local file stream", ignoreCase = true) ||
            message.contains("File size is required", ignoreCase = true) ||
            message.contains("quota exceeded", ignoreCase = true) ||
            message.contains("insufficient storage", ignoreCase = true)
    }

    private fun resolveSize(uri: Uri, declared: Long): Long {
        if (declared > 0L) return declared
        if (uri.scheme == "file" || uri.scheme.isNullOrBlank()) {
            val path = if (uri.scheme == "file") uri.path.orEmpty() else uri.toString()
            val file = File(path)
            return if (file.isFile) file.length() else -1L
        }
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && !cursor.isNull(index)) {
                    val queried = cursor.getLong(index)
                    if (queried >= 0L) return queried
                }
            }
        }
        val fdLength = try { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }
        catch (_: Exception) { -1L }
        if (fdLength >= 0L) return fdLength
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                var count = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    count += n
                }
                count
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    companion object {
        private const val MAX_INLINE_DOWNLOAD_IO_RETRIES = 3
        private const val MAX_DELETE_VERIFY_HASH_BYTES = 512L * 1024L * 1024L
    }
}
