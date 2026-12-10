package com.gugachat.app.ui.images

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil.annotation.ExperimentalCoilApi
import com.gugachat.app.AppContainer
import com.gugachat.app.AuthSessionState
import com.gugachat.app.core.util.ServerUrlUtils
import com.gugachat.app.data.api.ImageBinaryUpload
import com.gugachat.app.data.api.OnlineImageGenerationDto
import com.gugachat.app.data.api.OnlineImageKeyDto
import com.gugachat.app.data.api.OnlineImageListParams
import com.gugachat.app.data.api.OnlineImageModelDto
import com.gugachat.app.data.api.OnlineImagePresetDto
import com.gugachat.app.data.api.OnlineImagePresetInputDto
import com.gugachat.app.data.api.OnlineImageReferenceIdDto
import com.gugachat.app.data.api.OnlineImageSubmitInput
import com.gugachat.app.core.util.newIdempotencyKey
import com.gugachat.app.domain.images.ImageEditMode
import com.gugachat.app.domain.images.MaskPngEncoder
import com.gugachat.app.domain.images.MaskStroke
import com.gugachat.app.domain.images.NovelAIParams
import com.gugachat.app.domain.images.OnlineImageCanvasMath
import com.gugachat.app.domain.images.OnlineImageNovelAI
import com.gugachat.app.domain.images.OnlineImageStudioUtils
import com.gugachat.app.domain.images.OutpaintAnchor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.max

data class LocalRefImage(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
    val previewUri: Uri?,
)

data class EditorTarget(
    val generation: OnlineImageGenerationDto,
    val imageIndex: Int,
    val mode: ImageEditMode = ImageEditMode.EDIT,
)

sealed interface PendingSeedReuse {
    val seed: Long

    data class Generation(
        val generation: OnlineImageGenerationDto,
        val imageIndex: Int,
        override val seed: Long,
    ) : PendingSeedReuse

    data class Preset(
        val preset: OnlineImagePresetDto,
        val toastText: String,
        override val seed: Long,
    ) : PendingSeedReuse
}

data class ImageUiState(
    val enabled: Boolean = true,
    val unavailableReason: String? = null,
    val isLoadingCapabilities: Boolean = false,
    val keys: List<OnlineImageKeyDto> = emptyList(),
    val models: List<OnlineImageModelDto> = emptyList(),
    val selectedKeyId: Long? = null,
    val selectedModelId: String? = null,
    val prompt: String = "",
    val count: Int = 1,
    val aspectRatio: String = "auto",
    val resolution: String = "auto",
    val referenceUploads: List<LocalRefImage> = emptyList(),
    val referenceAssets: List<OnlineImageReferenceIdDto> = emptyList(),
    val novelaiParams: NovelAIParams = NovelAIParams(),
    val presets: List<OnlineImagePresetDto> = emptyList(),
    val generations: List<OnlineImageGenerationDto> = emptyList(),
    val searchQuery: String = "",
    val activeFilter: String = "all",
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
    val totalWorks: Int = 0,
    val isLoadingGallery: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isSubmitting: Boolean = false,
    val selectedDetail: OnlineImageGenerationDto? = null,
    val detailImageIndex: Int = 0,
    val detailVersions: List<OnlineImageGenerationDto> = emptyList(),
    val detailResolvedSeed: Long? = null,
    val isResolvingReuseSeed: Boolean = false,
    val pendingSeedReuse: PendingSeedReuse? = null,
    val lightboxTarget: Pair<OnlineImageGenerationDto, Int>? = null,
    val editorTarget: EditorTarget? = null,
    val batchMode: Boolean = false,
    val selectedBatchIds: Set<String> = emptySet(),
    val isBatchBusy: Boolean = false,
    val showCreateSheet: Boolean = false,
    val showPresetSheet: Boolean = false,
)

class ImageViewModel(private val container: AppContainer) : ViewModel() {
    private val _ui = MutableStateFlow(ImageUiState())
    val ui: StateFlow<ImageUiState> = _ui.asStateFlow()

    private var pollJob: Job? = null
    private var loadKeyModelsJob: Job? = null
    private var detailSeedJob: Job? = null
    private var reuseSeedJob: Job? = null
    private val resolvedSeedCache = LinkedHashMap<Pair<String, Int>, Long?>()
    private var pendingPortraitCallback: (suspend (ByteArray) -> Unit)? = null
    private var pendingPortraitGenId: String? = null

    init {
        viewModelScope.launch {
            container.apiProviderStore.providers.drop(1).collect {
                loadAll()
            }
        }
        loadAll()
    }

    fun loadAll() {
        viewModelScope.launch {
            _ui.update { it.copy(isLoadingCapabilities = true) }
            try {
                val resolved = container.imageChannelResolver.resolveAvailableChannels(
                    throwOnAllEmptyServerError = true,
                )
                val cap = resolved.capabilities
                val sortedKeys = resolved.allKeys
                val saved = container.settingsStore.currentSettings()
                val preferredKey = sortedKeys.firstOrNull { it.id == _ui.value.selectedKeyId }
                    ?: sortedKeys.firstOrNull { it.id == saved.lastImageKeyId && saved.lastImageKeyId != 0L }
                    ?: sortedKeys.firstOrNull()

                _ui.update {
                    it.copy(
                        enabled = (cap?.enabled ?: false) || sortedKeys.isNotEmpty(),
                        unavailableReason = cap?.reason,
                        keys = sortedKeys,
                        selectedKeyId = preferredKey?.id,
                        isLoadingCapabilities = false,
                    )
                }

                if (preferredKey != null) {
                    loadKeyModelsJob?.cancel()
                    loadModelsForKey(preferredKey)
                } else {
                    _ui.update { it.copy(models = emptyList(), selectedModelId = null) }
                }
                loadPresets()
                refreshGallery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _ui.update { it.copy(isLoadingCapabilities = false) }
                container.toastController.show(e.message ?: "Failed to load image capabilities", isError = true)
            }
        }
    }

    fun selectKey(keyId: Long) {
        selectKeyInternal(keyId, preferredModelId = null, preserveNovelaiParams = false)
    }

    private fun selectKeyInternal(
        keyId: Long,
        preferredModelId: String?,
        preserveNovelaiParams: Boolean,
    ) {
        if (keyId == 0L) return
        val keyObj = _ui.value.keys.firstOrNull { it.id == keyId } ?: return
        _ui.update { it.copy(selectedKeyId = keyId) }
        loadKeyModelsJob?.cancel()
        loadKeyModelsJob = viewModelScope.launch {
            loadModelsForKey(
                key = keyObj,
                preferredModelId = preferredModelId,
                preserveNovelaiParams = preserveNovelaiParams,
            )
        }
    }

    private suspend fun loadModelsForKey(
        key: OnlineImageKeyDto,
        preferredModelId: String? = null,
        preserveNovelaiParams: Boolean = false,
    ) {
        val sortedModels = container.imageChannelResolver.resolveModelsForKey(key)
        if (_ui.value.selectedKeyId != key.id) return
        val saved = container.settingsStore.currentSettings()
        val cleanPreferred = preferredModelId?.trim()?.takeIf { it.isNotEmpty() }
        val chosen = cleanPreferred?.let { pref -> sortedModels.firstOrNull { it.id == pref } }
            ?: sortedModels.firstOrNull { it.id == _ui.value.selectedModelId }
            ?: sortedModels.firstOrNull { it.id == saved.lastImageModel }
            ?: sortedModels.firstOrNull()
        val resolvedModelId = chosen?.id ?: cleanPreferred
        _ui.update { state ->
            if (state.selectedKeyId != key.id) return@update state
            val prevModel = state.models.firstOrNull { it.id == state.selectedModelId }
            val nextNai = when {
                preserveNovelaiParams -> state.novelaiParams
                OnlineImageStudioUtils.isNovelAIModel(chosen) -> {
                    val targetVersion = OnlineImageNovelAI.detectVersion(
                        chosen!!.id,
                        chosen.parameter_schema?.upstream_model,
                    )
                    if (OnlineImageStudioUtils.isNovelAIModel(prevModel)) {
                        OnlineImageNovelAI.adaptParamsForVersion(state.novelaiParams, targetVersion)
                    } else {
                        OnlineImageNovelAI.defaultParamsForVersion(targetVersion)
                    }
                }
                else -> state.novelaiParams
            }
            state.copy(
                models = sortedModels,
                selectedModelId = resolvedModelId,
                novelaiParams = nextNai,
            )
        }
        if (resolvedModelId != null) {
            container.settingsStore.setLastImageSelection(key.id, resolvedModelId)
        }
    }

    fun selectModel(modelId: String) {
        val keyId = _ui.value.selectedKeyId
        val modelObj = _ui.value.models.firstOrNull { it.id == modelId }
        _ui.update { state ->
            val prevModel = state.models.firstOrNull { it.id == state.selectedModelId }
            val nextNai = if (OnlineImageStudioUtils.isNovelAIModel(modelObj)) {
                val targetVersion = OnlineImageNovelAI.detectVersion(
                    modelId,
                    modelObj?.parameter_schema?.upstream_model,
                )
                if (OnlineImageStudioUtils.isNovelAIModel(prevModel)) {
                    OnlineImageNovelAI.adaptParamsForVersion(state.novelaiParams, targetVersion)
                } else {
                    OnlineImageNovelAI.defaultParamsForVersion(targetVersion)
                }
            } else {
                state.novelaiParams
            }
            val clampedCount = state.count.coerceIn(1, modelObj?.max_count?.coerceAtLeast(1) ?: 4)
            state.copy(selectedModelId = modelId, novelaiParams = nextNai, count = clampedCount)
        }
        if (keyId != null && keyId != 0L) {
            viewModelScope.launch { container.settingsStore.setLastImageSelection(keyId, modelId) }
        }
    }

    fun setPrompt(text: String) { _ui.update { it.copy(prompt = text) } }
    fun setCount(count: Int) { _ui.update { it.copy(count = count.coerceIn(1, 8)) } }
    fun setAspectRatio(ratio: String) { _ui.update { it.copy(aspectRatio = ratio) } }
    fun setResolution(res: String) { _ui.update { it.copy(resolution = res) } }
    fun updateNovelAIParams(transform: (NovelAIParams) -> NovelAIParams) {
        _ui.update { it.copy(novelaiParams = transform(it.novelaiParams)) }
    }

    fun setShowCreateSheet(show: Boolean) {
        if (!show && pendingPortraitGenId == null) {
            pendingPortraitCallback = null
        }
        _ui.update { it.copy(showCreateSheet = show) }
    }
    fun setShowPresetSheet(show: Boolean) {
        _ui.update {
            it.copy(
                showPresetSheet = show,
                pendingSeedReuse = if (!show && it.pendingSeedReuse is PendingSeedReuse.Preset) null else it.pendingSeedReuse,
            )
        }
    }

    fun addReferenceImageUri(uri: Uri, contentResolver: ContentResolver) {
        val maxRefs = (_ui.value.models.firstOrNull { it.id == _ui.value.selectedModelId }?.max_reference_images ?: 5).coerceIn(1, 5)
        if (_ui.value.referenceUploads.size + _ui.value.referenceAssets.size >= maxRefs) {
            container.toastController.show("Max $maxRefs reference images", isError = true)
            return
        }
        viewModelScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
                compressRefBytes(raw)
            }
            if (bytes == null) {
                container.toastController.show("Invalid image", isError = true)
                return@launch
            }
            val item = LocalRefImage(
                id = UUID.randomUUID().toString(),
                fileName = "ref_${_ui.value.referenceUploads.size + 1}.jpg",
                mimeType = "image/jpeg",
                bytes = bytes,
                previewUri = uri,
            )
            _ui.update { it.copy(referenceUploads = it.referenceUploads + item) }
        }
    }

    fun removeReferenceUpload(id: String) {
        _ui.update { it.copy(referenceUploads = it.referenceUploads.filterNot { r -> r.id == id }) }
    }

    fun removeReferenceAsset(ref: OnlineImageReferenceIdDto) {
        _ui.update { it.copy(referenceAssets = it.referenceAssets.filterNot { r -> r == ref }) }
    }

    fun useGenerationAsReference(gen: OnlineImageGenerationDto, imageIndex: Int = 0) {
        _ui.update { state ->
            val ref = OnlineImageReferenceIdDto(gen.id, imageIndex)
            val next = if (ref in state.referenceAssets) state.referenceAssets else (state.referenceAssets + ref).take(5)
            state.copy(
                referenceAssets = next,
                selectedDetail = null,
                showCreateSheet = true,
            )
        }
    }

    fun openCreateWithPrompt(
        promptText: String,
        styleAppend: Boolean = false,
        aspectRatio: String? = null,
    ) {
        pendingPortraitCallback = null
        pendingPortraitGenId = null
        _ui.update { state ->
            val nextPrompt = if (styleAppend && state.prompt.isNotBlank()) {
                "${state.prompt.trim()}, $promptText"
            } else {
                promptText
            }
            val nextRatio = aspectRatio?.takeIf { it.isNotBlank() && !styleAppend } ?: state.aspectRatio
            state.copy(prompt = nextPrompt, aspectRatio = nextRatio, showCreateSheet = true)
        }
    }

    /**
     * Opens the image generator sheet prefilled for a character card portrait and invokes
     * [onCompleted] with the finished image bytes once generation finishes.
     */
    fun openCreateForCardPortrait(
        promptText: String,
        aspectRatio: String? = "2:3",
        onCompleted: suspend (ByteArray) -> Unit,
    ) {
        pendingPortraitCallback = onCompleted
        pendingPortraitGenId = null
        _ui.update { state ->
            state.copy(
                prompt = promptText,
                aspectRatio = aspectRatio?.takeIf { it.isNotBlank() } ?: state.aspectRatio,
                count = 1,
                showCreateSheet = true,
            )
        }
    }

    fun openNovelAICreate() {
        val naiKey = _ui.value.keys.firstOrNull { k -> k.models.any { OnlineImageStudioUtils.isNovelAIModel(it) } }
        val naiModel = _ui.value.models.firstOrNull { OnlineImageStudioUtils.isNovelAIModel(it) }
            ?: naiKey?.models?.firstOrNull { OnlineImageStudioUtils.isNovelAIModel(it) }
        if (naiKey != null && naiKey.id != _ui.value.selectedKeyId) {
            selectKeyInternal(
                keyId = naiKey.id,
                preferredModelId = naiModel?.id,
                preserveNovelaiParams = false,
            )
        } else if (naiModel != null) {
            selectModel(naiModel.id)
        }
        _ui.update { it.copy(showCreateSheet = true) }
    }

    fun submitGeneration() {
        val state = _ui.value
        val keyId = state.selectedKeyId
        val modelObj = state.models.firstOrNull { it.id == state.selectedModelId }
        if (keyId == null || keyId == 0L || modelObj == null) {
            container.toastController.show("Select channel and model first", isError = true)
            return
        }
        if (state.prompt.isBlank()) {
            container.toastController.show("Please enter prompt", isError = true)
            return
        }
        if (state.isSubmitting) return

        viewModelScope.launch {
            _ui.update { it.copy(isSubmitting = true) }
            try {
                val isNai = OnlineImageStudioUtils.isNovelAIModel(modelObj)
                val naiJson = if (isNai) {
                    OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
                        prompt = state.prompt,
                        params = state.novelaiParams,
                        modelId = modelObj.id,
                        hasReferenceImages = state.referenceUploads.isNotEmpty() || state.referenceAssets.isNotEmpty(),
                        isImg2Img = false,
                        upstreamModel = modelObj.parameter_schema?.upstream_model,
                    )
                } else {
                    null
                }

                val created = container.onlineImagesApi.submit(
                    input = OnlineImageSubmitInput(
                        apiKeyId = keyId,
                        provider = modelObj.provider,
                        transport = modelObj.transport,
                        model = modelObj.id,
                        prompt = state.prompt.trim(),
                        count = state.count,
                        aspectRatio = state.aspectRatio,
                        resolution = state.resolution,
                        referenceImages = state.referenceUploads.map {
                            ImageBinaryUpload(it.fileName, it.mimeType, it.bytes)
                        },
                        referenceAssets = state.referenceAssets,
                        novelai = naiJson,
                    ),
                    idempotencyKey = newIdempotencyKey(),
                )
                _ui.update { cur ->
                    cur.copy(
                        isSubmitting = false,
                        showCreateSheet = false,
                        generations = listOf(created) + cur.generations.filterNot { it.id == created.id },
                        totalWorks = cur.totalWorks + 1,
                    )
                }
                container.updateImageWorksTotal(_ui.value.totalWorks)
                if (pendingPortraitCallback != null) {
                    if (OnlineImageStudioUtils.isActiveJobStatus(created.status)) {
                        pendingPortraitGenId = created.id
                    } else {
                        deliverPendingPortraitIfSucceeded(created)
                    }
                }
                ensurePollingActive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _ui.update { it.copy(isSubmitting = false) }
                container.toastController.show(e.message ?: "Submit failed", isError = true)
            }
        }
    }

    fun submitEditorAction(
        target: EditorTarget,
        instruction: String,
        strokes: List<MaskStroke>,
        sourceWidth: Int,
        sourceHeight: Int,
        outpaintAspect: String,
        outpaintResolution: String,
        outpaintAnchor: OutpaintAnchor,
        outpaintScale: Float,
        variationStrength: Double,
    ) {
        val state = _ui.value
        val keyId = state.selectedKeyId ?: target.generation.api_key_id.takeIf { it != 0L }
        val modelObj = state.models.firstOrNull { it.id == state.selectedModelId }
            ?: state.keys.flatMap { it.models }.firstOrNull { it.id == target.generation.model }
        if (keyId == null || keyId == 0L || modelObj == null) {
            container.toastController.show("Model unavailable for editing", isError = true)
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(isSubmitting = true) }
            try {
                var maskUpload: ImageBinaryUpload? = null
                var canvasDto: com.gugachat.app.data.api.OnlineImageCanvasDto? = null
                var promptText = instruction.trim()

                when (target.mode) {
                    ImageEditMode.INPAINT -> {
                        val pngBytes = withContext(Dispatchers.Default) {
                            MaskPngEncoder.encodeMaskPng(sourceWidth, sourceHeight, strokes)
                        } ?: throw IllegalStateException("Please brush editable mask region first")
                        maskUpload = ImageBinaryUpload("mask.png", "image/png", pngBytes)
                        if (promptText.isEmpty()) promptText = target.generation.prompt
                    }
                    ImageEditMode.OUTPAINT -> {
                        val (tW, tH) = OnlineImageStudioUtils.computeCanvasDimensions(outpaintAspect, outpaintResolution, modelObj)
                        canvasDto = OnlineImageCanvasMath.computeOutpaintCanvas(
                            sourceWidth = sourceWidth,
                            sourceHeight = sourceHeight,
                            targetWidth = tW,
                            targetHeight = tH,
                            anchor = outpaintAnchor,
                            imageScale = outpaintScale,
                        )
                        if (promptText.isEmpty()) promptText = "Seamlessly extend the scene outward with matching lighting and details"
                    }
                    ImageEditMode.VARIATION -> {
                        if (promptText.isEmpty()) {
                            promptText = "Create a high-quality creative variation of ${target.generation.prompt}"
                        }
                    }
                    ImageEditMode.EDIT -> {
                        if (promptText.isEmpty()) {
                            throw IllegalStateException("Please enter edit instructions")
                        }
                    }
                }

                val isNai = OnlineImageStudioUtils.isNovelAIModel(modelObj)
                val naiJson = if (isNai) {
                    OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
                        prompt = promptText,
                        params = state.novelaiParams.copy(strength = variationStrength),
                        modelId = modelObj.id,
                        hasReferenceImages = false,
                        isImg2Img = target.mode == ImageEditMode.VARIATION,
                        upstreamModel = modelObj.parameter_schema?.upstream_model,
                    )
                } else {
                    null
                }

                val created = container.onlineImagesApi.submit(
                    input = OnlineImageSubmitInput(
                        apiKeyId = keyId,
                        provider = modelObj.provider,
                        transport = modelObj.transport,
                        model = modelObj.id,
                        prompt = promptText,
                        count = 1,
                        aspectRatio = if (target.mode == ImageEditMode.OUTPAINT) outpaintAspect else target.generation.aspect_ratio,
                        resolution = if (target.mode == ImageEditMode.OUTPAINT) outpaintResolution else target.generation.resolution,
                        action = target.mode.wireAction,
                        sourceGenerationId = target.generation.id,
                        sourceImageIndex = target.imageIndex,
                        mask = maskUpload,
                        canvas = canvasDto,
                        novelai = naiJson,
                    ),
                    idempotencyKey = newIdempotencyKey(),
                )
                _ui.update { cur ->
                    cur.copy(
                        isSubmitting = false,
                        editorTarget = null,
                        selectedDetail = null,
                        generations = listOf(created) + cur.generations.filterNot { it.id == created.id },
                    )
                }
                ensurePollingActive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _ui.update { it.copy(isSubmitting = false) }
                container.toastController.show(e.message ?: "Edit submit failed", isError = true)
            }
        }
    }

    fun setSearchQuery(q: String) {
        _ui.update { it.copy(searchQuery = q) }
    }

    fun setFilter(filter: String) {
        _ui.update { it.copy(activeFilter = filter) }
        refreshGallery()
    }

    fun refreshGallery() {
        viewModelScope.launch {
            _ui.update { it.copy(isLoadingGallery = true) }
            try {
                val isDirectOnly = (container.authSession.value as? AuthSessionState.LoggedIn)?.isDirectApiOnly == true
                val search = _ui.value.searchQuery.trim().ifBlank { null }
                val filter = _ui.value.activeFilter
                val localHist = container.directImageStore.list(search = search, filter = filter)

                val isFiltered = search != null || filter != "all"
                if (isDirectOnly) {
                    val total = localHist.all_total ?: localHist.total
                    if (!isFiltered || localHist.all_total != null) {
                        container.updateImageWorksTotal(total)
                    }
                    _ui.update {
                        it.copy(
                            generations = localHist.items,
                            hasMore = false,
                            nextCursor = null,
                            totalWorks = total,
                            isLoadingGallery = false,
                        )
                    }
                    return@launch
                }

                val res = container.onlineImagesApi.list(
                    OnlineImageListParams(
                        search = search,
                        filter = filter,
                        pageSize = 24,
                    ),
                )
                val merged = (localHist.items + res.items).distinctBy { it.id }
                val total = (res.all_total ?: res.total) + (localHist.all_total ?: localHist.total)
                if (!isFiltered || res.all_total != null) {
                    container.updateImageWorksTotal(total)
                }
                _ui.update {
                    it.copy(
                        generations = merged,
                        hasMore = res.has_more ?: !res.next_cursor.isNullOrBlank(),
                        nextCursor = res.next_cursor,
                        totalWorks = total,
                        isLoadingGallery = false,
                    )
                }
                if (merged.any { OnlineImageStudioUtils.isActiveJobStatus(it.status) }) {
                    ensurePollingActive()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val search = _ui.value.searchQuery.trim().ifBlank { null }
                val filter = _ui.value.activeFilter
                val fallbackLocal = runCatching {
                    container.directImageStore.list(search = search, filter = filter)
                }.getOrNull()
                if (fallbackLocal != null && fallbackLocal.items.isNotEmpty()) {
                    val localTotal = fallbackLocal.all_total ?: fallbackLocal.total
                    container.updateImageWorksTotal(localTotal)
                    _ui.update {
                        it.copy(
                            generations = fallbackLocal.items,
                            hasMore = false,
                            nextCursor = null,
                            totalWorks = localTotal,
                            isLoadingGallery = false,
                        )
                    }
                } else {
                    _ui.update { it.copy(isLoadingGallery = false) }
                    container.toastController.show(e.message ?: "Failed to load gallery", isError = true)
                }
            }
        }
    }

    fun loadMoreGallery() {
        val cursor = _ui.value.nextCursor ?: return
        if (_ui.value.isLoadingMore || !_ui.value.hasMore) return
        viewModelScope.launch {
            _ui.update { it.copy(isLoadingMore = true) }
            try {
                val res = container.onlineImagesApi.list(
                    OnlineImageListParams(
                        search = _ui.value.searchQuery.trim().ifBlank { null },
                        filter = _ui.value.activeFilter,
                        pageSize = 24,
                        cursor = cursor,
                    ),
                )
                _ui.update { cur ->
                    val merged = (cur.generations + res.items).distinctBy { it.id }
                    cur.copy(
                        generations = merged,
                        hasMore = res.has_more ?: !res.next_cursor.isNullOrBlank(),
                        nextCursor = res.next_cursor,
                        isLoadingMore = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                _ui.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    fun openDetail(gen: OnlineImageGenerationDto, index: Int = 0) {
        reuseSeedJob?.cancel()
        _ui.update {
            it.copy(
                selectedDetail = gen,
                detailImageIndex = index,
                detailVersions = listOf(gen),
                isResolvingReuseSeed = false,
                pendingSeedReuse = if (it.pendingSeedReuse is PendingSeedReuse.Generation) null else it.pendingSeedReuse,
            )
        }
        probeDetailSeed(gen, index)
        viewModelScope.launch {
            runCatching {
                val vers = container.onlineImagesApi.versions(gen.id)
                if (vers.isNotEmpty()) {
                    _ui.update { cur ->
                        if (cur.selectedDetail?.id == gen.id) cur.copy(detailVersions = vers) else cur
                    }
                }
            }
        }
    }

    fun closeDetail() {
        detailSeedJob?.cancel()
        reuseSeedJob?.cancel()
        _ui.update {
            it.copy(
                selectedDetail = null,
                detailResolvedSeed = null,
                isResolvingReuseSeed = false,
                pendingSeedReuse = if (it.pendingSeedReuse is PendingSeedReuse.Generation) null else it.pendingSeedReuse,
            )
        }
    }

    fun setDetailImageIndex(idx: Int) {
        _ui.update { it.copy(detailImageIndex = idx) }
        _ui.value.selectedDetail?.let { probeDetailSeed(it, idx) }
    }

    fun openLightbox(gen: OnlineImageGenerationDto, index: Int) { _ui.update { it.copy(lightboxTarget = gen to index) } }
    fun closeLightbox() { _ui.update { it.copy(lightboxTarget = null) } }
    fun openEditor(gen: OnlineImageGenerationDto, index: Int = 0, mode: ImageEditMode = ImageEditMode.EDIT) {
        detailSeedJob?.cancel()
        reuseSeedJob?.cancel()
        _ui.update {
            it.copy(
                editorTarget = EditorTarget(gen, index, mode),
                selectedDetail = null,
                detailResolvedSeed = null,
                isResolvingReuseSeed = false,
            )
        }
    }
    fun closeEditor() { _ui.update { it.copy(editorTarget = null) } }

    private fun cacheResolvedSeed(key: Pair<String, Int>, seed: Long?) {
        synchronized(resolvedSeedCache) {
            if (resolvedSeedCache.size >= 200 && !resolvedSeedCache.containsKey(key)) {
                val oldestKey = resolvedSeedCache.entries.firstOrNull()?.key
                if (oldestKey != null) resolvedSeedCache.remove(oldestKey)
            }
            resolvedSeedCache[key] = seed
        }
    }

    private fun getCachedSeedEntry(key: Pair<String, Int>): Pair<Boolean, Long?> =
        synchronized(resolvedSeedCache) {
            if (resolvedSeedCache.containsKey(key)) true to resolvedSeedCache[key] else false to null
        }

    @OptIn(ExperimentalCoilApi::class)
    private suspend fun readOriginalBytesForSeed(gen: OnlineImageGenerationDto, imageIndex: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            container.directImageStore.readImageBytes(gen.id, imageIndex)?.let { return@withContext it }
            val baseUrl = ServerUrlUtils.normalizeServerUrl(container.settingsState.value.serverUrl)
            if (baseUrl.isNotEmpty()) {
                val relPath = container.onlineImagesApi.contentEndpointPath(
                    id = gen.id,
                    index = imageIndex,
                    variant = "original",
                    revision = gen.updated_at ?: gen.created_at,
                )
                val url = ServerUrlUtils.buildApiUrl(baseUrl, relPath)
                val cached = runCatching {
                    container.imageLoader.diskCache?.openSnapshot(url)?.use { snap ->
                        snap.data.toFile().readBytes()
                    }
                }.getOrNull()
                if (cached != null && cached.isNotEmpty()) return@withContext cached
            }
            container.onlineImagesApi.contentBytes(
                id = gen.id,
                index = imageIndex,
                variant = "original",
                revision = gen.updated_at ?: gen.created_at,
            )
        }

    private fun probeDetailSeed(gen: OnlineImageGenerationDto, index: Int) {
        detailSeedJob?.cancel()
        val safeIdx = index.coerceIn(0, (gen.images.size - 1).coerceAtLeast(0))
        val jsonSeed = OnlineImageNovelAI.extractSeedFromJson(gen.novelai)
        val cacheKey = gen.id to safeIdx
        val (hasCached, cachedSeed) = getCachedSeedEntry(cacheKey)
        if (hasCached) {
            _ui.update { cur ->
                if (cur.selectedDetail?.id == gen.id && cur.detailImageIndex == index) {
                    cur.copy(detailResolvedSeed = cachedSeed ?: jsonSeed)
                } else {
                    cur
                }
            }
            return
        }

        _ui.update { cur ->
            if (cur.selectedDetail?.id == gen.id && cur.detailImageIndex == index) {
                cur.copy(detailResolvedSeed = jsonSeed)
            } else {
                cur
            }
        }

        val shouldProbePng = OnlineImageStudioUtils.isNovelAIGeneration(gen) &&
            gen.images.isNotEmpty() &&
            (jsonSeed == null || gen.images.size > 1)
        if (!shouldProbePng) return

        detailSeedJob = viewModelScope.launch {
            val pngSeed = try {
                val bytes = readOriginalBytesForSeed(gen, safeIdx) ?: return@launch
                val extracted = withContext(Dispatchers.Default) {
                    OnlineImageNovelAI.extractSeedFromPngBytes(bytes)
                }
                cacheResolvedSeed(cacheKey, extracted)
                extracted
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return@launch
            }
            val effective = pngSeed ?: jsonSeed
            _ui.update { cur ->
                if (cur.selectedDetail?.id == gen.id && cur.detailImageIndex == index) {
                    cur.copy(detailResolvedSeed = effective)
                } else {
                    cur
                }
            }
        }
    }

    fun requestReuseParamsToCreate(gen: OnlineImageGenerationDto, imageIndex: Int = _ui.value.detailImageIndex) {
        if (_ui.value.isResolvingReuseSeed) return
        val safeIdx = imageIndex.coerceIn(0, (gen.images.size - 1).coerceAtLeast(0))
        val jsonSeed = OnlineImageNovelAI.extractSeedFromJson(gen.novelai)
        val cacheKey = gen.id to safeIdx
        val (hasCached, cachedSeed) = getCachedSeedEntry(cacheKey)

        if (hasCached) {
            val effective = cachedSeed ?: jsonSeed
            if (effective != null) {
                _ui.update { it.copy(pendingSeedReuse = PendingSeedReuse.Generation(gen, safeIdx, effective)) }
            } else {
                reuseParamsToCreate(gen, reuseSeed = false, resolvedSeed = null)
            }
            return
        }

        if (jsonSeed != null && gen.images.size <= 1) {
            _ui.update { it.copy(pendingSeedReuse = PendingSeedReuse.Generation(gen, safeIdx, jsonSeed)) }
            return
        }

        val shouldProbePng = OnlineImageStudioUtils.isNovelAIGeneration(gen) && gen.images.isNotEmpty()
        if (!shouldProbePng) {
            if (jsonSeed != null) {
                _ui.update { it.copy(pendingSeedReuse = PendingSeedReuse.Generation(gen, safeIdx, jsonSeed)) }
            } else {
                reuseParamsToCreate(gen, reuseSeed = false, resolvedSeed = null)
            }
            return
        }

        reuseSeedJob?.cancel()
        reuseSeedJob = viewModelScope.launch {
            _ui.update { it.copy(isResolvingReuseSeed = true) }
            val resolved: Long? = try {
                val pngSeed = withTimeoutOrNull(3_000L) {
                    val bytes = readOriginalBytesForSeed(gen, safeIdx) ?: return@withTimeoutOrNull null
                    val extracted = withContext(Dispatchers.Default) {
                        OnlineImageNovelAI.extractSeedFromPngBytes(bytes)
                    }
                    cacheResolvedSeed(cacheKey, extracted)
                    extracted
                }
                pngSeed ?: jsonSeed
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                jsonSeed
            } finally {
                _ui.update { it.copy(isResolvingReuseSeed = false) }
            }
            if (_ui.value.selectedDetail?.id == gen.id && _ui.value.detailImageIndex == imageIndex) {
                _ui.update { it.copy(detailResolvedSeed = resolved) }
            }
            if (resolved != null) {
                _ui.update { it.copy(pendingSeedReuse = PendingSeedReuse.Generation(gen, safeIdx, resolved)) }
            } else {
                reuseParamsToCreate(gen, reuseSeed = false, resolvedSeed = null)
            }
        }
    }

    fun requestApplyPreset(preset: OnlineImagePresetDto, toastText: String) {
        val seed = OnlineImageNovelAI.extractSeedFromJson(preset.novelai)
        if (seed != null) {
            _ui.update { it.copy(pendingSeedReuse = PendingSeedReuse.Preset(preset, toastText, seed)) }
        } else {
            applyPreset(preset, toastText, reuseSeed = false)
        }
    }

    fun confirmSeedReuse(reuseSeed: Boolean) {
        val pending = _ui.value.pendingSeedReuse ?: return
        _ui.update { it.copy(pendingSeedReuse = null) }
        when (pending) {
            is PendingSeedReuse.Generation -> reuseParamsToCreate(
                gen = pending.generation,
                reuseSeed = reuseSeed,
                resolvedSeed = pending.seed,
            )
            is PendingSeedReuse.Preset -> applyPreset(
                preset = pending.preset,
                toastText = pending.toastText,
                reuseSeed = reuseSeed,
            )
        }
    }

    fun dismissSeedReuse() {
        _ui.update { it.copy(pendingSeedReuse = null) }
    }

    fun regenerate(genId: String) {
        viewModelScope.launch {
            try {
                val created = container.onlineImagesApi.regenerate(genId)
                _ui.update { cur ->
                    cur.copy(
                        selectedDetail = null,
                        detailResolvedSeed = null,
                        generations = listOf(created) + cur.generations.filterNot { it.id == created.id },
                    )
                }
                ensurePollingActive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "Regenerate failed", isError = true)
            }
        }
    }

    fun reuseParamsToCreate(
        gen: OnlineImageGenerationDto,
        reuseSeed: Boolean = true,
        resolvedSeed: Long? = null,
    ) {
        detailSeedJob?.cancel()
        reuseSeedJob?.cancel()
        val parsedNai = gen.novelai?.let { raw ->
            runCatching { OnlineImageNovelAI.parseNovelAIParams(raw, modelId = gen.model) }.getOrNull()
        }
        val nextNai = when {
            parsedNai != null -> OnlineImageNovelAI.applySeedDecision(parsedNai, reuseSeed, resolvedSeed)
            OnlineImageStudioUtils.isNovelAIGeneration(gen) -> {
                val defaults = OnlineImageNovelAI.defaultParamsForVersion(OnlineImageNovelAI.detectVersion(gen.model))
                OnlineImageNovelAI.applySeedDecision(defaults, reuseSeed, resolvedSeed)
            }
            else -> null
        }
        val targetModelId = gen.model.takeIf { it.isNotBlank() }
        _ui.update { state ->
            state.copy(
                selectedModelId = targetModelId ?: state.selectedModelId,
                prompt = gen.prompt,
                count = gen.requested_count.coerceIn(1, 8),
                aspectRatio = gen.aspect_ratio.ifBlank { "auto" },
                resolution = gen.resolution.ifBlank { "auto" },
                novelaiParams = nextNai ?: state.novelaiParams,
                selectedDetail = null,
                detailResolvedSeed = null,
                isResolvingReuseSeed = false,
                pendingSeedReuse = null,
                showCreateSheet = true,
            )
        }
        if (gen.api_key_id != 0L && gen.api_key_id != _ui.value.selectedKeyId) {
            selectKeyInternal(
                keyId = gen.api_key_id,
                preferredModelId = targetModelId,
                preserveNovelaiParams = nextNai != null,
            )
        }
    }

    fun deleteGeneration(id: String) {
        viewModelScope.launch {
            try {
                container.onlineImagesApi.remove(id)
                val updated = _ui.updateAndGet { cur ->
                    val rem = cur.generations.filterNot { it.id == id }
                    val nextTotal = (cur.totalWorks - 1).coerceAtLeast(rem.size)
                    cur.copy(
                        generations = rem,
                        totalWorks = nextTotal,
                        selectedDetail = if (cur.selectedDetail?.id == id) null else cur.selectedDetail,
                        selectedBatchIds = cur.selectedBatchIds - id,
                    )
                }
                container.updateImageWorksTotal(updated.totalWorks)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "Delete failed", isError = true)
            }
        }
    }

    fun toggleBatchMode() {
        _ui.update { cur -> cur.copy(batchMode = !cur.batchMode, selectedBatchIds = emptySet()) }
    }

    fun toggleBatchSelection(id: String) {
        _ui.update { cur ->
            val next = if (id in cur.selectedBatchIds) cur.selectedBatchIds - id else cur.selectedBatchIds + id
            cur.copy(selectedBatchIds = next)
        }
    }

    fun selectAllBatch() {
        _ui.update { cur -> cur.copy(selectedBatchIds = cur.generations.map { it.id }.toSet()) }
    }

    fun clearBatchSelection() {
        _ui.update { it.copy(selectedBatchIds = emptySet()) }
    }

    fun batchDeleteSelected() {
        val ids = _ui.value.selectedBatchIds.toList()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            _ui.update { it.copy(isBatchBusy = true) }
            try {
                ids.forEach { id ->
                    try {
                        container.onlineImagesApi.remove(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
                refreshGallery()
                _ui.update { it.copy(batchMode = false, selectedBatchIds = emptySet(), isBatchBusy = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _ui.update { it.copy(isBatchBusy = false) }
                container.toastController.show(e.message ?: "Batch delete failed", isError = true)
            }
        }
    }

    fun batchDownloadZip(uri: Uri, contentResolver: ContentResolver, successToast: String) {
        val ids = _ui.value.selectedBatchIds.toList()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            _ui.update { it.copy(isBatchBusy = true) }
            try {
                val bytes = container.onlineImagesApi.batchDownloadZip(ids)
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("Cannot write ZIP")
                }
                container.toastController.show(successToast)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "ZIP download failed", isError = true)
            } finally {
                _ui.update { it.copy(isBatchBusy = false) }
            }
        }
    }

    fun saveImageToGallery(context: Context, genId: String, imageIndex: Int, successToast: String) {
        viewModelScope.launch {
            try {
                val bytes = container.onlineImagesApi.contentBytes(genId, imageIndex, variant = "original")
                withContext(Dispatchers.IO) {
                    val fileName = "GuGuChat_${genId.take(8)}_$imageIndex.png"
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/GuGuChat")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: error("MediaStore insert failed")
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                    }
                }
                container.toastController.show(successToast)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "Save failed", isError = true)
            }
        }
    }

    fun shareImage(context: Context, genId: String, imageIndex: Int) {
        viewModelScope.launch {
            try {
                val bytes = container.onlineImagesApi.contentBytes(genId, imageIndex, variant = "original")
                val uri = withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "share_images").apply { mkdirs() }
                    val file = File(dir, "share_${genId.take(8)}_$imageIndex.png")
                    file.writeBytes(bytes)
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Share Image"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "Share failed", isError = true)
            }
        }
    }

    // ==================== Presets CRUD ====================

    fun loadPresets() {
        viewModelScope.launch {
            try {
                val res = container.onlineImagesApi.listPresets()
                _ui.update { it.copy(presets = res.items) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    fun createPreset(name: String, includePrompt: Boolean, successToast: String) {
        val state = _ui.value
        val modelObj = state.models.firstOrNull { it.id == state.selectedModelId } ?: return
        val keyId = state.selectedKeyId
        if (name.isBlank()) return
        viewModelScope.launch {
            try {
                val isNai = OnlineImageStudioUtils.isNovelAIModel(modelObj)
                val input = OnlineImagePresetInputDto(
                    name = name.trim(),
                    api_key_id = keyId,
                    provider = modelObj.provider,
                    model = modelObj.id,
                    aspect_ratio = state.aspectRatio,
                    resolution = state.resolution,
                    requested_count = state.count,
                    include_prompt = includePrompt,
                    prompt = if (includePrompt) state.prompt else null,
                    novelai = if (isNai) {
                        OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
                            prompt = state.prompt,
                            params = state.novelaiParams,
                            modelId = modelObj.id,
                            upstreamModel = modelObj.parameter_schema?.upstream_model,
                        )
                    } else {
                        null
                    },
                )
                val created = container.onlineImagesApi.createPreset(input)
                _ui.update { cur -> cur.copy(presets = listOf(created) + cur.presets) }
                container.toastController.show(successToast)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "Save preset failed", isError = true)
            }
        }
    }

    fun applyPreset(
        preset: OnlineImagePresetDto,
        toastText: String,
        reuseSeed: Boolean = true,
    ) {
        val parsedNai = preset.novelai?.let { raw ->
            runCatching { OnlineImageNovelAI.parseNovelAIParams(raw, modelId = preset.model) }.getOrNull()
        }?.let { params ->
            OnlineImageNovelAI.applySeedDecision(params, reuseSeed, params.seed)
        }
        val targetModelId = preset.model.takeIf { it.isNotBlank() }
        _ui.update { state ->
            state.copy(
                selectedModelId = targetModelId ?: state.selectedModelId,
                aspectRatio = preset.aspect_ratio.ifBlank { "auto" },
                resolution = preset.resolution.ifBlank { "auto" },
                count = preset.requested_count.coerceIn(1, 8),
                prompt = if (preset.include_prompt && !preset.prompt.isNullOrBlank()) preset.prompt else state.prompt,
                novelaiParams = parsedNai ?: state.novelaiParams,
                showPresetSheet = false,
                pendingSeedReuse = null,
            )
        }
        val targetKey = preset.api_key_id?.takeIf { it != 0L }
        if (targetKey != null && targetKey != _ui.value.selectedKeyId) {
            selectKeyInternal(
                keyId = targetKey,
                preferredModelId = targetModelId,
                preserveNovelaiParams = parsedNai != null,
            )
        }
        container.toastController.show(toastText)
    }

    fun deletePreset(id: String, toastText: String) {
        viewModelScope.launch {
            try {
                container.onlineImagesApi.deletePreset(id)
                _ui.update { cur -> cur.copy(presets = cur.presets.filterNot { it.id == id }) }
                container.toastController.show(toastText)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                container.toastController.show(e.message ?: "Delete preset failed", isError = true)
            }
        }
    }

    private fun ensurePollingActive() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (true) {
                val activeIds = _ui.value.generations.filter { OnlineImageStudioUtils.isActiveJobStatus(it.status) }.map { it.id }
                if (activeIds.isEmpty()) break
                delay(2400L)
                for (id in activeIds) {
                    try {
                        val fresh = container.onlineImagesApi.get(id)
                        val updatedState = _ui.updateAndGet { cur ->
                            cur.copy(
                                generations = cur.generations.map { if (it.id == id) fresh else it },
                                selectedDetail = if (cur.selectedDetail?.id == id) fresh else cur.selectedDetail,
                            )
                        }
                        if (updatedState.selectedDetail?.id == id &&
                            updatedState.detailResolvedSeed == null &&
                            fresh.images.isNotEmpty()
                        ) {
                            probeDetailSeed(fresh, updatedState.detailImageIndex)
                        }
                        if (id == pendingPortraitGenId && !OnlineImageStudioUtils.isActiveJobStatus(fresh.status)) {
                            deliverPendingPortraitIfSucceeded(fresh)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private suspend fun deliverPendingPortraitIfSucceeded(generation: OnlineImageGenerationDto) {
        val callback = pendingPortraitCallback
        pendingPortraitCallback = null
        pendingPortraitGenId = null
        if (callback == null) return
        val status = generation.status.lowercase()
        if (status != "completed" && status != "succeeded") return
        val bytes = runCatching {
            container.onlineImagesApi.contentBytes(generation.id, 0, variant = "original")
        }.getOrNull() ?: return
        callback(bytes)
    }

    private fun compressRefBytes(raw: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        var w = bounds.outWidth
        var h = bounds.outHeight
        while (max(w, h) > 2048) {
            sample *= 2; w /= 2; h /= 2
        }
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
        bmp.recycle()
        return baos.toByteArray()
    }
}
