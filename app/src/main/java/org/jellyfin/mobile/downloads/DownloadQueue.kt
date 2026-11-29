package org.jellyfin.mobile.downloads

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.entity.DownloadFileEntity
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.mobile.player.deviceprofile.DeviceProfileBuilder
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.model.api.ImageFormat
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import java.io.IOException

class DownloadQueue(
    private val context: Context,
    private val apiClientController: ApiClientController,
    private val downloadDao: DownloadDao,
    private val downloadNotificationManager: DownloadNotificationManager,
    private val storageManager: StorageManager,
    okHttpClient: OkHttpClient,
    private val deviceProfileBuilder: DeviceProfileBuilder,
) {
    private data class QueuedFile(val file: DownloadFileEntity, val remoteUri: Uri)

    private val _downloader = FileDownloader(okHttpClient)
    private val _downloads = mutableListOf<DownloadFiles>()

    suspend fun prepare(): Boolean {
        val queuedDownloads = downloadDao.getQueuedDownloads()
        _downloads.clear()
        _downloads.addAll(queuedDownloads)
        return _downloads.any()
    }

    suspend fun process() {
        while (_downloads.any()) {
            val iterator = _downloads.iterator()
            while (iterator.hasNext()) {
                val downloadWithFiles = iterator.next()
                process(downloadWithFiles)
                iterator.remove()
            }

            // Refetch the queued downloads
            prepare()
        }
    }

    private suspend fun process(downloadWithFiles: DownloadFiles) {
        // Mark as downloading
        downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.DOWNLOADING))
        val api = apiClientController.getApiClient(downloadWithFiles.download.serverId, downloadWithFiles.download.userId)

        try {
            val preparedDownload = resolveDownloadMediaSource(api, downloadWithFiles)
            val queuedFiles = prepareFiles(api, preparedDownload)

            val notificationProgressCallback = downloadNotificationManager.downloadFile(
                downloadWithFiles.download.id,
                downloadWithFiles.download.getDisplayName(context).orEmpty(),
            )

            for (queuedFile in queuedFiles) {
                download(api, queuedFile, notificationProgressCallback)
            }

            notificationProgressCallback.onEnd()
            downloadDao.update(preparedDownload.download.copy(status = DownloadStatus.DOWNLOADED))
        } catch (e: CancellationException) {
            // The download could've been canceled by the app, in which case we need to refresh it before making changes
            val download = downloadDao.getDownload(downloadWithFiles.download.id)
            if (download?.status == DownloadStatus.DOWNLOADING) {
                downloadDao.update(download.copy(status = DownloadStatus.QUEUED))
            }
            throw e
        } catch (e: IOException) {
            downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.QUEUED))
            throw e
        } catch (e: Exception) {
            downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.ERROR))
            throw e
        }
    }

    private suspend fun resolveDownloadMediaSource(api: ApiClient, files: DownloadFiles): DownloadFiles {
        val download = files.download
        val item = download.item
        if (item.mediaType != MediaType.VIDEO) return files

        val response = api.mediaInfoApi.getPostedPlaybackInfo(
            itemId = download.itemId,
            data = PlaybackInfoDto(
                deviceProfile = deviceProfileBuilder.getDeviceProfile(),
                autoOpenLiveStream = false,
            ),
        ).content
        val source = response.mediaSources.firstOrNull { item.path != null && it.path == item.path }
            ?: response.mediaSources.firstOrNull { it.id?.toUUIDOrNull() == download.itemId }
            ?: response.mediaSources.singleOrNull()
            ?: error("No playback information for the downloaded video")
        val streams = source.mediaStreams.orEmpty().map { stream ->
            if (stream.type != MediaStreamType.SUBTITLE) return@map stream
            val localCodec = if (stream.isExternal && stream.isTextSubtitleStream == true) "srt" else stream.codec
            stream.copy(codec = localCodec, deliveryUrl = null)
        }
        // Keep the server's default subtitle index and the exact source used to download the sidecars.
        val offlineSource = source.copy(mediaStreams = streams, transcodingUrl = null)
        val offlineItem = item.copy(mediaSources = listOf(offlineSource))
        return files.copy(download = download.copy(item = offlineItem))
    }

    private suspend fun download(
        api: ApiClient,
        queuedFile: QueuedFile,
        progressCallback: FileDownloader.ProgressCallback,
    ) {
        val (file, remoteUri) = queuedFile

        // Verify downloaded files and skip if valid
        if (file.status == DownloadStatus.DOWNLOADED && file.size > 0) {
            val documentFile = DocumentFile.fromSingleUri(context, file.uri)
            if (documentFile?.exists() == true && documentFile.length() == file.size) return
        }

        val fileDescriptor = context.contentResolver.openFileDescriptor(file.uri, "rw")
            ?: error("Unable to open file descriptor for ${file.fileName}")

        downloadDao.updateFile(file.copy(status = DownloadStatus.DOWNLOADING))

        try {
            _downloader.downloadAndSave(
                api = api,
                from = remoteUri,
                to = fileDescriptor,
                progressCallback = progressCallback,
            )

            val size = DocumentFile.fromSingleUri(context, file.uri)?.length() ?: 0L
            if (file.type == DownloadFileType.SUBTITLE && size == 0L) {
                error("Empty subtitle file ${file.fileName}")
            }
            downloadDao.updateFile(
                file.copy(
                    size = size,
                    status = DownloadStatus.DOWNLOADED,
                ),
            )
        } catch (e: IOException) {
            downloadDao.updateFile(file.copy(status = DownloadStatus.QUEUED))
            throw e
        } catch (e: Exception) {
            downloadDao.updateFile(file.copy(status = DownloadStatus.ERROR))
            throw e
        }
    }

    private suspend fun prepareFiles(api: ApiClient, downloadWithFiles: DownloadFiles): List<QueuedFile> {
        val itemLocation = storageManager.findOrCreateDirectory(downloadWithFiles.download.path)
            ?: error("Unable to find or create folder ${downloadWithFiles.download.path}")

        return buildList {
            // Add image as first item so it can be shown in UI during downloads
            preparePrimaryImageFile(api, downloadWithFiles, itemLocation)?.let(::add)

            // Add main item second as it is (often) the largest and important file
            prepareMainFile(api, downloadWithFiles, itemLocation).let(::add)

            // Download external SRT files for offline playback.
            addAll(prepareSubtitleFiles(api, downloadWithFiles, itemLocation))
        }
    }

    private suspend fun prepareMainFile(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile,
    ) = QueuedFile(
        file = createOrUpdateFile(
            filter = { it.type == DownloadFileType.ITEM },
            downloadWithFiles = downloadWithFiles,
            itemLocation = itemLocation,
            type = DownloadFileType.ITEM,
            fileName = downloadWithFiles.download.item.path?.replace(Regex("^.*[\\\\/]"), "") ?: error("Missing item path"),
        ),
        remoteUri = api.libraryApi.getDownloadUrl(downloadWithFiles.download.item.id).toUri()
    )

    private suspend fun prepareSubtitleFiles(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile,
    ): List<QueuedFile> {
        val mediaSource = downloadWithFiles.download.item.mediaSources?.firstOrNull() ?: return emptyList()
        val mainFileName = downloadWithFiles.download.item.path
            ?.replace(Regex("^.*[\\\\/]"), "")
            ?: return emptyList()
        val fileNames = getDownloadSubtitleFileNames(mainFileName, mediaSource.mediaStreams.orEmpty())

        return mediaSource.mediaStreams.orEmpty().mapNotNull { stream ->
            if (stream.type != MediaStreamType.SUBTITLE || !stream.isExternal) return@mapNotNull null
            if (stream.codec?.lowercase() !in setOf("srt", "subrip")) return@mapNotNull null

            val fileName = fileNames[stream.index] ?: return@mapNotNull null
            val itemId = downloadWithFiles.download.itemId
            val sourceId = Uri.encode(mediaSource.id ?: itemId.toString().replace("-", ""))
            val deliveryUrl = "/Videos/$itemId/$sourceId/Subtitles/${stream.index}/Stream.srt"

            QueuedFile(
                file = createOrUpdateFile(
                    filter = { it.type == DownloadFileType.SUBTITLE && it.fileName.equals(fileName, ignoreCase = true) },
                    downloadWithFiles = downloadWithFiles,
                    itemLocation = itemLocation,
                    type = DownloadFileType.SUBTITLE,
                    fileName = fileName,
                ),
                remoteUri = api.createUrl(deliveryUrl).toUri(),
            )
        }
    }

    private suspend fun preparePrimaryImageFile(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile
    ): QueuedFile? = downloadWithFiles.download.item.imageTags?.get(ImageType.PRIMARY)?.let { imageTag ->
        val mainFileName = downloadWithFiles.download.item.path
            ?.replace(Regex("^.*[\\\\/]"), "")
            ?: downloadWithFiles.download.item.id.toString()
        val imageFileName = "${mainFileName.substringBeforeLast('.', mainFileName)}.primary.webp"

        QueuedFile(
            file = createOrUpdateFile(
                filter = { it.type == DownloadFileType.IMAGE_PRIMARY },
                downloadWithFiles = downloadWithFiles,
                itemLocation = itemLocation,
                type = DownloadFileType.IMAGE_PRIMARY,
                fileName = imageFileName,
            ),
            remoteUri = api.imageApi.getItemImageUrl(
                itemId = downloadWithFiles.download.item.id,
                imageType = ImageType.PRIMARY,
                tag = imageTag,
                format = ImageFormat.WEBP,
            ).toUri()
        )
    }

    private suspend fun createOrUpdateFile(
        filter: (DownloadFileEntity) -> Boolean,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile,
        type: DownloadFileType,
        fileName: String,
    ): DownloadFileEntity {
        var downloadFile = downloadWithFiles.files.firstOrNull(filter)

        val existingFile = itemLocation.findFile(fileName)
        val file = existingFile
            ?: itemLocation.createFile("", fileName)
            ?: error("Unable to create file $fileName")

        if (
            downloadFile == null &&
            existingFile != null &&
            existingFile.exists() &&
            existingFile.length() > 0L
        ) {
            downloadFile = DownloadFileEntity(
                downloadId = downloadWithFiles.download.id,
                type = type,
                size = existingFile.length(),
                fileName = fileName,
                uri = existingFile.uri,
                status = DownloadStatus.DOWNLOADED,
            )
            val id = downloadDao.insertFile(downloadFile)
            return downloadFile.copy(id = id)
        }

        if (
            downloadFile != null &&
            downloadFile.status == DownloadStatus.DOWNLOADED &&
            downloadFile.size > 0L &&
            file.exists() &&
            file.length() == downloadFile.size
        ) {
            val reboundFile = downloadFile.copy(
                type = type,
                fileName = fileName,
                uri = file.uri,
            )
            if (reboundFile != downloadFile) downloadDao.updateFile(reboundFile)
            return reboundFile
        }

        if (downloadFile != null) {
            downloadFile = downloadFile.copy(
                type = type,
                size = 0L,
                fileName = fileName,
                uri = file.uri,
                status = DownloadStatus.QUEUED,
            )
            downloadDao.updateFile(downloadFile)
            return downloadFile
        } else {
            downloadFile = DownloadFileEntity(
                downloadId = downloadWithFiles.download.id,
                type = type,
                size = 0L,
                fileName = fileName,
                uri = file.uri,
                status = DownloadStatus.QUEUED,
            )

            val id = downloadDao.insertFile(downloadFile)
            downloadFile = downloadFile.copy(id = id)
            return downloadFile
        }
    }
}
