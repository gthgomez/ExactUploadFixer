package com.exactuploadfixer.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.exactuploadfixer.billing.BillingGateway
import com.exactuploadfixer.R
import com.exactuploadfixer.domain.FixConstraints
import com.exactuploadfixer.domain.FixResult
import com.exactuploadfixer.domain.Preset
import com.exactuploadfixer.domain.UploadFixerEngine
import com.exactuploadfixer.processing.ImageFormat
import com.exactuploadfixer.processing.ImageFormatProbe
import kotlinx.coroutines.launch

/**
 * Single ViewModel for the whole app (3-screen linear flow).
 *
 * Isolation rules (ChatGPT Step 6):
 *   - Never imports anything from processing.* EXCEPT ImageFormat/ImageFormatProbe:
 *     pick-time classification must use the SAME probe the engine uses, so the
 *     picker and engine can never disagree about a file (the earlier mirrored
 *     local header check drifted — see PR #12 review). Engine internals
 *     (ImageProcessor, compression) remain invisible.
 *   - Knows UploadFixerEngine (domain interface), not ImageProcessor (impl)
 *   - Knows BillingGateway (interface), not PlayBillingGateway (impl)
 *   - UI reads uiState; never calls engine or billing directly
 *
 * Billing failure handling:
 *   If billing.connect() throws (offline, Play unavailable), free tier still works.
 *   isProUnlocked stays false — presets are locked, manual entry is not.
 */
class MainViewModel(
    application: Application,
    private val engine: UploadFixerEngine,
    private val billing: BillingGateway
) : AndroidViewModel(application) {

    private val contentResolver = application.contentResolver
    private val prefs = application.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE)

    /** In-flight processing job — cancelled when the flow is left or reset. */
    private var processJob: kotlinx.coroutines.Job? = null

    /**
     * Monotonic id assigned to each processing run. A run may only publish
     * results or run terminal cleanup while it is still the newest request.
     * A superseded run's cancellation cleanup is dispatched asynchronously and
     * must never clear the newer run's in-flight state.
     *
     * Confined to `Dispatchers.Main`: every reader/writer is a UI callback or
     * the `viewModelScope` collector (which runs in the launching Main context
     * even though the engine's upstream work is on `flowOn(Dispatchers.IO)`),
     * so a plain `Long` is race-free here.
     */
    private var processRequestId = 0L

    var uiState by mutableStateOf(
        AppUiState(
            screen = if (application.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE).getBoolean("onboarding_completed", false)) {
                AppScreen.Pick
            } else {
                AppScreen.Onboarding
            }
        )
    )
        private set

    fun onOnboardingCompleted() {
        prefs.edit().putBoolean("onboarding_completed", true).apply()
        uiState = uiState.copy(screen = AppScreen.Pick)
    }

    private companion object {
        // Matches the engine's bounded search budget so UI progress advances steadily.
        const val PROCESSING_PROGRESS_STEPS = 48f

    }

    init {
        // Observe billing state and push into UI state
        viewModelScope.launch {
            billing.isProUnlocked.collect { unlocked ->
                uiState = uiState.copy(isProUnlocked = unlocked)
            }
        }
        viewModelScope.launch {
            billing.pendingPurchase.collect { pending ->
                uiState = uiState.copy(pendingPurchase = pending)
            }
        }
        viewModelScope.launch {
            billing.priceLabel.collect { label ->
                uiState = uiState.copy(priceLabel = label)
            }
        }
        // Connect and check entitlement — failures are silent (free tier still works)
        viewModelScope.launch {
            try {
                billing.connect()
                billing.refreshEntitlement()
            } catch (e: Exception) {
                // Billing unavailable — isProUnlocked remains false
            }
        }
    }

    // ── Pick screen ──────────────────────────────────────────────────────────

    fun onPhotoPicked(uri: Uri?) {
        uri ?: return

        // A new pick invalidates any in-flight run for the previous photo
        cancelProcessing()

        // Reject bad files before navigating away from PickScreen, with the
        // SAME classification the engine uses (one stream open): an
        // unopenable/empty source (revoked grant, dead cloud provider) is a
        // read failure, not a format problem — a declared MIME type is never
        // sufficient on its own (mislabeled files are common).
        // classify catches all stream failures internally and never throws.
        val pickProblem = when (ImageFormat.classify(getApplication(), uri)) {
            ImageFormatProbe.Unreadable ->
                getApplication<Application>().getString(R.string.pick_error_unreadable)
            ImageFormatProbe.Unsupported ->
                getApplication<Application>().getString(R.string.pick_error_unsupported_format)
            is ImageFormatProbe.Supported -> null
        }

        if (pickProblem != null) {
            uiState = uiState.copy(pickError = pickProblem)
            return
        }

        // Read source file size for display in Edit/Result screens
        val sizeBytes: Long? = try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { s -> s > 0 } }
        } catch (_: Exception) { null }

        uiState = uiState.copy(
            selectedUri = uri,
            sourceSizeBytes = sizeBytes,
            screen = AppScreen.Edit,
            pickError = null,
            editError = null,
            result = null,
            resultFailure = null,
            maxSizeKbInput = "",
            widthInput = "",
            heightInput = "",
            selectedPreset = null,
            fitMode = com.exactuploadfixer.domain.FitMode.DEFAULT
        )
    }

    // ── Edit screen ──────────────────────────────────────────────────────────

    fun onMaxSizeChanged(value: String) {
        // 8 digits: preset fills like "10000" (passport 10 MB ceiling) must
        // survive editing — 4 digits truncated them to "1000".
        val filtered = value.filter { it.isDigit() }.take(8)
        uiState = uiState.copy(maxSizeKbInput = filtered, selectedPreset = null, editError = null)
    }

    fun onWidthChanged(value: String) {
        val filtered = value.filter { it.isDigit() }.take(4)
        uiState = uiState.copy(widthInput = filtered, selectedPreset = null, editError = null)
    }

    fun onHeightChanged(value: String) {
        val filtered = value.filter { it.isDigit() }.take(4)
        uiState = uiState.copy(heightInput = filtered, selectedPreset = null, editError = null)
    }

    /** Chooses how exact dimensions are applied (only meaningful with dimensions). */
    fun onFitModeChanged(mode: com.exactuploadfixer.domain.FitMode) {
        uiState = uiState.copy(fitMode = mode, editError = null)
    }

    fun onPresetSelected(preset: Preset) {
        // Fill the size field with a conservative DECIMAL KB value derived from the
        // preset's exact byte cap, rounded DOWN so that editing a field afterwards
        // (which clears the preset and falls back to this number) can only ever
        // LOWER the effective limit — never silently exceed the sourced cap.
        // Processing itself uses preset.maxBytes directly (see onProcessClick).
        val conservativeKb = preset.maxBytes / FixConstraints.BYTES_PER_KB
        uiState = uiState.copy(
            selectedPreset = preset,
            widthInput = preset.width.toString(),
            heightInput = preset.height.toString(),
            maxSizeKbInput = conservativeKb.toString(),
            editError = null
        )
    }

    fun onProcessClick() {
        if (uiState.isProcessing) return
        val uri = uiState.selectedUri ?: return

        // Presets carry exact, source-verified byte bounds — use them directly so
        // the KB field never round-trips the limits lossily (e.g. DV 240,000
        // bytes; passport renewal 55,296–10,000,000). Free-typed values are
        // decimal KB: 1 KB = 1,000 bytes (see FixConstraints).
        val selectedPreset = uiState.selectedPreset
        val maxBytes = selectedPreset?.maxBytes
            ?: uiState.maxSizeKbInput.toLongOrNull()?.let { it * FixConstraints.BYTES_PER_KB }
        if (maxBytes == null || maxBytes <= 0L) {
            uiState = uiState.copy(editError = "Enter a valid max file size in KB")
            return
        }
        val minBytes = selectedPreset?.minBytes ?: 0L

        val w = uiState.widthInput.toIntOrNull()
        val h = uiState.heightInput.toIntOrNull()
        if ((w == null) != (h == null)) {
            uiState = uiState.copy(editError = "Enter both width and height, or leave both empty")
            return
        }
        if ((w ?: 1) <= 0 || (h ?: 1) <= 0) {
            uiState = uiState.copy(editError = "Width and height must be positive")
            return
        }

        val constraints = FixConstraints(
            maxBytes = maxBytes,
            minBytes = minBytes,
            targetWidth = w,
            targetHeight = h,
            fitMode = uiState.fitMode
        )
        // Claim a new request id up front: this run — and only this run — may
        // publish state or run terminal cleanup. A superseded run's late
        // cancellation cleanup (dispatched after this call returns) must not
        // clear the newer run's isProcessing, or it would re-enable the Fix
        // button mid-process and defeat the re-entry guard below.
        val requestId = ++processRequestId
        uiState = uiState.copy(
            isProcessing = true,
            editError = null,
            currentQuality = null,
            processingProgress = 0f,
            isFallback = false
        )

        // Cancel any stale in-flight run before starting a new one so engine
        // emissions from the old constraints can never land in the new state.
        processJob?.cancel()
        processJob = viewModelScope.launch {
            var testedProbeCount = 0f
            try {
                engine.process(uri, constraints).collect { result ->
                    // Defense in depth: cancellation already stops stale
                    // emissions, but never let a superseded run write state.
                    if (requestId != processRequestId) return@collect
                    uiState = when (result) {
                    is FixResult.Processing -> {
                        testedProbeCount += 1f
                        uiState.copy(
                            currentQuality = result.quality,
                            processingProgress = (testedProbeCount / PROCESSING_PROGRESS_STEPS).coerceAtMost(0.95f)
                        )
                    }
                    is FixResult.Fallback -> uiState.copy(
                        isFallback = true,
                        processingProgress = uiState.processingProgress ?: 0f
                    )
                    is FixResult.Success -> uiState.copy(
                        isProcessing = false,
                        isFallback = false,
                        currentQuality = null,
                        processingProgress = 1f,
                        result = result.image,
                        resultFailure = null,
                        screen = AppScreen.Result
                    )
                    is FixResult.Degraded -> uiState.copy(
                        isProcessing = false,
                        isFallback = true,
                        currentQuality = null,
                        processingProgress = 1f,
                        result = result.image,
                        resultFailure = null,
                        screen = AppScreen.Result
                    )
                    is FixResult.Failure -> uiState.copy(
                        isProcessing = false,
                        currentQuality = null,
                        processingProgress = 1f,
                        result = null,
                        resultFailure = result.reason,
                        screen = AppScreen.Result
                    )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Superseded or torn down — leave state cleanup to the caller
                throw e
            } catch (_: Exception) {
                // Belt-and-braces: the engine contract says failures are emissions,
                // but an unexpected throw must still become a recoverable failure.
                // Only publish if this run is still the owner.
                if (requestId == processRequestId) {
                    uiState = uiState.copy(
                        isProcessing = false,
                        currentQuality = null,
                        processingProgress = 1f,
                        result = null,
                        resultFailure = com.exactuploadfixer.domain.FixFailure.DecodeFailed,
                        screen = AppScreen.Result
                    )
                }
            } finally {
                // Only the owning run may clear in-flight state: a superseded
                // run's cleanup must not clobber a newer run that has already
                // claimed isProcessing = true.
                if (requestId == processRequestId && uiState.isProcessing) {
                    uiState = uiState.copy(isProcessing = false, currentQuality = null)
                }
            }
        }
    }

    private fun cancelProcessing() {
        // Orphan any in-flight run first: its late cleanup must not touch the
        // state of whatever run comes next.
        processRequestId++
        processJob?.cancel()
        processJob = null
        if (uiState.isProcessing) {
            uiState = uiState.copy(isProcessing = false, currentQuality = null, processingProgress = null)
        }
    }

    // ── Result screen ────────────────────────────────────────────────────────

    fun onBackToEdit() {
        cancelProcessing()
        uiState = uiState.copy(
            screen = AppScreen.Edit,
            result = null,
            resultFailure = null,
            isFallback = false,
            currentQuality = null,
            processingProgress = null
        )
    }

    fun onStartOver() {
        // Reset everything except billing state
        cancelProcessing()
        uiState = AppUiState(
            isProUnlocked = uiState.isProUnlocked,
            pendingPurchase = uiState.pendingPurchase,
            priceLabel = uiState.priceLabel
        )
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    /**
     * Called from MainActivity.onResume(). Re-establishes billing connection if
     * it dropped while the app was backgrounded, then re-verifies entitlement.
     * Overlay contract: "queryPurchasesAsync on every onResume — never rely on cached state."
     */
    fun onResume() {
        refreshBillingEntitlement()
    }

    fun refreshBillingEntitlement() {
        viewModelScope.launch {
            try {
                billing.connect()
                billing.refreshEntitlement()
            } catch (e: Exception) {
                // Billing unavailable — free tier continues to work
            }
        }
    }

    // ── Billing ──────────────────────────────────────────────────────────────

    fun buyPro(activity: Activity): Boolean = billing.launchPurchase(activity)

    override fun onCleared() {
        super.onCleared()
        billing.dispose()
    }
}
