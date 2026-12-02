package com.heronikostudios.metajammer.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.heronikostudios.metajammer.R
import com.heronikostudios.metajammer.data.FileRepository
import com.heronikostudios.metajammer.data.MetadataRepository
import com.heronikostudios.metajammer.data.SettingsRepository
import com.heronikostudios.metajammer.domain.model.FolderStructure
import com.heronikostudios.metajammer.domain.model.MetadataReplacementPlan
import com.heronikostudios.metajammer.domain.model.ProcessedFileLog
import com.heronikostudios.metajammer.domain.model.ProcessingMode
import com.heronikostudios.metajammer.domain.model.SharedInputOutputAction
import com.heronikostudios.metajammer.domain.model.ThumbnailHandling
import com.heronikostudios.metajammer.util.SanitizationUtils
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import androidx.core.net.toUri
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

class MetadataProcessingWorker(
    context: Context,
    parameters: WorkerParameters
) : CoroutineWorker(context, parameters) {

    private val fileRepository = FileRepository(applicationContext)
    private val settingsRepository = SettingsRepository(applicationContext)
    private val metadataRepository = MetadataRepository(fileRepository)

    companion object {
        const val KEY_INPUT_URIS = "input_uris"
        const val KEY_MODE = "mode"
        const val KEY_KEEP_ORIENTATION = "keep_orientation"
        const val KEY_THUMBNAIL_HANDLING = "thumbnail_handling"
        const val KEY_PLANS_FILE_PATH = "plans_file_path"
        const val KEY_FOLDER_STRUCTURE = "folder_structure"
        const val KEY_USE_SUBFOLDERS_IN_UNIFIED = "use_subfolders_in_unified"
        const val KEY_UNIFIED_SAVING_PATH = "unified_saving_path"
        const val KEY_PICTURES_SAVING_PATH = "pictures_saving_path"
        const val KEY_MUSIC_SAVING_PATH = "music_saving_path"
        const val KEY_MOVIES_SAVING_PATH = "movies_saving_path"
        const val KEY_DOCUMENTS_SAVING_PATH = "documents_saving_path"
        const val KEY_DEFAULT_PREFIX = "default_prefix"
        const val KEY_DEFAULT_SUFFIX = "default_suffix"
        const val KEY_USE_RANDOM_NAMES = "use_random_names"
        const val KEY_STRIP_GPS = "strip_gps"
        const val KEY_STRIP_DEVICE_MODEL = "strip_device_model"
        const val KEY_STRIP_DATE_TIME = "strip_date_time"
        const val KEY_STRIP_CAMERA_SETTINGS = "strip_camera_settings"
        const val KEY_STRIP_COMMENTS = "strip_comments"
        const val KEY_STRIP_PDF_ANNOTATIONS = "strip_pdf_annotations"
        const val KEY_STRIP_PDF_COMMENTS = "strip_pdf_comments"
        const val KEY_PRESERVE_JPEG_JFIF = "preserve_jpeg_jfif"
        const val KEY_OUTPUT_ACTION = "output_action"
        const val KEY_SHARED_CUSTOM_PATH = "shared_custom_path"
        const val KEY_SHARE_DIR_PATH = "share_dir_path"
        const val KEY_SHARE_MIME_TYPE = "share_mime_type"

        @Deprecated("Use specific saving paths", ReplaceWith("KEY_UNIFIED_SAVING_PATH"))
        const val KEY_SAVING_PATH = "saving_path"

        const val CHANNEL_ID = "metadata_processing"
        const val NOTIFICATION_ID = 1001
        
        private const val MAX_CONCURRENT_JOBS = 3
    }

    override suspend fun doWork(): Result = coroutineScope {
        val inputUriStrings = inputData.getNullableStringArray(KEY_INPUT_URIS)?.filterNotNull()?.toTypedArray() ?: return@coroutineScope Result.failure()
        val modeString = inputData.getString(KEY_MODE) ?: return@coroutineScope Result.failure()
        val keepOrientation = inputData.getBoolean(KEY_KEEP_ORIENTATION, true)
        val thumbnailHandlingString = inputData.getString(KEY_THUMBNAIL_HANDLING) ?: ThumbnailHandling.REMOVE.name
        val plansFilePath = inputData.getString(KEY_PLANS_FILE_PATH)
        
        val folderStructure = FolderStructure.valueOf(inputData.getString(KEY_FOLDER_STRUCTURE) ?: FolderStructure.UNIFIED.name)
        val useSubfoldersInUnified = inputData.getBoolean(KEY_USE_SUBFOLDERS_IN_UNIFIED, true)
        val unifiedSavingPath = inputData.getString(KEY_UNIFIED_SAVING_PATH)
        val picturesSavingPath = inputData.getString(KEY_PICTURES_SAVING_PATH)
        val musicSavingPath = inputData.getString(KEY_MUSIC_SAVING_PATH)
        val moviesSavingPath = inputData.getString(KEY_MOVIES_SAVING_PATH)
        val documentsSavingPath = inputData.getString(KEY_DOCUMENTS_SAVING_PATH)

        val defaultPrefix = inputData.getString(KEY_DEFAULT_PREFIX) ?: ""
        val defaultSuffix = inputData.getString(KEY_DEFAULT_SUFFIX) ?: "_processed"
        val useRandomNames = inputData.getBoolean(KEY_USE_RANDOM_NAMES, false)
        val stripGps = inputData.getBoolean(KEY_STRIP_GPS, true)
        val stripDeviceModel = inputData.getBoolean(KEY_STRIP_DEVICE_MODEL, true)
        val stripDateTime = inputData.getBoolean(KEY_STRIP_DATE_TIME, true)
        val stripCameraSettings = inputData.getBoolean(KEY_STRIP_CAMERA_SETTINGS, true)
        val stripComments = inputData.getBoolean(KEY_STRIP_COMMENTS, true)
        val stripPdfAnnotations = inputData.getBoolean(KEY_STRIP_PDF_ANNOTATIONS, true)
        val stripPdfComments = inputData.getBoolean(KEY_STRIP_PDF_COMMENTS, true)
        val preserveJpegJfif = inputData.getBoolean(KEY_PRESERVE_JPEG_JFIF, true)
        val outputAction = runCatching {
            SharedInputOutputAction.valueOf(
                inputData.getString(KEY_OUTPUT_ACTION) ?: SharedInputOutputAction.SAVE_TO_DEFAULT_FOLDER.name
            )
        }.getOrDefault(SharedInputOutputAction.SAVE_TO_DEFAULT_FOLDER)
        val sharedCustomPath = inputData.getString(KEY_SHARED_CUSTOM_PATH)

        val customTreeUri = if (outputAction == SharedInputOutputAction.SAVE_TO_SHARED_FOLDER) {
            if (sharedCustomPath.isNullOrBlank()) {
                return@coroutineScope Result.failure(workDataOf("error" to "No shared-files folder configured"))
            }
            sharedCustomPath.toUri()
        } else null

        val mode = ProcessingMode.valueOf(modeString)
        val thumbnailHandling = ThumbnailHandling.valueOf(thumbnailHandlingString)

        val plans: Map<String, MetadataReplacementPlan> = if (plansFilePath != null) {
            runCatching {
                val file = File(plansFilePath)
                val cacheDir = applicationContext.cacheDir
                
                // Security check: ensure the plans file is within the app's cache directory
                // and it's not a symlink pointing elsewhere.
                if (file.canonicalPath.startsWith(cacheDir.canonicalPath)) {
                    val json = file.readText()
                    Json.decodeFromString<Map<String, MetadataReplacementPlan>>(json)
                } else {
                    Timber.e("Security Alert: Unauthorized plans file path attempt: %s", plansFilePath)
                    emptyMap()
                }
            }.onFailure {
                Timber.e(it, "Failed to load replacement plans from %s", plansFilePath)
            }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

        runCatching {
            setForeground(createForegroundInfo(inputUriStrings.size))
        }.onFailure {
            Timber.w(it, "Failed to promote worker to foreground service; continuing in background")
        }

        val processedCount = AtomicInteger(0)
        val savedUris = java.util.Collections.synchronizedList(mutableListOf<String>())
        val processedMimeTypes = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val sharedDir = if (outputAction == SharedInputOutputAction.SHARE_TO_ANOTHER_APP) {
            SanitizationUtils.prepareOutgoingShareDir(applicationContext.cacheDir)
        } else null
        val usedShareNames = mutableSetOf<String>()
        val semaphore = Semaphore(MAX_CONCURRENT_JOBS)

        inputUriStrings.map { uriString ->
            async {
                semaphore.withPermit {
                    val uri = uriString.toUri()
                    val selectedFile = fileRepository.getSelectedFile(uri)
                    val plan = plans[uriString]

                    runCatching {
                        val processedFile = metadataRepository.processFile(
                            selectedFile = selectedFile,
                            mode = mode,
                            keepOrientation = keepOrientation,
                            thumbnailHandling = thumbnailHandling,
                            replacementPlan = plan,
                            stripGps = stripGps,
                            stripDeviceModel = stripDeviceModel,
                            stripDateTime = stripDateTime,
                            stripCameraSettings = stripCameraSettings,
                            stripComments = stripComments,
                            stripPdfAnnotations = stripPdfAnnotations,
                            stripPdfComments = stripPdfComments,
                            preserveJpegJfif = preserveJpegJfif
                        )

                        val displayName = SanitizationUtils.generateOutputName(
                            originalName = selectedFile.displayName,
                            useRandomFileNames = useRandomNames,
                            prefix = defaultPrefix,
                            suffix = defaultSuffix
                        )

                        when (outputAction) {
                            SharedInputOutputAction.SHARE_TO_ANOTHER_APP -> {
                                val movedFile = SanitizationUtils.moveToUniqueShareFile(
                                    sourceFile = processedFile,
                                    sharedDir = sharedDir!!,
                                    desiredName = displayName,
                                    usedNames = usedShareNames
                                )
                                if (movedFile != null) {
                                    processedMimeTypes.add(selectedFile.mimeType)
                                    val currentCount = processedCount.incrementAndGet()
                                    setProgress(workDataOf("progress" to currentCount * 100 / inputUriStrings.size))
                                } else {
                                    runCatching { processedFile.delete() }
                                }
                            }

                            SharedInputOutputAction.SAVE_TO_SHARED_FOLDER -> {
                                val savedUri = fileRepository.saveToCustomFolder(
                                    treeUri = customTreeUri!!,
                                    sourceFile = processedFile,
                                    displayName = displayName,
                                    mimeType = selectedFile.mimeType
                                )
                                savedUri?.let { saved ->
                                    savedUris.add(saved.toString())
                                    settingsRepository.logProcessedFile(
                                        ProcessedFileLog(
                                            uri = saved.toString(),
                                            displayName = displayName,
                                            mimeType = selectedFile.mimeType,
                                            timestamp = System.currentTimeMillis(),
                                            sizeBytes = processedFile.length()
                                        )
                                    )
                                }
                                runCatching { processedFile.delete() }
                                val currentCount = processedCount.incrementAndGet()
                                setProgress(workDataOf("progress" to currentCount * 100 / inputUriStrings.size))
                            }

                            SharedInputOutputAction.SAVE_TO_DEFAULT_FOLDER -> {
                                val (configuredPath, subPath) = if (folderStructure == FolderStructure.UNIFIED) {
                                    val sp = if (useSubfoldersInUnified) {
                                        when {
                                            selectedFile.mimeType?.startsWith("image/") == true -> "Pictures"
                                            selectedFile.mimeType?.startsWith("video/") == true -> "Movies"
                                            selectedFile.mimeType?.startsWith("audio/") == true -> "Music"
                                            else -> "Documents"
                                        }
                                    } else null
                                    unifiedSavingPath to sp
                                } else {
                                    val path = when {
                                        selectedFile.mimeType?.startsWith("image/") == true -> picturesSavingPath
                                        selectedFile.mimeType?.startsWith("video/") == true -> moviesSavingPath
                                        selectedFile.mimeType?.startsWith("audio/") == true -> musicSavingPath
                                        else -> documentsSavingPath
                                    }
                                    path to null
                                }

                                val savedUri = fileRepository.saveToDefaultFolder(
                                    sourceFile = processedFile,
                                    displayName = displayName,
                                    mimeType = selectedFile.mimeType,
                                    configuredPath = configuredPath,
                                    subPath = subPath
                                )

                                savedUri?.let { saved ->
                                    savedUris.add(saved.toString())
                                    settingsRepository.logProcessedFile(
                                        ProcessedFileLog(
                                            uri = saved.toString(),
                                            displayName = displayName,
                                            mimeType = selectedFile.mimeType,
                                            timestamp = System.currentTimeMillis(),
                                            sizeBytes = processedFile.length()
                                        )
                                    )
                                }

                                runCatching { processedFile.delete() }
                                val currentCount = processedCount.incrementAndGet()
                                setProgress(workDataOf("progress" to currentCount * 100 / inputUriStrings.size))
                            }
                        }
                    }.onFailure {
                        Timber.e(it, "Failed to process file: %s", uriString)
                    }
                }
            }
        }.awaitAll()

        val totalProcessed = processedCount.get()

        // Cleanup plans file
        plansFilePath?.let { File(it).delete() }

        if (totalProcessed == 0 && inputUriStrings.isNotEmpty()) {
            if (outputAction != SharedInputOutputAction.SHARE_TO_ANOTHER_APP) {
                showCompletionNotification(0)
            }
            Result.failure(workDataOf("error" to "Failed to process files"))
        } else if (outputAction == SharedInputOutputAction.SHARE_TO_ANOTHER_APP) {
            val firstMime = processedMimeTypes.firstOrNull()
            val shareMimeType = if (firstMime != null && processedMimeTypes.all { it == firstMime }) firstMime else "*/*"
            Result.success(
                workDataOf(
                    KEY_SHARE_DIR_PATH to sharedDir!!.absolutePath,
                    KEY_SHARE_MIME_TYPE to shareMimeType
                )
            )
        } else {
            showCompletionNotification(totalProcessed)
            Result.success(workDataOf("saved_uris" to savedUris.toTypedArray()))
        }
    }

    private fun createForegroundInfo(totalFiles: Int): ForegroundInfo {
        createNotificationChannel()

        val title = applicationContext.getString(R.string.notification_processing_title)
        val content = applicationContext.getString(R.string.notification_processing_message, totalFiles)

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher_foreground) // Use foreground as temporary icon
            .setOngoing(true)
            .setProgress(100, 0, false)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun showCompletionNotification(count: Int) {
        val title = applicationContext.getString(R.string.notification_complete_title)
        val content = applicationContext.getString(R.string.notification_complete_message, count)

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .build()

        try {
            NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID + 1, notification)
        } catch (e: SecurityException) {
            // Permission not granted
            Timber.e(e, "Failed to show completion notification: permission not granted")
        }
    }

    private fun createNotificationChannel() {
        val name = applicationContext.getString(R.string.notification_channel_name)
        val importance = NotificationManager.IMPORTANCE_LOW
        val channel = NotificationChannel(CHANNEL_ID, name, importance)
        val notificationManager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }
}
