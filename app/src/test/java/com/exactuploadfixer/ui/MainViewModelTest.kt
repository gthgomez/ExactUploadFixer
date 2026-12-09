package com.exactuploadfixer.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.exactuploadfixer.domain.FixConstraints
import com.exactuploadfixer.domain.FixDegradation
import com.exactuploadfixer.domain.FixFailure
import com.exactuploadfixer.domain.FixResult
import com.exactuploadfixer.domain.ProcessedImage
import com.exactuploadfixer.domain.PRESETS
import com.exactuploadfixer.fakes.FakeBillingGateway
import com.exactuploadfixer.fakes.FakeUploadFixerEngine
import com.exactuploadfixer.fakes.fakeFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

/**
 * Unit tests for [MainViewModel].
 *
 * Uses Robolectric so that android.net.Uri is available on the JVM.
 * Uses StandardTestDispatcher so coroutine execution is explicit —
 * call advanceUntilIdle() after each action before asserting state.
 *
 * State is read directly via vm.uiState (mutableStateOf) — no Turbine needed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val cleanupFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("onboarding_completed", true)
            .apply()
    }

    @After
    fun tearDown() {
        cleanupFiles.forEach { it.delete() }
        cleanupFiles.clear()
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
        Dispatchers.resetMain()
    }

    private fun buildVm(
        engine: com.exactuploadfixer.domain.UploadFixerEngine = FakeUploadFixerEngine(),
        billing: FakeBillingGateway = FakeBillingGateway()
    ) = MainViewModel(
        ApplicationProvider.getApplicationContext<Application>(),
        engine,
        billing
    )

    private val context: android.content.Context =
        androidx.test.core.app.ApplicationProvider.getApplicationContext()

    private fun buildJpegUri(): Uri {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val file = File(context.cacheDir, "vm_test_${System.nanoTime()}.jpg")
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        bitmap.recycle()
        cleanupFiles += file
        return Uri.fromFile(file)
    }

    // ── Initial state ─────────────────────────────────────────────────────────

    @Test
    fun `initial state is Pick screen not processing not pro`() = runTest(testDispatcher) {
        val vm = buildVm()
        advanceUntilIdle()

        assertEquals(AppScreen.Pick, vm.uiState.screen)
        assertFalse(vm.uiState.isProcessing)
        assertFalse(vm.uiState.isProUnlocked)
        assertNull(vm.uiState.selectedUri)
        assertNull(vm.uiState.result)
        assertNull(vm.uiState.resultFailure)
    }

    // ── Onboarding ────────────────────────────────────────────────────────────

    @Test
    fun `initial state is Onboarding screen when preference is false`() = runTest(testDispatcher) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("onboarding_completed", false)
            .apply()

        val vm = buildVm()
        advanceUntilIdle()

        assertEquals(AppScreen.Onboarding, vm.uiState.screen)
    }

    @Test
    fun `onOnboardingCompleted writes preference and transitions to Pick screen`() = runTest(testDispatcher) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("onboarding_completed", false)
            .apply()

        val vm = buildVm()
        advanceUntilIdle()

        assertEquals(AppScreen.Onboarding, vm.uiState.screen)

        vm.onOnboardingCompleted()
        advanceUntilIdle()

        assertEquals(AppScreen.Pick, vm.uiState.screen)
        assertTrue(
            context.getSharedPreferences("exact_upload_fixer_prefs", Context.MODE_PRIVATE)
                .getBoolean("onboarding_completed", false)
        )
    }

    // ── onPhotoPicked ─────────────────────────────────────────────────────────

    @Test
    fun `onPhotoPicked with valid URI advances to Edit screen`() = runTest(testDispatcher) {
        val vm = buildVm()
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)

        assertEquals(AppScreen.Edit, vm.uiState.screen)
        assertEquals(jpegUri, vm.uiState.selectedUri)
    }

    @Test
    fun `onPhotoPicked with null URI is ignored`() = runTest(testDispatcher) {
        val vm = buildVm()
        vm.onPhotoPicked(null)

        assertEquals(AppScreen.Pick, vm.uiState.screen)
        assertNull(vm.uiState.selectedUri)
    }

    @Test
    fun `onPhotoPicked clears previous result and error`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        // Simulate a prior result by picking, filling, processing
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onMaxSizeChanged("500")
        vm.onProcessClick()
        advanceUntilIdle()

        // Pick a new photo — should reset
        vm.onPhotoPicked(jpegUri)
        assertNull(vm.uiState.result)
        assertNull(vm.uiState.resultFailure)
        assertNull(vm.uiState.editError)
        assertEquals("", vm.uiState.maxSizeKbInput)
    }

    @Test
    fun `onPhotoPicked accepts a PNG file`() = runTest(testDispatcher) {
        val vm = buildVm()
        val file = File(context.cacheDir, "vm_test_png_\${System.nanoTime()}.png")
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        cleanupFiles += file

        vm.onPhotoPicked(Uri.fromFile(file))

        assertEquals(AppScreen.Edit, vm.uiState.screen)
    }

    @Test
    fun `onPhotoPicked rejects a GIF file with explicit error`() = runTest(testDispatcher) {
        val vm = buildVm()
        val file = File(context.cacheDir, "vm_test_gif_\${System.nanoTime()}.gif")
        FileOutputStream(file).use { it.write("GIF89a.......".toByteArray()) }
        cleanupFiles += file

        vm.onPhotoPicked(Uri.fromFile(file))

        assertEquals(AppScreen.Pick, vm.uiState.screen)
        assertNotNull(vm.uiState.pickError)
        assertNull(vm.uiState.selectedUri)
        // Unsupported header must surface the FORMAT message, not a read error
        assertEquals(
            context.getString(com.exactuploadfixer.R.string.pick_error_unsupported_format),
            vm.uiState.pickError
        )
    }

    @Test
    fun `onPhotoPicked reports an unreadable uri as a read failure not unsupported`() =
        runTest(testDispatcher) {
            val vm = buildVm()
            // Nonexistent path: the provider cannot open the stream at all —
            // the same shape as a revoked grant or dead cloud provider.
            val missing = File(context.cacheDir, "vm_test_missing_" + System.nanoTime() + ".jpg")
            vm.onPhotoPicked(Uri.fromFile(missing))

            assertEquals(AppScreen.Pick, vm.uiState.screen)
            assertNull(vm.uiState.selectedUri)
            assertEquals(
                context.getString(com.exactuploadfixer.R.string.pick_error_unreadable),
                vm.uiState.pickError
            )
        }

    // ── onProcessClick — success path ─────────────────────────────────────────

    @Test
    fun `onProcessClick with valid inputs sets isProcessing then delivers success`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val vm = buildVm(engine = engine)
            val jpegUri = buildJpegUri()
            vm.onPhotoPicked(jpegUri)
            vm.onMaxSizeChanged("500")

            vm.onProcessClick()
            // Before advancing: engine hasn't run yet
            assertTrue(vm.uiState.isProcessing)

            advanceUntilIdle()
            // After: result delivered
            assertFalse(vm.uiState.isProcessing)
            assertNotNull(vm.uiState.result)
            assertNull(vm.uiState.resultFailure)
            assertEquals(AppScreen.Result, vm.uiState.screen)
        }

    @Test
    fun `onProcessClick passes correct constraints to engine`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onMaxSizeChanged("300")
        vm.onWidthChanged("600")
        vm.onHeightChanged("600")

        vm.onProcessClick()
        advanceUntilIdle()

        val constraints = engine.lastConstraints
        assertNotNull(constraints)
        // Decimal KB policy: "300" KB = 300,000 bytes, not 307,200
        assertEquals(300_000L, constraints!!.maxBytes)
        assertEquals(600, constraints.targetWidth)
        assertEquals(600, constraints.targetHeight)
    }

    @Test
    fun `onProcessClick calls engine exactly once per click`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onMaxSizeChanged("500")

        vm.onProcessClick()
        advanceUntilIdle()

        assertEquals(1, engine.callCount)
    }

    // ── onProcessClick — failure path ─────────────────────────────────────────

    @Test
    fun `onProcessClick with engine failure delivers failure state to Result screen`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            engine.emissions = listOf(fakeFailure(FixFailure.DecodeFailed))
            val vm = buildVm(engine = engine)
            val jpegUri = buildJpegUri()
            vm.onPhotoPicked(jpegUri)
            vm.onMaxSizeChanged("500")

            vm.onProcessClick()
            advanceUntilIdle()

            assertFalse(vm.uiState.isProcessing)
            assertNull(vm.uiState.result)
            assertEquals(FixFailure.DecodeFailed, vm.uiState.resultFailure)
            assertEquals(AppScreen.Result, vm.uiState.screen)
        }

    @Test
    fun `onProcessClick with CompressionCouldNotMeetMaxSize failure is surfaced correctly`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            engine.emissions = listOf(fakeFailure(FixFailure.CompressionCouldNotMeetMaxSize))
            val vm = buildVm(engine = engine)
            val jpegUri = buildJpegUri()
            vm.onPhotoPicked(jpegUri)
            vm.onMaxSizeChanged("1") // impossibly small

            vm.onProcessClick()
            advanceUntilIdle()

            assertEquals(FixFailure.CompressionCouldNotMeetMaxSize, vm.uiState.resultFailure)
        }

    @Test
    fun `onProcessClick with degraded output keeps result and marks fallback`() =
        runTest(testDispatcher) {
            val degradedImage = ProcessedImage(
                bytes = ByteArray(512),
                width = 320,
                height = 240,
                qualityUsed = 68,
                fileSizeBytes = 512L
            )
            val engine = FakeUploadFixerEngine()
            engine.emissions = listOf(
                FixResult.Processing(quality = 68),
                FixResult.Fallback(scaleFactor = 0.8f, pass = 2),
                FixResult.Degraded(
                    image = degradedImage,
                    reasons = listOf(
                        FixDegradation.DimensionReduced(scaleFactor = 0.8f, pass = 2)
                    )
                )
            )
            val vm = buildVm(engine = engine)
            val jpegUri = buildJpegUri()
            vm.onPhotoPicked(jpegUri)
            vm.onMaxSizeChanged("500")

            vm.onProcessClick()
            advanceUntilIdle()

            assertFalse(vm.uiState.isProcessing)
            assertTrue(vm.uiState.isFallback)
            assertEquals(degradedImage, vm.uiState.result)
            assertNull(vm.uiState.resultFailure)
            assertEquals(AppScreen.Result, vm.uiState.screen)
        }

    // ── onProcessClick — input validation ─────────────────────────────────────

    @Test
    fun `onProcessClick without selectedUri is a no-op`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        // No photo picked — selectedUri is null

        vm.onProcessClick()
        advanceUntilIdle()

        assertEquals(0, engine.callCount)
        assertEquals(AppScreen.Pick, vm.uiState.screen)
    }

    @Test
    fun `onProcessClick with empty maxSizeKb sets editError`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        // maxSizeKbInput left empty

        vm.onProcessClick()

        assertNotNull(vm.uiState.editError)
        assertEquals(0, engine.callCount)
    }

    @Test
    fun `onProcessClick with only width set sets editError`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onMaxSizeChanged("500")
        vm.onWidthChanged("600")
        // height left empty — one-sided

        vm.onProcessClick()

        assertNotNull(vm.uiState.editError)
        assertEquals(0, engine.callCount)
    }

    // ── onPresetSelected ──────────────────────────────────────────────────────

    @Test
    fun `onPresetSelected fills all three input fields`() = runTest(testDispatcher) {
        val vm = buildVm()
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        val preset = PRESETS.first { it.id == "job_portal_avatar" }

        vm.onPresetSelected(preset)

        assertEquals(preset.width.toString(), vm.uiState.widthInput)
        assertEquals(preset.height.toString(), vm.uiState.heightInput)
        // Filled with conservative DECIMAL KB (rounded DOWN) — display/fallback
        // only; editing it can only lower the effective limit, never exceed the
        // sourced cap. Processing uses the preset's exact byte cap.
        assertEquals(
            preset.maxBytes / 1000L,
            vm.uiState.maxSizeKbInput.toLongOrNull()
        )
        assertEquals(preset, vm.uiState.selectedPreset)
        assertNull(vm.uiState.editError)
    }

    @Test
    fun `onProcessClick with 200 KB input enforces exact 200000-byte limit`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val vm = buildVm(engine = engine)
            vm.onPhotoPicked(buildJpegUri())
            vm.onMaxSizeChanged("200")

            vm.onProcessClick()
            advanceUntilIdle()

            assertEquals(200_000L, engine.lastConstraints!!.maxBytes)
        }

    @Test
    fun `onProcessClick with 240 KB input enforces exact 240000-byte limit`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val vm = buildVm(engine = engine)
            vm.onPhotoPicked(buildJpegUri())
            vm.onMaxSizeChanged("240")

            vm.onProcessClick()
            advanceUntilIdle()

            assertEquals(240_000L, engine.lastConstraints!!.maxBytes)
        }

    @Test
    fun `onProcessClick with DV preset uses exact 240000 bytes without KB round-trip`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val billing = FakeBillingGateway()
            billing.simulatePurchase()
            val vm = buildVm(engine = engine, billing = billing)
            advanceUntilIdle()

            vm.onPhotoPicked(buildJpegUri())
            val dvPreset = PRESETS.first { it.id == "government_id_form" }
            assertEquals(240_000L, dvPreset.maxBytes)
            vm.onPresetSelected(dvPreset)
            vm.onProcessClick()
            advanceUntilIdle()

            // Lossless: the preset's exact byte cap reaches the engine even though
            // it is not a round number of display KiB (240000 bytes = 234.375 KiB)
            assertEquals(240_000L, engine.lastConstraints!!.maxBytes)
        }

    @Test
    fun `manual field edit after preset clears selectedPreset`() = runTest(testDispatcher) {
        val vm = buildVm()
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onPresetSelected(PRESETS.first())

        vm.onWidthChanged("800")

        assertNull(vm.uiState.selectedPreset)
    }

    // ── onBackToEdit / onStartOver ────────────────────────────────────────────

    @Test
    fun `onBackToEdit returns to Edit screen and clears result`() = runTest(testDispatcher) {
        val vm = buildVm()
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onMaxSizeChanged("500")
        vm.onProcessClick()
        advanceUntilIdle()

        vm.onBackToEdit()

        assertEquals(AppScreen.Edit, vm.uiState.screen)
        assertNull(vm.uiState.result)
        assertNull(vm.uiState.resultFailure)
    }

    @Test
    fun `onStartOver resets to Pick screen preserving billing state`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        billing.simulatePurchase()
        val vm = buildVm(billing = billing)
        advanceUntilIdle() // let billing state propagate

        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onStartOver()

        assertEquals(AppScreen.Pick, vm.uiState.screen)
        assertNull(vm.uiState.selectedUri)
        // Billing state is preserved across start-over
        assertTrue(vm.uiState.isProUnlocked)
    }

    // ── Billing state ─────────────────────────────────────────────────────────

    @Test
    fun `billing purchase flips isProUnlocked to true`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()
        assertFalse(vm.uiState.isProUnlocked)

        billing.simulatePurchase()
        advanceUntilIdle()

        assertTrue(vm.uiState.isProUnlocked)
    }

    @Test
    fun `billing revoke flips isProUnlocked back to false`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        billing.simulatePurchase()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()
        assertTrue(vm.uiState.isProUnlocked)

        billing.simulateRevoke()
        advanceUntilIdle()

        assertFalse(vm.uiState.isProUnlocked)
    }

    @Test
    fun `billing connect and refreshEntitlement are called on init`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        buildVm(billing = billing)
        advanceUntilIdle()

        assertTrue(billing.connectCallCount >= 1)
        assertTrue(billing.refreshCallCount >= 1)
    }

    // ── onResume re-verification ──────────────────────────────────────────────

    @Test
    fun `onResume calls refreshEntitlement again`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()
        val countAfterInit = billing.refreshCallCount

        vm.onResume()
        advanceUntilIdle()

        assertTrue(
            "refreshEntitlement must be called again on resume",
            billing.refreshCallCount > countAfterInit
        )
    }

    @Test
    fun `onResume re-verification picks up a revoked entitlement`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        billing.simulatePurchase()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()
        assertTrue(vm.uiState.isProUnlocked)

        // Simulate backend revoke happening while app was backgrounded
        billing.simulateRevoke()
        vm.onResume()
        advanceUntilIdle()

        assertFalse(vm.uiState.isProUnlocked)
    }

    // ── Preset-gated processing ───────────────────────────────────────────────

    @Test
    fun `onProcessClick with preset passes preset constraints to engine`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val billing = FakeBillingGateway()
            billing.simulatePurchase()
            val vm = buildVm(engine = engine, billing = billing)
            advanceUntilIdle()

            val jpegUri = buildJpegUri()
            vm.onPhotoPicked(jpegUri)
            val preset = PRESETS.first { it.id == "passport_online_renewal" }
            vm.onPresetSelected(preset)
            vm.onProcessClick()
            advanceUntilIdle()

            val constraints = engine.lastConstraints
            assertNotNull(constraints)
            assertEquals(preset.maxBytes, constraints!!.maxBytes)
            assertEquals(preset.width, constraints.targetWidth)
            assertEquals(preset.height, constraints.targetHeight)
            assertTrue(constraints.hasDimensions)
        }

    @Test
    fun `onProcessClick with preset succeeds and lands on Result screen`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val billing = FakeBillingGateway()
            billing.simulatePurchase()
            val vm = buildVm(engine = engine, billing = billing)
            advanceUntilIdle()

            val jpegUri = buildJpegUri()
            vm.onPhotoPicked(jpegUri)
            vm.onPresetSelected(PRESETS.first { it.id == "government_id_form" })
            vm.onProcessClick()
            advanceUntilIdle()

            assertEquals(AppScreen.Result, vm.uiState.screen)
            assertNotNull(vm.uiState.result)
            assertNull(vm.uiState.resultFailure)
        }

    @Test
    fun `onProcessClick is blocked when isProcessing is true`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        val jpegUri = buildJpegUri()
        vm.onPhotoPicked(jpegUri)
        vm.onMaxSizeChanged("500")

        // First click starts processing; second click before idle should be a no-op
        vm.onProcessClick()
        vm.onProcessClick()
        advanceUntilIdle()

        assertEquals(1, engine.callCount)
    }

    // ── Fit mode plumbing ──────────────────────────────────────────────────────

    @Test
    fun `onFitModeChanged FIT_PAD reaches the engine constraints`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        vm.onPhotoPicked(buildJpegUri())
        vm.onMaxSizeChanged("500")
        vm.onWidthChanged("600")
        vm.onHeightChanged("600")

        vm.onFitModeChanged(com.exactuploadfixer.domain.FitMode.FIT_PAD)
        vm.onProcessClick()
        advanceUntilIdle()

        assertEquals(
            com.exactuploadfixer.domain.FitMode.FIT_PAD,
            engine.lastConstraints!!.fitMode
        )
        assertEquals(
            com.exactuploadfixer.domain.FitMode.CROP,
            com.exactuploadfixer.domain.FitMode.DEFAULT
        )
    }

    // ── In-flight cancellation / stale-result resilience ──────────────────────

    /** Engine whose first process() call never terminates. */
    private class HangingEngine : com.exactuploadfixer.domain.UploadFixerEngine {
        var callCount = 0
        override suspend fun process(sourceUri: Uri, constraints: FixConstraints) =
            kotlinx.coroutines.flow.flow {
                callCount++
                if (callCount == 1) {
                    kotlinx.coroutines.awaitCancellation()
                } else {
                    emit(
                        FixResult.Success(
                            ProcessedImage(
                                bytes = ByteArray(64), width = 32, height = 32,
                                qualityUsed = 80, fileSizeBytes = 64L
                            )
                        )
                    )
                }
            }
    }

    @Test
    fun `onStartOver cancels in-flight processing and never sticks in isProcessing`() =
        runTest(testDispatcher) {
            val engine = HangingEngine()
            val vm = buildVm(engine = engine)
            vm.onPhotoPicked(buildJpegUri())
            vm.onMaxSizeChanged("500")

            vm.onProcessClick()
            advanceUntilIdle()
            assertTrue(vm.uiState.isProcessing)

            vm.onStartOver()
            assertFalse(vm.uiState.isProcessing)
            assertEquals(AppScreen.Pick, vm.uiState.screen)
        }

    @Test
    fun `onPhotoPicked cancels in-flight processing`() = runTest(testDispatcher) {
        val engine = HangingEngine()
        val vm = buildVm(engine = engine)
        vm.onPhotoPicked(buildJpegUri())
        vm.onMaxSizeChanged("500")
        vm.onProcessClick()
        advanceUntilIdle()
        assertTrue(vm.uiState.isProcessing)

        vm.onPhotoPicked(buildJpegUri())
        assertFalse(vm.uiState.isProcessing)
    }

    /**
     * Engine whose every process() call emits one progress tick and then hangs
     * forever. The progress tick proves the newer run is genuinely mid-flight
     * and owned state must not be cleared by an unrelated job.
     */
    private class ProbeThenHangEngine : com.exactuploadfixer.domain.UploadFixerEngine {
        var callCount = 0
        override suspend fun process(sourceUri: Uri, constraints: FixConstraints) =
            kotlinx.coroutines.flow.flow {
                callCount++
                emit(FixResult.Processing(quality = 90))
                kotlinx.coroutines.awaitCancellation()
            }
    }

    /**
     * Regression guard for job-identity ownership of [AppUiState.isProcessing].
     *
     * A superseded run's cancellation cleanup is dispatched asynchronously. If a
     * NEW run has already claimed the in-flight state by the time that stale
     * cleanup executes, the cleanup must not clear the newer run's flags —
     * otherwise the spinner disappears, the Fix button re-enables, and the
     * re-entry guard is defeated while processing is still running.
     */
    @Test
    fun `superseded job cleanup cannot clear a newer run's isProcessing`() =
        runTest(testDispatcher) {
            val engine = ProbeThenHangEngine()
            val vm = buildVm(engine = engine)
            vm.onPhotoPicked(buildJpegUri())
            vm.onMaxSizeChanged("500")

            // Run A starts, reports progress, then suspends (still processing).
            vm.onProcessClick()
            advanceUntilIdle()
            assertTrue(vm.uiState.isProcessing)

            // Pick a new photo: A is cancelled, but its cleanup has not run yet.
            vm.onPhotoPicked(buildJpegUri())
            assertFalse(vm.uiState.isProcessing)

            // Run B claims the in-flight state before A's cleanup is dispatched.
            vm.onMaxSizeChanged("500")
            vm.onProcessClick()
            assertTrue(vm.uiState.isProcessing)

            advanceUntilIdle()

            // A's stale cleanup must NOT clear B's in-flight state.
            assertTrue(
                "a superseded job's cleanup must not clear the newer run's isProcessing",
                vm.uiState.isProcessing
            )
            assertEquals(2, engine.callCount)
        }

    // ── Billing pending / price state ──────────────────────────────────────────

    @Test
    fun `pending purchase state propagates to UI state`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()
        assertFalse(vm.uiState.pendingPurchase)

        billing.simulatePendingPurchase()
        advanceUntilIdle()
        assertTrue(vm.uiState.pendingPurchase)
        assertFalse(vm.uiState.isProUnlocked)
    }

    @Test
    fun `store price label propagates to UI state`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()
        assertNull(vm.uiState.priceLabel)

        billing.simulatePriceLoaded("$2.99")
        advanceUntilIdle()
        assertEquals("$2.99", vm.uiState.priceLabel)
    }

    // ── minBytes propagation (audit P0: preset minimum must reach the engine) ──

    @Test
    fun `passport preset minimum AND maximum byte bounds reach the engine`() =
        runTest(testDispatcher) {
            val engine = FakeUploadFixerEngine()
            val billing = FakeBillingGateway()
            billing.simulatePurchase()
            val vm = buildVm(engine = engine, billing = billing)
            advanceUntilIdle()

            vm.onPhotoPicked(buildJpegUri())
            val preset = PRESETS.first { it.id == "passport_online_renewal" }
            assertEquals(55_296L, preset.minBytes)
            assertEquals(10_000_000L, preset.maxBytes)

            vm.onPresetSelected(preset)
            vm.onProcessClick()
            advanceUntilIdle()

            val constraints = engine.lastConstraints
            assertNotNull(constraints)
            assertEquals("preset minimum must NOT be dropped at the ViewModel", 55_296L, constraints!!.minBytes)
            assertEquals(10_000_000L, constraints.maxBytes)
        }

    @Test
    fun `manual input keeps minBytes at zero`() = runTest(testDispatcher) {
        val engine = FakeUploadFixerEngine()
        val vm = buildVm(engine = engine)
        vm.onPhotoPicked(buildJpegUri())
        vm.onMaxSizeChanged("200")
        vm.onProcessClick()
        advanceUntilIdle()

        assertEquals(200_000L, engine.lastConstraints!!.maxBytes)
        assertEquals(0L, engine.lastConstraints!!.minBytes)
    }

    @Test
    fun `onStartOver preserves billing state including priceLabel and pendingPurchase`() = runTest(testDispatcher) {
        val billing = FakeBillingGateway()
        billing.simulatePriceLoaded("$2.99")
        billing.simulatePendingPurchase()
        val vm = buildVm(billing = billing)
        advanceUntilIdle()

        vm.onPhotoPicked(buildJpegUri())
        vm.onStartOver()
        advanceUntilIdle()

        assertEquals(AppScreen.Pick, vm.uiState.screen)
        assertEquals("$2.99", vm.uiState.priceLabel)
        assertTrue(vm.uiState.pendingPurchase)
        assertFalse(vm.uiState.isProUnlocked)
    }
}
