package de.majuwa.android.paper.krhnlesimagemanagement.ui.photogrid

import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import de.majuwa.android.paper.krhnlesimagemanagement.R
import de.majuwa.android.paper.krhnlesimagemanagement.data.CredentialRepository
import de.majuwa.android.paper.krhnlesimagemanagement.data.CredentialStore
import de.majuwa.android.paper.krhnlesimagemanagement.data.MediaPermissionRepository
import de.majuwa.android.paper.krhnlesimagemanagement.data.MediaPermissionStore
import de.majuwa.android.paper.krhnlesimagemanagement.data.MediaRepository
import de.majuwa.android.paper.krhnlesimagemanagement.data.MediaRepositoryContract
import de.majuwa.android.paper.krhnlesimagemanagement.data.UploadedPhotosRepositoryContract
import de.majuwa.android.paper.krhnlesimagemanagement.data.UploadedPhotosStore
import de.majuwa.android.paper.krhnlesimagemanagement.model.Photo
import de.majuwa.android.paper.krhnlesimagemanagement.worker.UploadWorker
import de.majuwa.android.paper.krhnlesimagemanagement.worker.cancelRunningUpload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.UUID

private const val WHILE_SUBSCRIBED_TIMEOUT_MS = 5_000L
private const val TAG = "PhotoGridViewModel"

/** [workId] is the running upload work this progress belongs to (the target of its Cancel button). */
data class UploadProgress(
    val current: Int,
    val total: Int,
    val workId: UUID,
)

/** A user-facing photo grid error; resolved to a string in Compose. */
enum class PhotoGridError(
    @StringRes val messageRes: Int,
) {
    LoadFailed(R.string.error_photos_load_failed),
}

data class PhotoGridUiState(
    val photosByDate: Map<LocalDate, List<Photo>> = emptyMap(),
    val selectedPhotoIds: Set<Long> = emptySet(),
    val uploadedPhotoIds: Set<Long> = emptySet(),
    val showOnlyNewPhotos: Boolean = false,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: PhotoGridError? = null,
    val showAutoDateFolderPreviewDialog: Boolean = false,
    val showOccasionDialog: Boolean = false,
    val showNotConfiguredDialog: Boolean = false,
    val uploadProgress: UploadProgress? = null,
)

class PhotoGridViewModel
    @JvmOverloads
    constructor(
        application: Application,
        private val mediaRepository: MediaRepositoryContract =
            MediaRepository(application.contentResolver),
        private val credentialStore: CredentialRepository =
            CredentialStore(application),
        private val uploadedPhotosRepository: UploadedPhotosRepositoryContract =
            UploadedPhotosStore(application),
        private val workManager: WorkManager =
            WorkManager.getInstance(application),
        private val mediaPermissions: MediaPermissionRepository =
            MediaPermissionStore(application),
        private val cancelUploadWork: suspend (WorkManager, UUID) -> Boolean = ::cancelRunningUpload,
    ) : AndroidViewModel(application) {
        private val _uiState = MutableStateFlow(PhotoGridUiState())
        val uiState: StateFlow<PhotoGridUiState> = _uiState.asStateFlow()

        // All loaded photos (unfiltered) — source of truth for the filter.
        private var allPhotosByDate: Map<LocalDate, List<Photo>> = emptyMap()

        init {
            viewModelScope.launch {
                uploadedPhotosRepository.uploadedPhotoIds
                    .catch { /* DataStore read failures are treated as empty — grid still works */ }
                    .collect { ids ->
                        _uiState.update { state ->
                            state.copy(
                                uploadedPhotoIds = ids,
                                photosByDate = computeDisplayedPhotos(allPhotosByDate, ids, state.showOnlyNewPhotos),
                                // With the filter on, an item that is now hidden is never left selected.
                                selectedPhotoIds = selectionVisibleUnder(state, ids),
                            )
                        }
                    }
            }
        }

        // Observe active upload progress so the UI can show it while the app is open.
        // Android 12+ suppresses foreground-service notifications while the app is visible;
        // observing WorkInfo here is the correct in-app substitute.
        val uploadProgress: StateFlow<UploadProgress?> =
            workManager
                .getWorkInfosByTagFlow("photo_upload")
                .map { infos ->
                    val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                    running?.progress?.let { data ->
                        val current = data.getInt(UploadWorker.KEY_PROGRESS, 0)
                        val total = data.getInt(UploadWorker.KEY_TOTAL, 0)
                        if (total > 0) UploadProgress(current, total, running.id) else null
                    }
                }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(WHILE_SUBSCRIBED_TIMEOUT_MS), null)

        private var cancelUploadJob: Job? = null

        /**
         * Cancels the running upload [workId] (the banner's "Cancel upload"). A guarded one-shot: a
         * second tap while the first is still being handled is ignored; the work is bounded
         * ([cancelRunningUpload]) and a failure is swallowed (the banner simply stays while the
         * upload runs). The upload finalizes itself: remaining items become a retry file.
         */
        fun cancelUpload(workId: UUID) {
            if (cancelUploadJob?.isActive == true) return
            cancelUploadJob =
                viewModelScope.launch {
                    try {
                        // Whether a cancel was issued does not matter: the banner follows the work state.
                        val issued = cancelUploadWork(workManager, workId)
                        Log.d(TAG, "Upload cancel issued: $issued")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Upload could not be cancelled: ${e.javaClass.simpleName}")
                    }
                }
        }

        val isConfigured: StateFlow<Boolean> =
            credentialStore.isConfigured
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)

        val autoDateFoldersEnabled: StateFlow<Boolean> =
            credentialStore.autoDateFoldersEnabled
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)

        val uploadBaseFolder: StateFlow<String> =
            credentialStore.webDavConfig
                .map { it.normalizedBaseFolder }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(WHILE_SUBSCRIBED_TIMEOUT_MS), "")

        /**
         * Whether the one-time video access request for images-only users was made; null until the
         * stored flag is read (the screen must not request before it is known).
         */
        val videoAccessRequested: StateFlow<Boolean?> =
            mediaPermissions.videoAccessRequested
                .catch { emit(false) }
                .stateIn(viewModelScope, SharingStarted.Eagerly, null)

        /** Whether the system ever offered a video access rationale (see [MediaPermissionRepository]). */
        val videoRationaleShown: StateFlow<Boolean> =
            mediaPermissions.videoRationaleShown
                .catch { emit(false) }
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)

        /** Persists that a video rationale was offered; a failed write only delays the settings action. */
        fun markVideoRationaleShown() {
            viewModelScope.launch {
                runCatching { mediaPermissions.markVideoRationaleShown() }
                    .onFailure { if (it is CancellationException) throw it }
            }
        }

        /**
         * Whether `ACCESS_MEDIA_LOCATION` was asked for already; null until the stored flag is read
         * (the screen must not request before it is known).
         */
        val mediaLocationRequested: StateFlow<Boolean?> =
            mediaPermissions.mediaLocationRequested
                .catch { emit(false) }
                .stateIn(viewModelScope, SharingStarted.Eagerly, null)

        /** Persists that the media location access was asked for; a failed write only costs a repeated request. */
        fun markMediaLocationRequested() {
            viewModelScope.launch {
                runCatching { mediaPermissions.markMediaLocationRequested() }
                    .onFailure { if (it is CancellationException) throw it }
            }
        }

        /** Persists that the video access request was made; a failed write only costs a repeated request. */
        fun markVideoAccessRequested() {
            viewModelScope.launch {
                runCatching { mediaPermissions.markVideoAccessRequested() }
                    .onFailure { if (it is CancellationException) throw it }
            }
        }

        fun loadPhotos() {
            viewModelScope.launch {
                _uiState.update { it.copy(isLoading = true, error = null) }
                val result = runCatching { mediaRepository.loadPhotos() }
                result
                    .onSuccess { photos ->
                        val grouped =
                            photos
                                .groupBy { it.dateTaken }
                                .toSortedMap(compareByDescending { it })
                        allPhotosByDate = grouped
                        _uiState.update { state ->
                            state.copy(
                                isLoading = false,
                                photosByDate =
                                    computeDisplayedPhotos(
                                        grouped,
                                        state.uploadedPhotoIds,
                                        state.showOnlyNewPhotos,
                                    ),
                            )
                        }
                    }.onFailure { throwable ->
                        Log.w(TAG, "Loading photos failed: ${throwable.javaClass.simpleName}")
                        _uiState.update {
                            it.copy(isLoading = false, error = PhotoGridError.LoadFailed)
                        }
                    }
            }
        }

        fun togglePhotoSelection(photoId: Long) {
            _uiState.update { state ->
                val newSelection =
                    if (photoId in state.selectedPhotoIds) {
                        state.selectedPhotoIds - photoId
                    } else {
                        state.selectedPhotoIds + photoId
                    }
                state.copy(selectedPhotoIds = newSelection)
            }
        }

        fun toggleDateSelection(date: LocalDate) {
            _uiState.update { state ->
                val photosForDate = state.photosByDate[date] ?: return@update state
                val photoIds = photosForDate.map { it.id }.toSet()
                val allSelected = photoIds.all { it in state.selectedPhotoIds }
                val newSelection =
                    if (allSelected) {
                        state.selectedPhotoIds - photoIds
                    } else {
                        state.selectedPhotoIds + photoIds
                    }
                state.copy(selectedPhotoIds = newSelection)
            }
        }

        fun clearSelection() {
            _uiState.update { it.copy(selectedPhotoIds = emptySet()) }
        }

        /** Toggles the "show only new (not yet uploaded) photos" filter. */
        fun toggleShowOnlyNewPhotos() {
            _uiState.update { state ->
                val newToggle = !state.showOnlyNewPhotos
                state.copy(
                    showOnlyNewPhotos = newToggle,
                    photosByDate = computeDisplayedPhotos(allPhotosByDate, state.uploadedPhotoIds, newToggle),
                )
            }
        }

        /**
         * Turns the filter on (never off; idempotent) when the app is opened from the new-photos reminder, and
         * deselects the items it now hides: the toggle is not offered during a selection, but the reminder can
         * arrive during one.
         */
        fun showOnlyNewPhotos() {
            _uiState.update { state ->
                state.copy(
                    showOnlyNewPhotos = true,
                    photosByDate = computeDisplayedPhotos(allPhotosByDate, state.uploadedPhotoIds, true),
                    selectedPhotoIds = state.selectedPhotoIds - state.uploadedPhotoIds,
                )
            }
        }

        /** Called when the FAB is tapped. Shows occasion dialog or not-configured dialog. */
        fun onUploadRequested() {
            if (isConfigured.value) {
                if (autoDateFoldersEnabled.value) {
                    setDialogState(autoDatePreview = true)
                } else {
                    setDialogState(occasion = true)
                }
            } else {
                setDialogState(notConfigured = true)
            }
        }

        fun dismissAutoDateFolderPreviewDialog() {
            _uiState.update { it.copy(showAutoDateFolderPreviewDialog = false) }
        }

        fun dismissOccasionDialog() {
            _uiState.update { it.copy(showOccasionDialog = false) }
        }

        fun dismissNotConfiguredDialog() {
            _uiState.update { it.copy(showNotConfiguredDialog = false) }
        }

        fun refreshPhotos() {
            viewModelScope.launch {
                _uiState.update { it.copy(isRefreshing = true, error = null) }
                val result = runCatching { mediaRepository.loadPhotos() }
                result
                    .onSuccess { photos ->
                        val grouped =
                            photos
                                .groupBy { it.dateTaken }
                                .toSortedMap(compareByDescending { it })
                        allPhotosByDate = grouped
                        _uiState.update { state ->
                            state.copy(
                                isRefreshing = false,
                                photosByDate =
                                    computeDisplayedPhotos(
                                        grouped,
                                        state.uploadedPhotoIds,
                                        state.showOnlyNewPhotos,
                                    ),
                            )
                        }
                    }.onFailure { throwable ->
                        Log.w(TAG, "Loading photos failed: ${throwable.javaClass.simpleName}")
                        _uiState.update {
                            it.copy(isRefreshing = false, error = PhotoGridError.LoadFailed)
                        }
                    }
            }
        }

        fun getSelectedPhotos(): List<Photo> {
            val state = _uiState.value
            return state.photosByDate.values
                .flatten()
                .filter { it.id in state.selectedPhotoIds }
        }

        private fun selectionVisibleUnder(
            state: PhotoGridUiState,
            uploadedIds: Set<Long>,
        ): Set<Long> = if (state.showOnlyNewPhotos) state.selectedPhotoIds - uploadedIds else state.selectedPhotoIds

        private fun computeDisplayedPhotos(
            allPhotos: Map<LocalDate, List<Photo>>,
            uploadedIds: Set<Long>,
            showOnlyNew: Boolean,
        ): Map<LocalDate, List<Photo>> =
            if (showOnlyNew && uploadedIds.isNotEmpty()) {
                allPhotos
                    .mapValues { (_, photos) -> photos.filter { it.id !in uploadedIds } }
                    .filter { (_, photos) -> photos.isNotEmpty() }
                    .toSortedMap(compareByDescending { it })
            } else {
                allPhotos
            }

        private fun setDialogState(
            autoDatePreview: Boolean = false,
            occasion: Boolean = false,
            notConfigured: Boolean = false,
        ) {
            require(listOf(autoDatePreview, occasion, notConfigured).count { it } <= 1) {
                "Only one dialog can be shown at a time"
            }
            _uiState.update {
                it.copy(
                    showAutoDateFolderPreviewDialog = autoDatePreview,
                    showOccasionDialog = occasion,
                    showNotConfiguredDialog = notConfigured,
                )
            }
        }
    }
