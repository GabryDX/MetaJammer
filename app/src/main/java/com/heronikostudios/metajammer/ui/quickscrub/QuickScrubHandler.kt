package com.heronikostudios.metajammer.ui.quickscrub

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.work.Data
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.heronikostudios.metajammer.data.FileRepository
import com.heronikostudios.metajammer.data.MetadataRepository
import com.heronikostudios.metajammer.data.SettingsRepository
import com.heronikostudios.metajammer.domain.model.*
import com.heronikostudios.metajammer.domain.usecase.ProcessFileUseCase
import com.heronikostudios.metajammer.domain.usecase.SaveFileUseCase
import com.heronikostudios.metajammer.metadata.MetadataReplacementGenerator
import com.heronikostudios.metajammer.util.SanitizationUtils
import com.heronikostudios.metajammer.worker.MetadataProcessingWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.util.UUID

/**
 * Encapsulates the intent-driven quick scrub workflow: automatically stripping
 * or poisoning incoming shared files and saving or re-sharing them with minimal user interaction.
 */
class QuickScrubHandler(
    private val metadataRepository: MetadataRepository,
    private val processFileUseCase: ProcessFileUseCase,
    private val saveFileUseCase: SaveFileUseCase,
    private val settingsRepository: SettingsRepository,
    private val fileRepository: FileRepository,
    private val workManager: WorkManager,
    private val cacheDir: File,
    private val workEnqueuer: (OneTimeWorkRequest) -> Unit = { workManager.enqueue(it) },
    private val workInfoFlowProvider: (UUID) -> Flow<WorkInfo?> = { workManager.getWorkInfoByIdFlow(it) }
) {

    constructor(context: Context) : this(
        metadataRepository = MetadataRepository(FileRepository(context)),
        processFileUseCase = ProcessFileUseCase(MetadataRepository(FileRepository(context))),
        saveFileUseCase = SaveFileUseCase(FileRepository(context)),
        settingsRepository = SettingsRepository(context),
        fileRepository = FileRepository(context),
        workManager = WorkManager.getInstance(context),
        cacheDir = context.cacheDir
    )

    suspend fun executeQuickScrub(
        files: List<SelectedFile>,
        appSettings: AppSettings,
        onShareFilesReady: (List<File>, String?) -> Unit,
        onStatusMessage: (String) -> Unit
    ) {
        if (files.isEmpty()) {
            onStatusMessage("No shared files received")
            return
        }

        val mode = appSettings.sharedFilesProcessingMode
        val keepOrientation = appSettings.keepImageOrientation

        val replacementPlans = if (mode == ProcessingMode.POISON_METADATA) {
            val useScramble = appSettings.useNearbyScramble
            val preset = appSettings.activeLocationPreset
            val profile = appSettings.poisoningProfile
            withContext(Dispatchers.IO) {
                coroutineScope {
                    files.map { selectedFile ->
                        async {
                            val plan = if (useScramble && preset.id == com.heronikostudios.metajammer.domain.model.LocationPreset.RANDOM.id) {
                                val metadata = metadataRepository.readMetadata(selectedFile)
                                val lat = metadata.find { it.key == "GPSLatitude" }?.value?.toDoubleOrNull()
                                val lon = metadata.find { it.key == "GPSLongitude" }?.value?.toDoubleOrNull()

                                if (lat != null && lon != null) {
                                    MetadataReplacementGenerator.generatePlan(
                                        mimeType = selectedFile.mimeType,
                                        existingLat = lat,
                                        existingLon = lon,
                                        profile = profile,
                                        locationPreset = preset
                                    )
                                } else {
                                    MetadataReplacementGenerator.generatePlan(
                                        mimeType = selectedFile.mimeType,
                                        profile = profile,
                                        locationPreset = preset
                                    )
                                }
                            } else {
                                MetadataReplacementGenerator.generatePlan(
                                    mimeType = selectedFile.mimeType,
                                    profile = profile,
                                    locationPreset = preset
                                )
                            }
                            selectedFile.uri to plan
                        }
                    }.awaitAll().toMap()
                }
            }
        } else {
            emptyMap()
        }

        if (files.size > 5) {
            onStatusMessage("Processing ${files.size} files in background...")
            val workId = enqueueBackgroundProcessing(files, mode, replacementPlans, appSettings)
            observeBackgroundWork(
                workId = workId,
                totalFiles = files.size,
                appSettings = appSettings,
                onShareFilesReady = onShareFilesReady,
                onStatusMessage = onStatusMessage
            )
            return
        }

        runCatching {
            val processedResults = withContext(Dispatchers.IO) {
                val semaphore = kotlinx.coroutines.sync.Semaphore(2)
                coroutineScope {
                    files.map { selectedFile ->
                        async {
                            semaphore.withPermit {
                                val plan = replacementPlans[selectedFile.uri]
                                selectedFile to processFileUseCase(
                                    selectedFile = selectedFile,
                                    processingMode = mode,
                                    keepOrientation = keepOrientation,
                                    thumbnailHandling = appSettings.thumbnailHandling,
                                    replacementPlan = plan,
                                    stripGps = appSettings.stripGps,
                                    stripDeviceModel = appSettings.stripDeviceModel,
                                    stripDateTime = appSettings.stripDateTime,
                                    stripCameraSettings = appSettings.stripCameraSettings,
                                    stripComments = appSettings.stripComments,
                                    stripPdfAnnotations = appSettings.stripPdfAnnotations,
                                    stripPdfComments = appSettings.stripPdfComments,
                                    preserveJpegJfif = appSettings.preserveJpegJfif
                                )
                            }
                        }
                    }.awaitAll()
                }
            }

            when (appSettings.sharedFilesOutputAction) {
                SharedInputOutputAction.SAVE_TO_DEFAULT_FOLDER -> {
                    saveProcessedFilesToDefault(processedResults, appSettings)
                    onStatusMessage("Saved ${processedResults.size} file(s) to default folder")
                }

                SharedInputOutputAction.SAVE_TO_SHARED_FOLDER -> {
                    val path = appSettings.sharedFilesCustomPath
                    if (path.isNullOrBlank()) {
                        throw IllegalStateException("No shared-files folder configured")
                    }
                    saveProcessedFilesToCustom(processedResults, path.toUri(), appSettings)
                    onStatusMessage("Saved ${processedResults.size} file(s) to shared folder")
                }

                SharedInputOutputAction.SHARE_TO_ANOTHER_APP -> {
                    if (processedResults.isEmpty()) {
                        throw IllegalStateException("No processed files available for sharing")
                    }
                    val processedFilesList = processedResults.map { it.second }
                    val selectedFilesList = processedResults.map { it.first }

                    val nicelyNamedFiles = withContext(Dispatchers.IO) {
                        prepareFilesForSharing(processedFilesList, selectedFilesList, appSettings)
                    }

                    val firstMime = selectedFilesList.first().mimeType
                    val allSameMime = selectedFilesList.all { it.mimeType == firstMime }
                    onShareFilesReady(nicelyNamedFiles, if (allSameMime) firstMime else "*/*")
                }
            }
        }.onSuccess {
            onStatusMessage("Shared files handled automatically")
        }.onFailure {
            Timber.e(it, "Automatic shared file handling failed")
            onStatusMessage("Automatic handling failed: ${it.message}")
        }
    }

    private suspend fun saveProcessedFilesToDefault(
        processed: List<Pair<SelectedFile, File>>,
        appSettings: AppSettings
    ) = withContext(Dispatchers.IO) {
        coroutineScope {
            processed.map { (selectedFile, processedFile) ->
                async {
                    runCatching {
                        val (configuredPath, subPath) = resolveSavingPath(selectedFile.mimeType, appSettings)
                        val outputName = buildOutputName(selectedFile.displayName, appSettings)
                        val savedUri = saveFileUseCase.saveToDefaultFolder(
                            sourceFile = processedFile,
                            displayName = outputName,
                            mimeType = selectedFile.mimeType,
                            configuredPath = configuredPath,
                            subPath = subPath
                        )

                        if (savedUri != null) {
                            settingsRepository.logProcessedFile(
                                ProcessedFileLog(
                                    uri = savedUri.toString(),
                                    displayName = outputName,
                                    mimeType = selectedFile.mimeType,
                                    timestamp = System.currentTimeMillis(),
                                    sizeBytes = processedFile.length()
                                )
                            )
                        }
                        savedUri
                    }.onFailure { e ->
                        Timber.e(e, "QuickScrub failed to save to default folder: %s", selectedFile.displayName)
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun saveProcessedFilesToCustom(
        processed: List<Pair<SelectedFile, File>>,
        treeUri: Uri,
        appSettings: AppSettings
    ) = withContext(Dispatchers.IO) {
        coroutineScope {
            processed.map { (selectedFile, processedFile) ->
                async {
                    runCatching {
                        val outputName = buildOutputName(selectedFile.displayName, appSettings)
                        val savedUri = saveFileUseCase.saveToCustomFolder(
                            treeUri = treeUri,
                            sourceFile = processedFile,
                            displayName = outputName,
                            mimeType = selectedFile.mimeType
                        )

                        if (savedUri != null) {
                            settingsRepository.logProcessedFile(
                                ProcessedFileLog(
                                    uri = savedUri.toString(),
                                    displayName = outputName,
                                    mimeType = selectedFile.mimeType,
                                    timestamp = System.currentTimeMillis(),
                                    sizeBytes = processedFile.length()
                                )
                            )
                        }
                        savedUri
                    }.onFailure { e ->
                        Timber.e(e, "QuickScrub failed to save to custom folder: %s", selectedFile.displayName)
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun prepareFilesForSharing(
        processedFiles: List<File>,
        selectedFiles: List<SelectedFile>,
        appSettings: AppSettings
    ): List<File> = withContext(Dispatchers.IO) {
        val sharedDir = SanitizationUtils.prepareOutgoingShareDir(cacheDir)
        val usedNames = mutableSetOf<String>()

        coroutineScope {
            processedFiles.mapIndexed { index, file ->
                async {
                    val selectedFile = selectedFiles[index]
                    val niceName = buildOutputName(selectedFile.displayName, appSettings)
                    SanitizationUtils.moveToUniqueShareFile(file, sharedDir, niceName, usedNames)
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun observeBackgroundWork(
        workId: UUID,
        totalFiles: Int,
        appSettings: AppSettings,
        onShareFilesReady: (List<File>, String?) -> Unit,
        onStatusMessage: (String) -> Unit
    ) {
        try {
            workInfoFlowProvider(workId)
                .takeWhile { info ->
                    if (info != null) {
                        when (info.state) {
                            WorkInfo.State.RUNNING -> {
                                val progress = info.progress.getInt("progress", -1)
                                if (progress >= 0) {
                                    onStatusMessage("Processing $totalFiles files in background ($progress%)...")
                                }
                            }
                            WorkInfo.State.SUCCEEDED -> {
                                handleBackgroundWorkSuccess(info, appSettings, onShareFilesReady, onStatusMessage)
                            }
                            WorkInfo.State.FAILED -> {
                                val error = info.outputData.getString("error") ?: "Automatic handling failed"
                                onStatusMessage("Automatic handling failed: $error")
                            }
                            WorkInfo.State.CANCELLED -> {
                                onStatusMessage("Processing cancelled")
                            }
                            else -> Unit
                        }
                    }
                    info == null || !info.state.isFinished
                }
                .collect()
        } catch (e: CancellationException) {
            workManager.cancelWorkById(workId)
            throw e
        }
    }

    private fun handleBackgroundWorkSuccess(
        info: WorkInfo,
        appSettings: AppSettings,
        onShareFilesReady: (List<File>, String?) -> Unit,
        onStatusMessage: (String) -> Unit
    ) {
        when (appSettings.sharedFilesOutputAction) {
            SharedInputOutputAction.SAVE_TO_DEFAULT_FOLDER -> {
                val savedCount = info.outputData.getNullableStringArray("saved_uris")?.size ?: 0
                onStatusMessage("Saved $savedCount file(s) to default folder")
                onStatusMessage("Shared files handled automatically")
            }

            SharedInputOutputAction.SAVE_TO_SHARED_FOLDER -> {
                val savedCount = info.outputData.getNullableStringArray("saved_uris")?.size ?: 0
                onStatusMessage("Saved $savedCount file(s) to shared folder")
                onStatusMessage("Shared files handled automatically")
            }

            SharedInputOutputAction.SHARE_TO_ANOTHER_APP -> {
                val shareDirPath = info.outputData.getString(MetadataProcessingWorker.KEY_SHARE_DIR_PATH)
                val shareMimeType = info.outputData.getString(MetadataProcessingWorker.KEY_SHARE_MIME_TYPE) ?: "*/*"
                val baseSharedCanonical = File(cacheDir, "shared").canonicalPath
                val shareDir = shareDirPath?.let { File(it) }

                if (shareDir == null || !shareDir.canonicalPath.startsWith(baseSharedCanonical)) {
                    Timber.e("Invalid or missing share directory from worker: %s", shareDirPath)
                    onStatusMessage("Automatic handling failed: No processed files available for sharing")
                    return
                }

                val shareFiles = shareDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
                if (shareFiles.isEmpty()) {
                    onStatusMessage("Automatic handling failed: No processed files available for sharing")
                    return
                }

                onShareFilesReady(shareFiles, shareMimeType)
                onStatusMessage("Shared files handled automatically")
            }
        }
    }

    private fun enqueueBackgroundProcessing(
        files: List<SelectedFile>,
        mode: ProcessingMode,
        plans: Map<Uri, MetadataReplacementPlan>,
        settings: AppSettings
    ): UUID {
        val plansFile = File(cacheDir, "processing_plans_${System.currentTimeMillis()}.json")
        plansFile.writeText(Json.encodeToString(plans.mapKeys { it.key.toString() }))

        val inputData = Data.Builder()
            .putStringArray(MetadataProcessingWorker.KEY_INPUT_URIS, files.map { it.uri.toString() }.toTypedArray())
            .putString(MetadataProcessingWorker.KEY_MODE, mode.name)
            .putBoolean(MetadataProcessingWorker.KEY_KEEP_ORIENTATION, settings.keepImageOrientation)
            .putString(MetadataProcessingWorker.KEY_THUMBNAIL_HANDLING, settings.thumbnailHandling.name)
            .putString(MetadataProcessingWorker.KEY_PLANS_FILE_PATH, plansFile.absolutePath)
            .putString(MetadataProcessingWorker.KEY_FOLDER_STRUCTURE, settings.folderStructure.name)
            .putBoolean(MetadataProcessingWorker.KEY_USE_SUBFOLDERS_IN_UNIFIED, settings.useSubfoldersInUnified)
            .putString(MetadataProcessingWorker.KEY_UNIFIED_SAVING_PATH, settings.unifiedSavingPath)
            .putString(MetadataProcessingWorker.KEY_PICTURES_SAVING_PATH, settings.picturesSavingPath)
            .putString(MetadataProcessingWorker.KEY_MUSIC_SAVING_PATH, settings.musicSavingPath)
            .putString(MetadataProcessingWorker.KEY_MOVIES_SAVING_PATH, settings.moviesSavingPath)
            .putString(MetadataProcessingWorker.KEY_DOCUMENTS_SAVING_PATH, settings.documentsSavingPath)
            .putString(MetadataProcessingWorker.KEY_DEFAULT_PREFIX, settings.defaultPrefix)
            .putString(MetadataProcessingWorker.KEY_DEFAULT_SUFFIX, settings.defaultSuffix)
            .putBoolean(MetadataProcessingWorker.KEY_USE_RANDOM_NAMES, settings.useRandomFileNames)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_GPS, settings.stripGps)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_DEVICE_MODEL, settings.stripDeviceModel)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_DATE_TIME, settings.stripDateTime)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_CAMERA_SETTINGS, settings.stripCameraSettings)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_COMMENTS, settings.stripComments)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_PDF_ANNOTATIONS, settings.stripPdfAnnotations)
            .putBoolean(MetadataProcessingWorker.KEY_STRIP_PDF_COMMENTS, settings.stripPdfComments)
            .putBoolean(MetadataProcessingWorker.KEY_PRESERVE_JPEG_JFIF, settings.preserveJpegJfif)
            .putString(MetadataProcessingWorker.KEY_OUTPUT_ACTION, settings.sharedFilesOutputAction.name)
            .putString(MetadataProcessingWorker.KEY_SHARED_CUSTOM_PATH, settings.sharedFilesCustomPath)
            .build()

        val workRequest = OneTimeWorkRequestBuilder<MetadataProcessingWorker>()
            .setInputData(inputData)
            .build()

        workEnqueuer(workRequest)
        return workRequest.id
    }

    private fun resolveSavingPath(mimeType: String?, settings: AppSettings): Pair<String?, String?> {
        return if (settings.folderStructure == FolderStructure.UNIFIED) {
            val subPath = if (settings.useSubfoldersInUnified) {
                when {
                    mimeType?.startsWith("image/") == true -> "Pictures"
                    mimeType?.startsWith("video/") == true -> "Movies"
                    mimeType?.startsWith("audio/") == true -> "Music"
                    else -> "Documents"
                }
            } else null
            settings.unifiedSavingPath to subPath
        } else {
            val path = when {
                mimeType?.startsWith("image/") == true -> settings.picturesSavingPath
                mimeType?.startsWith("video/") == true -> settings.moviesSavingPath
                mimeType?.startsWith("audio/") == true -> settings.musicSavingPath
                else -> settings.documentsSavingPath
            }
            path to null
        }
    }

    private fun buildOutputName(originalName: String, settings: AppSettings): String {
        return SanitizationUtils.generateOutputName(
            originalName = originalName,
            useRandomFileNames = settings.useRandomFileNames,
            prefix = settings.defaultPrefix,
            suffix = settings.defaultSuffix
        )
    }
}
