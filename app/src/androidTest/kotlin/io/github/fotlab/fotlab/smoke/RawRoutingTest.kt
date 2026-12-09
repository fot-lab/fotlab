package io.github.fotlab.fotlab.smoke

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intended
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.fotlab.fotlab.MainActivity
import io.github.fotlab.fotlab.R
import io.github.fotlab.fotlab.feature.library.LibraryCore
import io.github.fotlab.fotlab.filebrowser.FileViewerScreen
import io.github.fotlab.fotlab.feature.library.LibraryRoot
import io.github.fotlab.fotlab.feature.library.LibraryScreen
import io.github.fotlab.fotlab.feature.studio.StudioDevelopPreference
import io.github.fotlab.fotlab.feature.studio.StudioEngine
import io.github.fotlab.fotlab.feature.studio.StudioRenderResult
import io.github.fotlab.fotlab.feature.studio.StudioScreen
import io.github.fotlab.fotlab.ui.theme.AppTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.github.fotlab.fotlab_rawler.DemosaicCandidate
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real user journey for every image class we ship, with the render pipeline named at the end.
 *
 * Everything before this only ever fed the app a PNG, so nothing showed which backend actually
 * produces the pixels for a RAW. There are two candidates and they are NOT equivalent:
 *
 *  * **Coil on the original** — Android/Coil can at best pull a RAW container's *embedded
 *    preview* (a few hundred to ~2k px across). It looks like "the image opened" but it is not
 *    the photograph.
 *  * **rawler (dnglab) → PNG** — the real demosaic, full frame.
 *
 * `FOTLAB-STUDIO-000001` / R8 says PNG takes the first path and a camera RAW takes the second.
 * This test walks the journey a user walks and then reads the pipeline's answer off
 * [StudioEngine.renderResult]:
 *
 *  1. the file already sits on the emulated SD card (`/sdcard/Pictures/rawdb`, pushed by
 *     `smoke_emulator.yaml` from the public `fot-lab/rawdb` corpus);
 *  2. it is indexed into MediaStore and imported at the library root through
 *     [LibraryCore.importUris] — the same call the picker's callback makes, and the only place
 *     the virtual `uri_storage` mapping is created (no file is ever copied or moved);
 *  3. the real [LibraryScreen] grid is tapped on the imported thumbnail, which opens
 *     `FileViewerScreen` exactly as on a device;
 *  4. the viewer's "Open in Studio" button is pressed, which is what hands the node to
 *     [StudioEngine.setCurrentNode];
 *  5. the resulting [StudioRenderResult] names the pipeline: `Ready(Uri)` is the Coil branch,
 *     `Ready(ByteBuffer)` is rawler's decoded PNG. For the rawler branch the decoded frame is
 *     measured too — below [FULL_FRAME_MIN_WIDTH] px it could only be an embedded preview.
 *
 * Expected: PNG → Coil; CR2 / NEF / ARW (and RW2) → rawler.
 *
 * Every state on the way is logged under `RAW-E2E`; the job ships per-test logcat on failure.
 */
@RunWith(AndroidJUnit4::class)
class RawRoutingTest {

    /**
     * The app's own [MainActivity]: the grid needs a real application (Room/DataStore prepared by
     * `MainApplication`) and the theme, and `setContent` is illegal on an activity that already
     * composed in `onCreate` — [hostContent] replaces the content view instead.
     */
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val tag = "RAW-E2E"
    private var t0 = 0L

    private fun step(phase: String, detail: String) {
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.i(tag, "[T+${ms}ms][$phase] $detail")
    }

    /**
     * Two-phase CI protocol for the second-layer demosaiced cache (`run_smoke_shard.sh`): phase 1
     * runs with the cache ON (the app default — no argument arrives and this is a no-op), and the
     * OOM-crash fallback re-runs the same filter with `-PsmokeDemosaicedCache=off`, which forwards
     * here as runner argument `demosaicedCache=off`. Applied before any journey launches so the
     * very first open already renders with the requested mode. The persisted write covers an
     * engine that has not been prepared yet ([StudioEngine.prepare] reads the store once); the
     * engine call covers a process where an earlier test already prepared it.
     */
    private fun applyDemosaicedCacheMode() {
        val mode = InstrumentationRegistry.getArguments().getString("demosaicedCache") ?: return
        if (!mode.equals("off", ignoreCase = true)) return
        Log.i(tag, "demosaicedCache=off (CI phase 2): forcing the demosaiced-cache switch off")
        runBlocking {
            StudioDevelopPreference(InstrumentationRegistry.getInstrumentation().targetContext)
                .setDemosaicedCacheEnabled(false)
        }
        runCatching { StudioEngine.setDemosaicedCacheEnabled(false) }
            .onFailure { Log.i(tag, "engine not prepared yet; the persisted preference will apply", it) }
    }

    /** Reading the corpus back out of MediaStore needs the media-read permission. */
    @Before
    fun setUp() {
        t0 = System.nanoTime()
        applyDemosaicedCacheMode()
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        runCatching {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, permission)
        }.onFailure { Log.w(tag, "grantRuntimePermission failed", it) }
        // Isolate each journey: the emulator screen is tiny (320x640) and the library grid is lazy,
        // so a node buried under imports from earlier tests would never be composed into the
        // semantics tree and the grid-wait would time out. Start every test from an empty library.
        runBlocking { clearLibrary() }
    }

    @After
    fun tearDown() {
        runCatching { StudioEngine.setCurrentNode(null) }
        // The demosaic pick is a PERSISTED preference, so a test that left superpixel selected would
        // change every later test's frame dimensions in this process — including dropping them below
        // the full-frame floor `waitForDevelopedFrame` asserts. Reset to the default pick here rather
        // than trusting test order.
        runCatching { StudioEngine.develop(demosaicCandidate(StudioEngine.DEFAULT_DEMOSAIC_ID)) }
    }

    /** The catalogue entry for [id], failing loudly if the native list no longer offers it. */
    private fun demosaicCandidate(id: String): DemosaicCandidate =
        StudioEngine.demosaicCandidates.firstOrNull { it.id == id }
            ?: error("native demosaic catalogue has no '$id' entry")

    // ---------------------------------------------------------------- corpus

    /** One sample on the SD card: file name, the MIME to index it under, and how to find it. */
    private data class Sample(
        val file: String,
        val mime: String,
        /**
         * Text used to find the node in the grid. Must be the file EXTENSION: `MiddleEllipsisText`
         * keeps the trailing suffix whole and truncates the head, so the extension is the only
         * part of a long camera filename guaranteed to survive truncation on screen.
         */
        val gridText: String,
        val label: String,
    )

    // The grid is matched by the file EXTENSION, not by a leading prefix. `MiddleEllipsisText`
    // keeps the trailing suffix (the extension) whole and truncates the head, so on the
    // emulator's 320px-wide screen a long camera filename loses its head entirely — "Canon EOS
    // 5DS" is cut away and only ".CR2" is still on screen. A prefix can therefore never be
    // relied on; the extension always can. `clearLibrary()` leaves exactly one node in the grid
    // per test, so the extension is unambiguous even though the two Sony samples share ".ARW".
    private val canonCr2 = Sample(
        "Canon EOS 5DS_ISO_1000_RAW.CR2", "image/x-canon-cr2", ".CR2", "Canon EOS 5DS CR2",
    )
    private val sonyArw7r = Sample(
        "ILCE-7R_ISO_50_14bits_Sony ARW Compressed.ARW", "image/x-sony-arw", ".ARW", "Sony ILCE-7R ARW",
    )
    private val sonyArw7rm2 = Sample(
        "ILCE-7RM2_ISO_100_14bits_Compressed RAW.ARW", "image/x-sony-arw", ".ARW", "Sony ILCE-7RM2 ARW",
    )
    private val nikonNef = Sample(
        "NIKON D850_Large_ISO_64_14bits_Lossless.NEF", "image/x-nikon-nef", ".NEF", "Nikon D850 NEF",
    )
    private val panasonicRw2 = Sample(
        "DC-S1R_ISO_100_6fmt_8368x5584.RW2", "image/x-panasonic-rw2", ".RW2", "Panasonic DC-S1R RW2",
    )

    // ---------------------------------------------------------------- tests

    @Test
    fun pngOpensInStudioThroughCoil() = journey(pngControl(), expectRawler = false)

    @Test
    fun canonCr2OpensInStudioThroughRawler() = journey(canonCr2, expectRawler = true)

    @Test
    fun sonyIlce7rArwOpensInStudioThroughRawler() = journey(sonyArw7r, expectRawler = true)

    @Test
    fun sonyIlce7rm2ArwOpensInStudioThroughRawler() = journey(sonyArw7rm2, expectRawler = true)

    @Test
    fun nikonD850NefOpensInStudioThroughRawler() = journey(nikonNef, expectRawler = true)

    @Test
    fun panasonicDcS1rRw2OpensInStudioThroughRawler() = journey(panasonicRw2, expectRawler = true)

    // ---------------------------------------------------------------- the journey

    /**
     * Steps 1–5 above, in production order. Every intermediate state is logged, so a failure says
     * WHICH stage settled wrongly instead of just "the image did not open".
     */
    private fun journey(sample: Sample, expectRawler: Boolean) {
        // ---- 1) the file on the SD card, indexed into MediaStore ----
        val path = "/sdcard/Pictures/rawdb/${sample.file}"
        step("sdcard", "source=$path exists=${java.io.File(path).isFile}")
        val uri = indexAndFind(sample)
            ?: throw AssertionError("${sample.label} was not indexed into MediaStore — is it on the SD card at $path?")
        step("mediaStore", "content uri=$uri")

        assertTrue(
            "the stored uri must be readable (virtual mapping only, the file is never copied)",
            runCatching { context.contentResolver.openInputStream(uri)!!.use { it.read() } }.isSuccess,
        )

        // ---- 2) import at the library root, exactly as the picker's callback does ----
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }
            ?: throw AssertionError("import produced no fs_node for $uri")
        step("import", "node id=${node.fsNodeId} name='${node.nameDisplay}' mime='${node.typeMime}'")

        // ---- 3) the real LibraryScreen inside a NavHost, assembled like the app shell ----
        // The viewer is now its own navigation destination (FOTLAB-UIXDES, viewer-as-screen):
        // tapping a thumbnail calls onOpenViewer -> navigate(library/viewer), and the viewer's
        // "Open in Studio" calls onOpenInStudio -> StudioEngine.setCurrentNode + navigate(Studio).
        hostContent {
            AppTheme {
                val navController = rememberNavController()
                NavHost(navController = navController, startDestination = "library") {
                    composable("library") {
                        LibraryScreen(
                            onNavigateToStudio = { navController.navigate("studio") },
                            onOpenViewer = { navController.navigate("viewer") },
                        )
                    }
                    composable("viewer") {
                        FileViewerScreen(
                            onDismiss = { navController.popBackStack() },
                            onOpenInStudio = { node, _ ->
                                node.uriStorage?.let { StudioEngine.setCurrentNode(it) }
                                navController.navigate("studio")
                            },
                            viewerSession = LibraryCore.viewerSession,
                            viewerShowInfo = LibraryCore.viewerShowInfo,
                            onSetViewerShowInfo = { LibraryCore.setViewerShowInfo(it) },
                        )
                    }
                    composable("studio") {
                        // The engine renders independently of any Studio composable; a destination
                        // only needs to exist so onOpenInStudio's navigate() does not throw.
                        Box(Modifier.fillMaxSize())
                    }
                }
            }
        }
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(sample.gridText, substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        step("grid", "thumbnail reachable in the grid by '${sample.gridText}'")
        composeRule.onAllNodesWithText(sample.gridText, substring = true)[0].performClick()

        val closeDesc = context.getString(R.string.library_viewer_cd_close)
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(closeDesc).fetchSemanticsNodes().isNotEmpty()
        }
        step("viewer", "FileViewerScreen opened from the tap")

        // ---- 4) the viewer's "Open in Studio" button ----
        val studioDesc = context.getString(R.string.library_viewer_cd_open_in_studio)
        composeRule.onNodeWithContentDescription(studioDesc).performClick()
        step("viewer", "pressed '$studioDesc'")

        // ---- 5) read the pipeline's answer off the engine ----
        val states = mutableListOf<String>()
        val ready = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .onEach { states += it.javaClass.simpleName }
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        step("studio", "renderResult transitions: $states")

        val model = (ready as StudioRenderResult.Ready).model
        step("studio", "final=${ready.javaClass.simpleName} model=${model.javaClass.simpleName}")

        if (expectRawler) {
            // rawler's branch hands the renderer decoded PNG BYTES; the Coil branch hands it the Uri.
            assertTrue(
                "${sample.label} must render rawler's decoded PNG bytes, got ${model.javaClass.simpleName} " +
                    "(that is the Coil branch)",
                model is java.nio.ByteBuffer,
            )
            val png = model as java.nio.ByteBuffer
            step("studio", "rawler returned ${png.remaining()} bytes")
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val dup = png.duplicate()
            val stream = object : java.io.InputStream() {
                override fun read(): Int = if (dup.hasRemaining()) (dup.get().toInt() and 0xFF) else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!dup.hasRemaining()) return -1
                    val n = minOf(len, dup.remaining())
                    dup.get(b, off, n)
                    return n
                }
            }
            BitmapFactory.decodeStream(stream, null, opts)
            step("decode", "decoded PNG = ${opts.outWidth}x${opts.outHeight} (${opts.outMimeType})")
            assertTrue("rawler output is not a decodable PNG for ${sample.label}", opts.outWidth > 0)
            assertTrue(
                "decoded frame is ${opts.outWidth}x${opts.outHeight} — that is an embedded preview, not a " +
                    "demosaiced full frame (${sample.label})",
                opts.outWidth >= FULL_FRAME_MIN_WIDTH,
            )
            step("decode", "FULL FRAME confirmed: ${opts.outWidth}x${opts.outHeight}")
        } else {
            assertTrue(
                "PNG must take the Coil branch and hand the original Uri to the renderer, " +
                    "got ${model.javaClass.simpleName}",
                model is Uri,
            )
            step("studio", "Coil branch confirmed: original ${model.javaClass.simpleName} handed to the renderer")
        }
    }

    // ---------------------------------------------------------------- develop path

    // Every RAW corpus file must survive the COMPLETE user journey, develop included:
    // import → grid tap → viewer → Open in Studio → the as-shot-developed COLOR canvas
    // (the resident RawlerImageLoaded is developed once with DEFAULT on open) → bottom-bar
    // Demosaic sheet → pick PPG → a successful redevelop that keeps a full-frame COLOR png.
    // The develop stage used to panic inside rawler's crop stage on every file whose crop area
    // is offset in full-sensor coordinates (CR2's embedded sensor-area crop, DNG's
    // DefaultCropOrigin) — the catch_unwind boundary turned that into "Unsupported Format" in
    // the UI. Sony ILCE-7R alone has an uncropped active area, which is why develop previously
    // appeared to pass when only it was tested. One @Test per sample keeps the failing brand
    // visible in the CI report.
    @Test
    fun canonCr2DevelopsThroughDemosaicMenu() = developThroughUserJourney(canonCr2)

    @Test
    fun sonyIlce7rArwDevelopsThroughDemosaicMenu() = developThroughUserJourney(sonyArw7r)

    @Test
    fun sonyIlce7rm2ArwDevelopsThroughDemosaicMenu() = developThroughUserJourney(sonyArw7rm2)

    @Test
    fun nikonD850NefDevelopsThroughDemosaicMenu() = developThroughUserJourney(nikonNef)

    @Test
    fun panasonicDcS1rRw2DevelopsThroughDemosaicMenu() = developThroughUserJourney(panasonicRw2)

    /**
     * The demosaic develop path, driven through the REAL Studio UI the way a user triggers it.
     *
     * Since the resident-image refactor (`FOTLAB-RAWLER-000004`), opening a RAW already develops
     * it once with as-shot params and the CFA-default algorithm, so the first canvas frame must
     * already be a full-frame **linear COLOR** PNG (no more grayscale preview). The user then
     * opens the bottom-bar "Demosaic" sheet and picks PPG — on every Bayer camera in this corpus
     * DEFAULT already resolves to PPG, so the redevelop deterministically reproduces the same
     * image; the success criteria is therefore "a genuine redevelop ran (Loading → Ready via the
     * native bridge) and the canvas stays a full-frame color PNG", NOT byte difference. Run for
     * every RAW in the corpus (`FOTLAB-STUDIO-000001` R4).
     */
    private fun developThroughUserJourney(sample: Sample) {
        journey(sample, expectRawler = true) // routing + as-shot-developed Ready assertion

        // The journey leaves the as-shot-developed (DEFAULT) frame on the engine: it must already
        // be color, proving open-time develop works end to end.
        val initial = StudioEngine.renderResult.value as? StudioRenderResult.Ready
            ?: throw AssertionError("expected a developed Ready after the journey")
        val initialBytes = toBytes(initial.model)
        step("develop", "as-shot canvas frame captured: ${initialBytes.size} bytes")
        assertDevelopedIsColor(initialBytes, "${sample.label} as-shot canvas")

        // The user is now looking at the Studio canvas; host the REAL StudioScreen.
        hostContent { AppTheme { StudioScreen() } }
        composeRule.waitForIdle()

        // The DevelopFilm operation bar (Demosaic / Exposure / WB) is docked by the Theaters
        // category icon in the fun bar; open it before the demosaic icon is visible.
        val developFilm = context.getString(R.string.studio_cd_develop_film)
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(developFilm).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(developFilm).performClick()
        step("ui", "opened the DevelopFilm operation bar")

        // The gradient icon inside the bar opens the demosaic algorithm bottom sheet (Recent tab by
        // default); the full catalogue lives on the "Choose algorithm" tab.
        val demosaic = context.getString(R.string.studio_cd_demosaic)
        val chooseTab = context.getString(R.string.studio_grade_tab_algorithm)
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(demosaic).fetchSemanticsNodes().isNotEmpty()
        }
        step("ui", "demosaic icon present")
        composeRule.onNodeWithContentDescription(demosaic).performClick()
        step("ui", "clicked the demosaic icon")
        // The sheet opens on Recent (empty on first run), so switch to Choose algorithm to reach PPG.
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(chooseTab).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(chooseTab).performClick()
        step("ui", "switched to the Choose algorithm tab")

        // The catalogue offers the algorithms; PPG is the Bayer choice for every camera in
        // the corpus (Canon/Sony/Nikon/Panasonic sensors are Bayer RGB).
        val ppg = context.getString(R.string.studio_demosaic_ppg)
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(ppg).fetchSemanticsNodes().isNotEmpty()
        }
        step("ui", "demosaic sheet shows '$ppg'")
        composeRule.onNodeWithText(ppg).performClick()
        step("ui", "picked '$ppg' — triggers StudioEngine.develop redevelop")

        // The engine re-develops the resident image; wait for the Ready full-frame COLOR PNG.
        // Equal bytes are the correct outcome (PPG == the Bayer default); only Loading→Ready
        // plus a valid color frame are required.
        val developed = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame() }
        }
        val relation = if (developed.bytes.contentEquals(initialBytes)) "identical to as-shot (PPG is the Bayer default)" else "differs from as-shot"
        step(
            "develop",
            "redeveloped via UI menu: ${developed.outWidth}x${developed.outHeight} (${developed.bytes.size} bytes), $relation",
        )
        assertDevelopedIsColor(developed.bytes, sample.label)
    }

    /**
     * The demosaic menu must redevelop the resident RAW through the real native `develop_rawler_image`
     * path without error and keep a full-frame COLOR PNG — for both halves of the catalogue, which
     * have *different* contracts.
     *
     * The four rawler options: DEFAULT and PPG both run PPG on this Bayer sensor, and the incompatible
     * picks (BILINEAR4_CHANNEL, X_TRANS_BILINEAR) fall back to PPG — so all four must produce a frame
     * byte-identical to the as-shot DEFAULT frame. Deterministic equality is asserted on purpose: it
     * pins both the CFA resolution and the fallback behavior.
     *
     * The RAWTRP options are the opposite case. A ported RawTherapee kernel does **not** fall back —
     * it debayers the mosaic itself — so its contract is: completes, stays full-frame and colour, and
     * genuinely differs from PPG. This is the acceptance criterion of the RAWTRP wiring
     * (`FOTLAB-NATIVE-000004` B1, "selecting RAWTRP VNG4 produces an image"). One kernel is developed
     * here; the others are covered by the crate's own kernel tests plus the catalogue/wiring
     * assertions, and each extra option costs another full develop of a 36 MP frame.
     *
     * Finally, a parameter that MUST move pixels — exposure EV +1 stop via [StudioEngine.setExposure]
     * — has to produce a different (still color, full-frame) PNG and EV 0 must reproduce the original,
     * proving redevelop genuinely recomputes calibrate on the resident image rather than returning a
     * cached frame. Engine-level (same entry points the bottom bar calls) on a 36 MP Sony ARW to keep
     * the emulator budget sane; the per-brand UI journey is [developThroughUserJourney].
     */
    @Test
    fun everyDemosaicMenuOptionRedevelopsOnBayerAndExposureRecomputes() {
        val uri = indexAndFind(sonyArw7r)
            ?: throw AssertionError("Sony ARW not on the SD card at /sdcard/Pictures/rawdb/${sonyArw7r.file}")
        step("sdcard", "source=${sonyArw7r.file}")
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }!!
        StudioEngine.setCurrentNode(node.uriStorage)

        val initial = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        assertTrue("as-shot develop must reach Ready", initial is StudioRenderResult.Ready)
        val initialBytes = toBytes((initial as StudioRenderResult.Ready).model)
        step("studio", "as-shot DEFAULT frame = ${initialBytes.size} bytes")
        assertDevelopedIsColor(initialBytes, "Sony ILCE-7R as-shot DEFAULT")

        // The full-resolution RAWLER entries, taken from the catalogue by id rather than by naming the
        // variant, so this also proves the native `demosaic_candidates()` menu is reachable from
        // Kotlin. Every entry is named explicitly EXCEPT superpixel, which is covered by
        // `superpixelHalvesBothAxesOnDevelopAndGrade`: it is quarter-resolution by construction, so
        // it cannot reproduce the full-resolution frame and would fail the byte-equality below.
        val fullResolutionRawler = listOf(
            "rawler:default",
            "rawler:ppg",
            "rawler:bilinear4",
            "rawler:xtrans_bilinear",
        )
        for (id in fullResolutionRawler) {
            val candidate = demosaicCandidate(id)
            StudioEngine.develop(candidate)
            val developed = runBlocking {
                withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame() }
            }
            step("develop", "${candidate.label} -> ${developed.outWidth}x${developed.outHeight} (${developed.bytes.size} bytes)")
            assertDevelopedIsColor(developed.bytes, "Sony ILCE-7R ${candidate.label}")
            // Bayer: all four full-resolution rawler options resolve/fall back to PPG → deterministic
            // identical output.
            assertTrue(
                "${candidate.label} on Bayer must resolve/fall back to PPG and reproduce the DEFAULT frame",
                developed.bytes.contentEquals(initialBytes),
            )
        }

        // The RAWTRP half, taken from the catalogue itself rather than by naming the variant, so this
        // also proves the native `demosaic_candidates()` menu is reachable from Kotlin and that its
        // ids/algorithm pairing is the one the pipeline dispatches on. Unlike the four above, this
        // kernel must move pixels: it is a different debayer, not a fallback to PPG.
        val rawtrpVng4 = demosaicCandidate("rawtrp:vng4")
        step("catalogue", "rawtrp:vng4 -> ${rawtrpVng4.algorithm} ('${rawtrpVng4.label}', ${rawtrpVng4.kind})")
        StudioEngine.develop(rawtrpVng4)
        val rawtrp = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = initialBytes) }
        }
        step(
            "develop",
            "${rawtrpVng4.label} -> ${rawtrp.outWidth}x${rawtrp.outHeight} (${rawtrp.bytes.size} bytes), differs from PPG",
        )
        assertDevelopedIsColor(rawtrp.bytes, "Sony ILCE-7R ${rawtrpVng4.label}")

        // The exposure block below compares against the as-shot frame, so the algorithm has to go back
        // to the default first (StudioEngine is a process-wide singleton).
        StudioEngine.develop(demosaicCandidate(StudioEngine.DEFAULT_DEMOSAIC_ID))
        runBlocking { withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame() } }

        // +1 EV doubles linear light before clipping; a meaningful share of (dark) pixels must move,
        // so the PNG cannot stay identical — this is the "redevelop really recomputed" proof.
        StudioEngine.setExposure(1f, clipLower = 0f, clipUpper = 1f)
        val brighter = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = initialBytes) }
        }
        step("develop", "EV +1 -> ${brighter.outWidth}x${brighter.outHeight} (${brighter.bytes.size} bytes), differs")
        assertDevelopedIsColor(brighter.bytes, "Sony ILCE-7R EV +1")

        // EV 0 reproduces the as-shot frame. Restore because StudioEngine is a process-wide singleton.
        StudioEngine.setExposure(0f, clipLower = 0f, clipUpper = 1f)
        val restored = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = brighter.bytes) }
        }
        assertTrue("EV 0 must reproduce the as-shot frame", restored.bytes.contentEquals(initialBytes))
        step("develop", "EV 0 restored the as-shot frame")
    }

    /**
     * A manually entered Kelvin value must redevelop the resident RAW into a full-frame COLOR
     * (never black) PNG, and warm vs cool entries have to move the pixels in opposite chromatic
     * directions. This is the regression for the white-balance black-frame bug: the native
     * Kelvin→multiplier projection used the raw illuminant-specific color matrix unadapted and
     * zeroed every non-positive camera channel, so the develop returned an all-zero frame.
     * Engine-level on the 36 MP Sony ARW (same budget rationale as the exposure test); the
     * dialog that feeds this entry point is exercised by the UI journey suite.
     */
    @Test
    fun manualKelvinWhiteBalanceRedevelopsWithoutBlack() {
        val uri = indexAndFind(sonyArw7r)
            ?: throw AssertionError("Sony ARW not on the SD card at /sdcard/Pictures/rawdb/${sonyArw7r.file}")
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }!!
        StudioEngine.setCurrentNode(node.uriStorage)

        val initial = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        assertTrue("as-shot develop must reach Ready", initial is StudioRenderResult.Ready)
        val initialBytes = toBytes((initial as StudioRenderResult.Ready).model)
        assertDevelopedIsColor(initialBytes, "Sony ILCE-7R as-shot")

        StudioEngine.setWhiteBalanceKelvin(3200f) // warm tungsten
        val warm = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = initialBytes) }
        }
        step("develop", "WB 3200 K -> ${warm.outWidth}x${warm.outHeight} (${warm.bytes.size} bytes)")
        assertDevelopedIsColor(warm.bytes, "Sony ILCE-7R WB 3200K (must stay color, never black)")

        StudioEngine.setWhiteBalanceKelvin(9000f) // cool blue sky
        val cool = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = warm.bytes) }
        }
        step("develop", "WB 9000 K -> ${cool.outWidth}x${cool.outHeight} (${cool.bytes.size} bytes)")
        assertDevelopedIsColor(cool.bytes, "Sony ILCE-7R WB 9000K (must stay color, never black)")

        // The Kelvin-orthogonal tint axis: +1 stop of green gain removed (magenta) at the same
        // 9000 K must change the pixels without changing the temperature the multipliers encode,
        // and must still produce a full colour frame.
        StudioEngine.setWhiteBalance(9000f, 1.0f)
        val magenta = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = cool.bytes) }
        }
        step("develop", "WB 9000 K tint +1 -> ${magenta.bytes.size} bytes")
        assertDevelopedIsColor(magenta.bytes, "Sony ILCE-7R WB 9000K tint +1 (must stay color, never black)")

        // A tint with the temperature switch off (`null`) applies to the camera's as-shot multiplier
        // vector — the temperature axis is short-circuited natively, not "set to 0".
        StudioEngine.setWhiteBalance(null, -0.5f)
        val asShotGreen = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = magenta.bytes) }
        }
        step("develop", "temperature off, tint -0.5 -> ${asShotGreen.bytes.size} bytes")
        assertDevelopedIsColor(asShotGreen.bytes, "Sony ILCE-7R as-shot tint -0.5 (must stay color)")

        // Each switch is its own reset, and a real short-circuit: with both off the neutral as-shot
        // frame must come back byte-for-byte, not merely "a zero-valued adjustment".
        StudioEngine.setWhiteBalance(null, null)
        val reset = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = asShotGreen.bytes) }
        }
        step("develop", "temperature off, tint off -> ${reset.bytes.size} bytes")
        assertTrue(
            "both switches off must reproduce the as-shot frame exactly",
            reset.bytes.contentEquals(initialBytes),
        )
    }

    // ------------------------------------------- the drawer's quarter-resolution develop switch
    //
    // The criterion, stated once and applied to EVERY fork:
    //   * switch OFF — both axes stay well above any embedded-preview size (`> 3000` px each);
    //   * switch ON  — both axes come back BELOW 55 % of that fork's own switch-OFF baseline.
    // Superpixel halves each axis, so 50 % is the expected landing point and 55 % is the pass line
    // (a floor at 40 % catches a frame truncated into a strip, which "< 55 %" alone would accept).
    // Develop AND the rawalchemy grade are both checked, because the switch belongs to the debayer
    // stage: every downstream fork inherits it, and a fork that failed to inherit it would quietly
    // keep rendering full-resolution frames.

    /** The default demosaic must leave a plain open at full resolution on both axes. */
    @Test
    fun fullResolutionDevelopKeepsBothAxesAboveThePreviewFloor() {
        // Adding superpixel to the menu must not have changed what a plain open produces: the
        // persisted default is still rawler's CFA-driven choice, so the canvas is the full frame.
        // "> 3000 px on each axis" is the full-resolution criterion — an embedded preview is at most
        // ~2k px across.
        val frame = openResident(sonyArw7r)
        assertTrue(
            "a Bayer RGB RAW must report that it can be downsampled, so the menu offers superpixel",
            StudioEngine.superpixelSupported.value == true,
        )
        assertTrue(
            "full-resolution frame is ${frame.outWidth}x${frame.outHeight} — the width must stay above " +
                "$FULL_FRAME_MIN_WIDTH px",
            frame.outWidth > FULL_FRAME_MIN_WIDTH,
        )
        assertTrue(
            "full-resolution frame is ${frame.outWidth}x${frame.outHeight} — the height must stay above " +
                "$FULL_FRAME_MIN_WIDTH px",
            frame.outHeight > FULL_FRAME_MIN_WIDTH,
        )
        assertDevelopedIsColor(frame.bytes, "Sony ILCE-7R full-resolution (default demosaic)")
    }

    /**
     * superpixel end to end on the resident image, now that it is a demosaic *entry* rather than a
     * switch (`rules/REVIEW/detail/OPTIMZ-PERFRM-000010.md`). ONE ARW only, on purpose — it is an
     * algorithm in the same menu as PPG, not a per-brand behaviour, so running the other four corpus
     * samples would cost emulator minutes without adding coverage.
     *
     *  1. the decode reports that it CAN be downsampled — the native capability query that decides
     *     whether the menu offers the superpixel entry or greys it out;
     *  2. both full-resolution baselines are taken FIRST — develop, then grade — so each fork gets a
     *     genuine before/after of its own with the algorithm as the only variable;
     *  3. picking it from the menu produces a full-resolution develop like any other entry, and
     *     persists the pick (it is a preference, like every other develop parameter);
     *  4. the picked develop, and then a grade, each halve both axes (rawler's superpixel debayer:
     *     one output pixel per 2×2 CFA block) and both stay COLOR frames, so
     *     calibrate/white-balance/crop ran on the smaller buffer rather than erroring out;
     *  5. picking the default again reproduces the full-resolution as-shot frame byte for byte —
     *     the convergence proof: the two only select a different producer of the debayer result, and
     *     calibrate / crop / PNG are identical for both.
     *
     * Step 4 is also the regression for the crop trap superpixel steps into: a quarter-resolution
     * intermediate carries ROI coordinates at half scale, so a crop rectangle that is not decimated
     * with it runs off the end of the buffer and the panic surfaces as "Unsupported Format".
     */
    @Test
    fun superpixelHalvesBothAxesOnDevelopAndGrade() {
        val superpixel = demosaicCandidate(SUPERPIXEL_ID)
        val developFull = openResident(sonyArw7r)
        assertTrue(
            "a Bayer RGB RAW must report that it can be downsampled",
            StudioEngine.superpixelSupported.value == true,
        )

        StudioEngine.setGradeContrast(1.25f) // grade fork, default demosaic
        val gradeFull = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                waitForDevelopedFrame(requireDifferentFrom = developFull.bytes)
            }
        }
        step(
            "superpixel",
            "full-resolution baselines: develop=${developFull.outWidth}x${developFull.outHeight}, " +
                "grade=${gradeFull.outWidth}x${gradeFull.outHeight}",
        )
        assertEquals(
            "grading re-develops the same frame, so both full-resolution baselines must share dimensions",
            developFull.outWidth to developFull.outHeight,
            gradeFull.outWidth to gradeFull.outHeight,
        )
        assertTrue(
            "the default-demosaic grade baseline must be full resolution too " +
                "(${gradeFull.outWidth}x${gradeFull.outHeight})",
            gradeFull.outWidth > FULL_FRAME_MIN_WIDTH && gradeFull.outHeight > FULL_FRAME_MIN_WIDTH,
        )

        // ---- develop fork, superpixel picked from the menu ----
        StudioEngine.develop(superpixel)
        val quarterDevelop = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                waitForDevelopedFrame(requireDifferentFrom = developFull.bytes, minWidth = 1)
            }
        }
        step(
            "superpixel",
            "'${superpixel.label}' -> ${quarterDevelop.outWidth}x${quarterDevelop.outHeight} " +
                "(${quarterDevelop.bytes.size} bytes)",
        )
        assertDownsampledBothAxes("develop (superpixel)", quarterDevelop, developFull)
        assertDevelopedIsColor(quarterDevelop.bytes, "Sony ILCE-7R superpixel develop")

        // ---- rawalchemy grade fork, same demosaic — same contrast, so only the demosaic moved ----
        StudioEngine.setGradeContrast(1.25f)
        val quarterGraded = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                waitForDevelopedFrame(requireDifferentFrom = quarterDevelop.bytes, minWidth = 1)
            }
        }
        step(
            "superpixel",
            "grade -> ${quarterGraded.outWidth}x${quarterGraded.outHeight} " +
                "(${quarterGraded.bytes.size} bytes)",
        )
        assertNull("the quarter-resolution grade must not surface a grade error", StudioEngine.gradeError.value)
        assertDownsampledBothAxes("rawalchemy grade (superpixel)", quarterGraded, gradeFull)
        assertDevelopedIsColor(quarterGraded.bytes, "Sony ILCE-7R superpixel grade")

        // ---- back to the default pick: identical downstream stages, so the full frame returns exactly ----
        StudioEngine.develop(demosaicCandidate(StudioEngine.DEFAULT_DEMOSAIC_ID))
        StudioEngine.setGradeContrast(null) // all-"none" returns the canvas to the develop fork
        val restored = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                waitForDevelopedFrame(requireDifferentFrom = quarterGraded.bytes)
            }
        }
        step(
            "superpixel",
            "default restored -> ${restored.outWidth}x${restored.outHeight} (${restored.bytes.size} bytes)",
        )
        assertTrue(
            "the default pick must reproduce the full-resolution as-shot frame byte for byte",
            restored.bytes.contentEquals(developFull.bytes),
        )
    }

    /**
     * The "有降采样" criterion, applied to one fork: both axes must land strictly BELOW
     * [DOWNSAMPLE_MAX_EDGE_RATIO] of that fork's own full-resolution baseline (superpixel halves each
     * axis, so 50 % is the expected landing point), and still above [DOWNSAMPLE_MIN_EDGE_RATIO] so a
     * frame truncated into a thin strip cannot pass a one-sided "smaller than 55%" test.
     */
    private fun assertDownsampledBothAxes(label: String, frame: DevelopedFrame, baseline: DevelopedFrame) {
        val maxW = (baseline.outWidth * DOWNSAMPLE_MAX_EDGE_RATIO).toInt()
        val maxH = (baseline.outHeight * DOWNSAMPLE_MAX_EDGE_RATIO).toInt()
        val minW = (baseline.outWidth * DOWNSAMPLE_MIN_EDGE_RATIO).toInt()
        val minH = (baseline.outHeight * DOWNSAMPLE_MIN_EDGE_RATIO).toInt()
        assertTrue(
            "$label: quarter-resolution frame is ${frame.outWidth}x${frame.outHeight} — both axes must be " +
                "below 55% of the ${baseline.outWidth}x${baseline.outHeight} same-fork baseline " +
                "(ceiling ${maxW}x${maxH})",
            frame.outWidth < maxW && frame.outHeight < maxH,
        )
        assertTrue(
            "$label: quarter-resolution frame is ${frame.outWidth}x${frame.outHeight} — below the " +
                "${minW}x${minH} sanity floor, which means a truncated strip rather than a half-scale frame",
            frame.outWidth > minW && frame.outHeight > minH,
        )
        step(
            "superpixel",
            "$label: ${frame.outWidth}x${frame.outHeight} vs ${baseline.outWidth}x${baseline.outHeight} " +
                "= ${"%.1f".format(100.0 * frame.outWidth / baseline.outWidth)}% x " +
                "${"%.1f".format(100.0 * frame.outHeight / baseline.outHeight)}%",
        )
    }

    /**
     * Open [sample] resident in Studio the way the engine-level tests do (index into MediaStore →
     * import at the library root → [StudioEngine.setCurrentNode]) and return the as-shot developed
     * frame, asserting it is a full-resolution frame. The grid/viewer detour is deliberately
     * skipped: [journey] already covers it, and every extra open costs the emulator another
     * 36..50 MP software demosaic.
     */
    private fun openResident(sample: Sample): DevelopedFrame {
        val uri = indexAndFind(sample)
            ?: throw AssertionError("${sample.label} not on the SD card at /sdcard/Pictures/rawdb/${sample.file}")
        step("sdcard", "source=${sample.file}")
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }
            ?: throw AssertionError("import produced no fs_node for $uri")
        StudioEngine.setCurrentNode(node.uriStorage)

        val ready = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        assertTrue("as-shot develop must reach Ready", ready is StudioRenderResult.Ready)
        val bytes = toBytes((ready as StudioRenderResult.Ready).model)
        val (w, h) = boundsOf(bytes)
        step("develop", "${sample.label} as-shot canvas frame: ${w}x${h} (${bytes.size} bytes)")
        assertTrue(
            "the as-shot frame is ${w}x${h} — that is an embedded preview, not a demosaiced full frame",
            w >= FULL_FRAME_MIN_WIDTH,
        )
        return DevelopedFrame(w, h, bytes)
    }

    /** Decode a PNG's dimensions without allocating its pixels. */
    private fun boundsOf(bytes: ByteArray): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        assertTrue("output is not a decodable PNG", opts.outWidth > 0)
        return opts.outWidth to opts.outHeight
    }

    // ---------------------------------------------------- grade fork (boost group / LOG)

    /**
     * The grade fork's engine-level user journey on a resident RAW (LUT, which needs a picked
     * file, is covered end to end by
     * [panasonicVLogAndDownloadedLutCubeBothTakeEffect]):
     *
     *  1. opening a RAW flips `isRawLoaded` true and leaves the
     *     Contrast/Saturation/LOG/LUT selection at the all-"none" default (no grade error);
     *  2. configuring contrast (1.25) derives the boost switch ON (saturation falls back to 1.0
     *     at Kotlin assembly), re-renders through the native rawalchemy path (`develop_and_grade`)
     *     and MOVES pixels vs the as-shot sRGB develop while keeping a full-frame color PNG;
     *  3. picking a log curve (S-Log3) on top re-renders again and moves pixels (the log-encoded
     *     frame is intentionally not color-checked — log encoding flattens chroma);
     *  4. LOG back to "none" while contrast stays configured deterministically reproduces the
     *     boost-only frame;
     *  5. contrast cleared again (both boost parameters unconfigured) returns the canvas to the
     *     develop fork, byte-identical to the as-shot frame (all-"none" is a plain reDevelop, not
     *     a graded black/linear buffer);
     *  6. switching the node away resets the grade selection, `isRawLoaded` and the error state.
     *
     * Every step also proves the new C++ grade path (log-space lookup, gamut matrix, log curve,
     * fused grading) executes inside the process without a native abort.
     */
    @Test
    fun boostAndLogGradesReRenderThroughEngineAndNoneRestoresDevelop() {
        val uri = indexAndFind(sonyArw7r)
            ?: throw AssertionError("Sony ARW not on the SD card at /sdcard/Pictures/rawdb/${sonyArw7r.file}")
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }!!
        StudioEngine.setCurrentNode(node.uriStorage)

        val initial = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        assertTrue("as-shot develop must reach Ready", initial is StudioRenderResult.Ready)
        val asShotBytes = toBytes((initial as StudioRenderResult.Ready).model)
        assertDevelopedIsColor(asShotBytes, "Sony ILCE-7R as-shot DEFAULT")

        runBlocking {
            assertTrue("a routed RAW must mark isRawLoaded", StudioEngine.isRawLoaded.first())
        }
        assertEquals(
            "grade selection starts at all-none on file open",
            StudioEngine.GradeSelection(),
            StudioEngine.gradeSelection.value,
        )
        assertNull(StudioEngine.gradeError.value)
        val spaces = StudioEngine.supportedLogSpaces()
        assertTrue("native log-space list must enumerate Sony S-Log3, got $spaces", "Sony S-Log3" in spaces)

        // 2) Boost ON via contrast=1.25 (Kotlin assembles saturation to its 1.0 fallback):
        // pixels must move, color must survive.
        StudioEngine.setGradeContrast(1.25f)
        val boosted = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = asShotBytes) }
        }
        step("grade", "boost ON -> ${boosted.outWidth}x${boosted.outHeight} (${boosted.bytes.size} bytes), differs")
        assertDevelopedIsColor(boosted.bytes, "Sony ILCE-7R boost ON")
        assertTrue(StudioEngine.gradeSelection.value.boostEnabled)
        assertEquals(1.25f, StudioEngine.gradeSelection.value.contrast)
        assertNull("saturation must stay unconfigured in the selection", StudioEngine.gradeSelection.value.saturation)
        assertNull("boost grade must not surface a grade error", StudioEngine.gradeError.value)

        // 3) Sony S-Log3 ON on top: gamut conversion + log encoding, pixels move again. The name is
        // the UI display name the shim enumerates; the shim resolves it back to upstream's "S-Log3".
        StudioEngine.setGradeLogSpace("Sony S-Log3")
        val logged = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = boosted.bytes) }
        }
        step("grade", "Sony S-Log3 -> ${logged.outWidth}x${logged.outHeight} (${logged.bytes.size} bytes), differs")
        assertNull("log grade must not surface a grade error", StudioEngine.gradeError.value)
        assertEquals("Sony S-Log3", StudioEngine.gradeSelection.value.logSpace)

        // 4) LOG none, Boost still ON — deterministic reproduction of the boost-only frame.
        StudioEngine.setGradeLogSpace(null)
        val boostOnly = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = logged.bytes) }
        }
        assertTrue(
            "removing the log curve while boost stays on must reproduce the boost-only frame",
            boostOnly.bytes.contentEquals(boosted.bytes),
        )

        // 5) Contrast cleared — both boost parameters unconfigured again, all-"none" returns the
        // plain develop fork, byte-identical to as-shot.
        StudioEngine.setGradeContrast(null)
        val restored = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = boostOnly.bytes) }
        }
        assertTrue(
            "all-none grade selection must restore the as-shot develop frame",
            restored.bytes.contentEquals(asShotBytes),
        )

        // 6) File switch resets every grade surface for the next file.
        StudioEngine.setCurrentNode(null)
        assertEquals(
            "leaving the node must reset the grade selection",
            StudioEngine.GradeSelection(),
            StudioEngine.gradeSelection.value,
        )
        assertFalse("leaving the node must clear isRawLoaded", StudioEngine.isRawLoaded.value)
        assertNull(StudioEngine.gradeError.value)
    }

    /**
     * UI-level grade journey through the REAL [StudioScreen]: with a RAW resident the grade bar is
     * rendered, the Contrast parameter dialog drives [StudioEngine.setGradeContrast] end to end
     * (a typed 1.25 derives the boost switch ON and moves pixels) and the LOG bottom sheet
     * enumerates the natively-listed log curves; picking S-Log3 from it drives a second real re-grade. The
     * contrast field is then cleared (blank = unset, switch OFF) and LOG returned to "none", and
     * the canvas must reproduce the as-shot develop frame. Popups are dismissed by picking an
     * option / OK ON PURPOSE — system back can reach the hosted MainActivity once the popup
     * settles and finish it. LUT needs a picked file and is covered end to end (engine level) by
     * [panasonicVLogAndDownloadedLutCubeBothTakeEffect].
     */
    @Test
    fun gradeBarChipsDriveGradingThroughRealStudioUi() {
        journey(sonyArw7r, expectRawler = true)
        val initialBytes = toBytes((StudioEngine.renderResult.value as StudioRenderResult.Ready).model)

        hostContent { AppTheme { StudioScreen() } }
        val none = context.getString(R.string.studio_grade_none)
        val tuneCd = context.getString(R.string.studio_cd_tune_image)
        val contrastCd = context.getString(R.string.studio_cd_contrast)
        val contrastTitle = context.getString(R.string.studio_contrast_title)
        val ok = context.getString(R.string.common_action_ok)
        val styleCd = context.getString(R.string.studio_cd_style_filter)
        val logCd = context.getString(R.string.studio_cd_log)
        val algorithmTab = context.getString(R.string.studio_grade_tab_algorithm)

        // TuneImage bar (Contrast / Saturation) is docked by the Tune category icon.
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(tuneCd).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(tuneCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(contrastCd).fetchSemanticsNodes().isNotEmpty()
        }
        step("grade-ui", "TuneImage bar shows the Contrast icon")

        // Contrast icon -> parameter dialog -> type 1.25 -> OK: a genuine native re-grade.
        composeRule.onNodeWithContentDescription(contrastCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(contrastTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasSetTextAction()).performTextInput("1.25")
        composeRule.onNodeWithText(ok).performClick()
        step("grade-ui", "entered contrast 1.25 in the parameter dialog")
        val boosted = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = initialBytes) }
        }
        assertDevelopedIsColor(boosted.bytes, "Sony ILCE-7R boost ON via UI")

        // Switch to the StyleFilter bar (LOG / LUT) via the PhotoFilter category icon, then pick
        // Sony S-Log3 by its aliased display name — the only spelling the sheet ever shows. Picking an
        // item (not system back) closes the bottom sheet deterministically — a back press would be
        // delivered to the hosted MainActivity and finish it. (The LOG button is icon-only, so the
        // sheet item is the only node carrying this text.)
        composeRule.onNodeWithContentDescription(styleCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(logCd).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(logCd).performClick()
        // New UI: the LOG picker is a bottom sheet that opens on the Recent tab; the full algorithm
        // catalogue lives on the "Choose algorithm" tab, so switch there before asserting/picking.
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(algorithmTab).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(algorithmTab).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText("Sony S-Log3").fetchSemanticsNodes().isNotEmpty()
        }
        step("grade-ui", "LOG bottom sheet enumerates native spaces (Sony S-Log3 present)")
        composeRule.onNodeWithText("Sony S-Log3").performClick()
        val logged = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = boosted.bytes) }
        }
        step("grade-ui", "picked Sony S-Log3 — native re-grade moved ${logged.bytes.size} bytes")

        // Contrast back to unset while Sony S-Log3 stays on: still a graded frame (log-only), differs
        // from contrast+log. The dialog opens prefilled with the current 1.25 — clear it and OK
        // (blank = unset, the derived boost switch turns off).
        composeRule.onNodeWithContentDescription(tuneCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(contrastCd).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(contrastCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(contrastTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasSetTextAction()).performTextClearance()
        composeRule.onNodeWithText(ok).performClick()
        step("grade-ui", "cleared contrast in the parameter dialog")
        val logOnly = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = logged.bytes) }
        }

        // LOG -> none: all-"none" returns the canvas to the as-shot develop frame.
        composeRule.onNodeWithContentDescription(styleCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(logCd).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(logCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(algorithmTab).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(algorithmTab).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithText(none).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(none).performClick()
        step("grade-ui", "picked none from the LOG bottom sheet")
        val restored = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = logOnly.bytes) }
        }
        assertTrue(
            "all-none via the operation bars must restore the as-shot develop frame",
            restored.bytes.contentEquals(initialBytes),
        )
    }

    // ---------------------------------------------------------------- grade fork (LUT cube)

    /**
     * The grade fork's COMPLETE user journey with the one external input the grade bar takes:
     * a real `.cube` 3D LUT file, on the Panasonic RAW (DC-S1R RW2), following the user request
     * "import a Panasonic image, load it into Studio, pick the V-Log curve, pick the LUT cube
     * downloaded from GitHub, and observe whether the log and the LUT actually take effect":
     *
     *  1. the corpus RW2 is imported and loaded into Studio exactly like
     *     [panasonicDcS1rRw2OpensInStudioThroughRawler]; the canvas is the as-shot full-frame
     *     color develop;
     *  2. **Panasonic V-Log** — [StudioEngine.setGradeLogSpace] re-renders through the native
     *     gamut-matrix + V-Log curve path; the frame must change and no grade error may surface;
     *  3. **LUT** — the cube (downloaded from fot-lab/V-Log-Alchemy by `smoke_emulator.yaml`,
     *     SHA-256 pinned, staged into the app's files via `run-as`) is republished as a
     *     `content://` uri — exactly the uri shape the system SAF picker returns — and handed to
     *     [StudioEngine.setGradeLut]; the engine copies it into its content-addressed cache
     *     (the copy is checksum-verified) and the native `loadCubeLUT` + tetrahedral apply runs
     *     in-process; the frame must change again, carry chroma (the VLog-input cube bakes the
     *     flat log image back to a display-referred CLASSIC Neg look), and no error may surface;
     *  4. clearing the LUT deterministically reproduces the V-Log-only frame;
     *  5. clearing the log returns the all-"none" develop fork, byte-identical to as-shot;
     *  6. leaving the node resets the whole grade selection.
     *
     * The cube is `FLog2C_to_CLASSIC-Neg_VLog.cube` from the V-Log-Alchemy repo: per that
     * repo's two-LUT workflow the `*_VLog.cube` files are LUT2-style creative cubes that expect
     * V-Log/V-Gamut INPUT and output a display-referred look — the exact output space of our
     * V-Log grade stage (`MAT_PROPHOTO_TO_V_GAMUT` + `LogCurve::V_Log` in rawalchemy's
     * color_data.h). This is a "both stages take effect" journey, not a Panasonic color-science
     * conformance check; its 33-point Resolve-generated header is parsed by the same
     * loadCubeLUT path RawAlchemyCpp itself exercises in its own Test fixtures.
     */
    @Test
    fun panasonicVLogAndDownloadedLutCubeBothTakeEffect() {
        val uri = indexAndFind(panasonicRw2)
            ?: throw AssertionError("Panasonic RW2 not on the SD card at /sdcard/Pictures/rawdb/${panasonicRw2.file}")
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }!!
        StudioEngine.setCurrentNode(node.uriStorage)

        // ---- 1) as-shot full-frame color canvas ----
        val initial = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        assertTrue("as-shot develop must reach Ready", initial is StudioRenderResult.Ready)
        val asShotBytes = toBytes((initial as StudioRenderResult.Ready).model)
        step("lut-e2e", "Panasonic as-shot frame = ${asShotBytes.size} bytes")
        assertDevelopedIsColor(asShotBytes, "Panasonic DC-S1R as-shot DEFAULT")

        runBlocking {
            assertTrue("a routed RAW must mark isRawLoaded", StudioEngine.isRawLoaded.first())
        }
        assertEquals(StudioEngine.GradeSelection(), StudioEngine.gradeSelection.value)
        assertNull(StudioEngine.gradeError.value)
        val spaces = StudioEngine.supportedLogSpaces()
        assertTrue("native log-space list must enumerate Panasonic V-Log, got $spaces", "Panasonic V-Log" in spaces)

        // ---- 2) Panasonic V-Log curve takes effect (flat log image, pixels move, no error) ----
        // The display name is what the menu enumerates; the shim maps it back to upstream's "V-Log".
        StudioEngine.setGradeLogSpace("Panasonic V-Log")
        val vlogOnly = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = asShotBytes) }
        }
        step("lut-e2e", "Panasonic V-Log -> ${vlogOnly.outWidth}x${vlogOnly.outHeight}, differs from as-shot")
        assertNull("Panasonic V-Log grade must not surface a grade error", StudioEngine.gradeError.value)
        assertEquals("Panasonic V-Log", StudioEngine.gradeSelection.value.logSpace)

        // ---- 3) the downloaded cube takes effect through the real SAF-shaped content uri ----
        val lutUri = pushedLutAsContentUri()
        StudioEngine.setGradeLut(lutUri)
        val lutted = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = vlogOnly.bytes) }
        }

        val selection = StudioEngine.gradeSelection.value
        assertNull("LUT grade must not surface a grade error", StudioEngine.gradeError.value)
        assertEquals("Panasonic V-Log stays selected while the LUT is on", "Panasonic V-Log", selection.logSpace)
        assertEquals(LUT_FIXTURE_NAME, selection.lutName)
        val lutPath = selection.lutPath
            ?: throw AssertionError("grade selection must carry the cached cube path after setGradeLut")

        // The engine copied the picked bytes verbatim into its content-addressed cache.
        val cachedHash = sha256Hex(java.io.File(lutPath).readBytes())
        assertEquals(
            "the cached cube must be the exact downloaded artifact (content-addressed copy)",
            LUT_FIXTURE_SHA256, cachedHash,
        )
        step("lut-e2e", "cube copied to cache: $lutPath sha256=$cachedHash")

        // The VLog-input cube outputs a display-referred color image — the visible proof the LUT
        // stage actually ran after the log stage, rather than leaving the flat log encoding.
        assertDevelopedIsColor(lutted.bytes, "Panasonic V-Log + $LUT_FIXTURE_NAME")
        step("lut-e2e", "V-Log + cube -> ${lutted.outWidth}x${lutted.outHeight}, color survived")

        // ---- 4) clear LUT: deterministic return to the V-Log-only frame ----
        StudioEngine.clearGradeLut()
        val backToVLog = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = lutted.bytes) }
        }
        assertTrue(
            "removing the cube must reproduce the V-Log-only frame",
            backToVLog.bytes.contentEquals(vlogOnly.bytes),
        )

        // ---- 5) clear LOG: all-none returns the as-shot develop frame ----
        StudioEngine.setGradeLogSpace(null)
        val restored = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = backToVLog.bytes) }
        }
        assertTrue(
            "all-none must restore the as-shot develop frame",
            restored.bytes.contentEquals(asShotBytes),
        )

        // ---- 6) node switch resets the grade surfaces ----
        StudioEngine.setCurrentNode(null)
        assertEquals(StudioEngine.GradeSelection(), StudioEngine.gradeSelection.value)
        assertFalse(StudioEngine.isRawLoaded.value)
        assertNull(StudioEngine.gradeError.value)
    }

    /**
     * The LUT fixture staged by `smoke_emulator.yaml`: the workflow downloads the cube from
     * fot-lab/V-Log-Alchemy, verifies its SHA-256, then — because shell-created directories on
     * the emulated SD card are not traversable by the app and SELinux blocks app reads of
     * `/data/local/tmp` — streams it into the app's internal files with
     * `adb shell run-as <pkg> cat > files/lut-fixture/...`.
     *
     * Here the bytes are republished through `MediaStore.Downloads`, which hands back the same
     * `content://` uri shape the system file picker's SAF callback delivers — so
     * [StudioEngine.setGradeLut] runs the exact production path (resolver DISPLAY_NAME query,
     * stream copy into the content-addressed cache) rather than a test-only file uri.
     */
    private fun pushedLutAsContentUri(): Uri {
        val src = java.io.File(context.filesDir, "lut-fixture/$LUT_FIXTURE_NAME")
        if (!src.isFile) {
            throw AssertionError(
                "LUT fixture missing at ${src.absolutePath} — the smoke workflow's " +
                    "installDebug + run-as staging step must place it before the tests run",
            )
        }
        val bytes = src.readBytes()
        val hash = sha256Hex(bytes)
        assertEquals(
            "staged cube must match the SHA-256 pinned from fot-lab/V-Log-Alchemy@$LUT_FIXTURE_REF",
            LUT_FIXTURE_SHA256, hash,
        )
        step("lut-fixture", "staged cube ${bytes.size} bytes sha256=$hash")

        assumeTrue(
            "MediaStore.Downloads requires API 29 (the smoke AVD is 36)",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        )
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, LUT_FIXTURE_NAME)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/FotLabE2E")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw AssertionError("MediaStore.Downloads insert returned null")
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        step("lut-fixture", "republished the cube as a content uri: $uri")
        return uri
    }

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * The USER's LUT journey at UI level: tap the grade bar's LUT chip → the "pick" menu item →
     * the [androidx.activity.result.contract.ActivityResultContracts.OpenDocument] contract fires
     * the system file picker → the picked `content://` uri flows through the real
     * `rememberLauncherForActivityResult` callback into [StudioEngine.setGradeLut] → the canvas
     * re-renders.
     *
     * The system DocumentsUI is an activity in ANOTHER process that a Compose test cannot drive
     * for real; the standard instrumentation technique is espresso-intents: [Intents.intending]
     * stubs the picker's response with a `content://` uri that points at the REAL downloaded cube
     * (republished into MediaStore by [pushedLutAsContentUri]), and [Intents.intended] afterwards
     * proves the app actually launched the picker intent. Everything app-side is production code:
     * chip click, menu item, contract launch, result delivery, cache copy, native LUT apply.
     *
     * Assertions: the picker intent fired and was answered, pixels moved, no grade error, the
     * selection carries the cube's display name, the chip relabels to the picked file, and the
     * chip's "clear" item deterministically restores the as-shot develop frame.
     */
    @Test
    fun lutChipOpensSystemPickerAndAppliesDownloadedCube() {
        // Engine-level setup (same entry points the grid journey ends in; the grid/viewer detour
        // is already covered by the other tests and each RAW develop costs emulator minutes).
        val uri = indexAndFind(panasonicRw2)
            ?: throw AssertionError("Panasonic RW2 not on the SD card at /sdcard/Pictures/rawdb/${panasonicRw2.file}")
        runBlocking { LibraryCore.importUris(parentId = LibraryRoot.ID, uris = listOf(uri)) }
        val node = runBlocking { LibraryCore.getByUri(uri.toString()) }!!
        StudioEngine.setCurrentNode(node.uriStorage)
        val initial = runBlocking {
            withTimeout(DECODE_TIMEOUT_MS) {
                StudioEngine.renderResult
                    .filterNot { it is StudioRenderResult.Idle || it is StudioRenderResult.Loading }
                    .first()
            }
        }
        assertTrue("as-shot develop must reach Ready", initial is StudioRenderResult.Ready)
        val asShotBytes = toBytes((initial as StudioRenderResult.Ready).model)

        // The REAL Studio operation bar, with a RAW resident so the StyleFilter (LOG/LUT) bar exists.
        hostContent { AppTheme { StudioScreen() } }
        val styleCd = context.getString(R.string.studio_cd_style_filter)
        val lutCd = context.getString(R.string.studio_cd_lut)
        val filterTab = context.getString(R.string.studio_grade_tab_filter)
        // Dock the StyleFilter bar (PhotoFilter category icon) so the LUT icon becomes visible.
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(styleCd).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(styleCd).performClick()
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(lutCd).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(StudioEngine.GradeSelection(), StudioEngine.gradeSelection.value)

        // Stub the system file picker to answer with the downloaded cube's content uri, then
        // walk the real UI: LUT icon -> "pick" item -> OpenDocument -> result delivery.
        val lutUri = pushedLutAsContentUri()
        Intents.init()
        try {
            intending(hasAction(Intent.ACTION_OPEN_DOCUMENT))
                .respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(lutUri)))

            composeRule.onNodeWithContentDescription(lutCd).performClick()
            // New UI: the LUT picker is a bottom sheet that opens on the Recent tab; the SAF file
            // picker lives on the "Choose filter" tab, so switch there before tapping "Choose file…".
            composeRule.waitUntil(30_000) {
                composeRule.onAllNodesWithText(filterTab).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(filterTab).performClick()
            val pick = context.getString(R.string.studio_grade_lut_pick)
            composeRule.waitUntil(30_000) {
                composeRule.onAllNodesWithText(pick).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(pick).performClick()
            step("lut-ui", "tapped the LUT icon and the pick item — OpenDocument launched")

            // The launcher really fired (and only our stub answered it — no real picker ran).
            intended(hasAction(Intent.ACTION_OPEN_DOCUMENT))

            // setGradeLut ran through the real callback: re-grade moves pixels, no error.
            val graded = runBlocking {
                withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = asShotBytes) }
            }
            assertNull("LUT pick via the UI must not surface a grade error", StudioEngine.gradeError.value)
            assertEquals(LUT_FIXTURE_NAME, StudioEngine.gradeSelection.value.lutName)
            step("lut-ui", "LUT applied (${graded.bytes.size} bytes); engine lutName = ${StudioEngine.gradeSelection.value.lutName}")

            // The LUT icon's clear item returns the canvas to the as-shot develop frame.
            composeRule.onNodeWithContentDescription(lutCd).performClick()
            composeRule.waitUntil(30_000) {
                composeRule.onAllNodesWithText(filterTab).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(filterTab).performClick()
            val clear = context.getString(R.string.studio_grade_lut_clear)
            composeRule.waitUntil(30_000) {
                composeRule.onAllNodesWithText(clear).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(clear).performClick()
            step("lut-ui", "tapped the clear item")
            val restored = runBlocking {
                withTimeout(DECODE_TIMEOUT_MS) { waitForDevelopedFrame(requireDifferentFrom = graded.bytes) }
            }
            assertTrue(
                "clearing the LUT via the operation bar must restore the as-shot develop frame",
                restored.bytes.contentEquals(asShotBytes),
            )
            assertNull(StudioEngine.gradeSelection.value.lutPath)
        } finally {
            Intents.release()
            StudioEngine.setCurrentNode(null)
        }
    }

    /**
     * Grade operation bars (Tune) are RAW-only: on the Coil/PNG route the Contrast/Saturation tools
     * stay on screen but self-disable (they depend on a loaded RAW), rather than the whole bar being
     * hidden. This is the per-tool gate — see the design note against the bar-level RAW guard.
     */
    @Test
    fun gradeBarIsHiddenOnPngRoute() {
        journey(pngControl(), expectRawler = false)
        hostContent { AppTheme { StudioScreen() } }
        composeRule.waitForIdle()
        // Dock the TuneImage bar — for a PNG it must render the boost-group icons, but disabled.
        val tuneCd = context.getString(R.string.studio_cd_tune_image)
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription(tuneCd).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(tuneCd).performClick()
        composeRule.waitForIdle()
        // The grade tools must be present (self-gated, not hidden) but disabled on the PNG/Coil route.
        composeRule.onNodeWithContentDescription(context.getString(R.string.studio_cd_contrast))
            .assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(context.getString(R.string.studio_cd_saturation))
            .assertIsNotEnabled()
        assertFalse("isRawLoaded must stay false for the PNG/Coil route", StudioEngine.isRawLoaded.value)
    }

    /**
     * Assert the developed PNG actually carries chroma: independent R/G/B channels. The grayscale
     * raw preview ([io.github.fotlab.fotlab.media.RawDecoder.decodeToPng]) writes R == G == B for
     * every pixel; a frame that merely "differs" from the preview could still be a re-encoded
     * grayscale, so a developed image must show a channel spread on a meaningful share of pixels.
     *
     * The 36-50 MP frame is decoded at [COLOR_CHECK_SAMPLE_SHIFT] downsampling — a full ARGB8
     * bitmap would not fit the emulator heap, but chroma presence survives a 32x downsample and
     * the int[] stays a few hundred KB.
     */
    private fun assertDevelopedIsColor(bytes: ByteArray, label: String) {
        val opts = BitmapFactory.Options().apply { inSampleSize = COLOR_CHECK_SAMPLE_SHIFT }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        assertTrue("$label: developed PNG is not decodable for the color check", bmp != null)
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bmp.recycle()

        var colored = 0
        var maxSpread = 0
        for (c in pixels) {
            val r = android.graphics.Color.red(c)
            val g = android.graphics.Color.green(c)
            val b = android.graphics.Color.blue(c)
            val spread = maxOf(kotlin.math.abs(r - g), kotlin.math.abs(g - b), kotlin.math.abs(r - b))
            if (spread > maxSpread) maxSpread = spread
            if (spread >= COLOR_SPREAD_MIN_LEVELS) colored++
        }
        val coloredRatio = colored.toDouble() / pixels.size
        step(
            "develop",
            "color check: $colored/${pixels.size} sampled pixels (${"%.2f".format(coloredRatio * 100)}%) " +
                "with channel spread >= $COLOR_SPREAD_MIN_LEVELS, max spread $maxSpread",
        )
        assertTrue(
            "$label: developed frame is grayscale — demosaic/white-balance/calibrate did not produce " +
                "color ($colored/${pixels.size} sampled pixels with channel spread >= $COLOR_SPREAD_MIN_LEVELS)",
            colored >= pixels.size / COLOR_COLORED_MIN_FRACTION,
        )
    }

    /** Read a `ByteBuffer` model out of [StudioRenderResult.Ready] without disturbing the buffer. */
    private fun toBytes(model: Any?): ByteArray {
        val buf = model as java.nio.ByteBuffer
        val dup = buf.asReadOnlyBuffer()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    /**
     * Wait for the engine to finish a develop pass and return the decoded PNG dimensions. A develop always
     * starts with a `Loading` transition, so we wait for that first — otherwise `first { Ready }` would
     * immediately match the frame already on canvas. The `Loading` transition also proves the click really
     * drove [StudioEngine.develop]/reDevelop through the native bridge (it is set before the coroutine
     * launches), so identical output can still be a genuine redevelop.
     *
     * Byte equality is EXPECTED for some valid user choices: the canvas is opened already developed with
     * the CFA-default algorithm (`DEFAULT`, which resolves to PPG on every Bayer camera here), and the
     * incompatible menu picks (bilinear-4 / X-Trans on a Bayer sensor) fall back to that same PPG — so
     * redeveloping with them deterministically reproduces the same PNG. Only callers that changed a
     * parameter guaranteed to move pixels (e.g. exposure EV) set [requireDifferentFrom].
     *
     * [minWidth] is the "not an embedded preview" floor. It defaults to [FULL_FRAME_MIN_WIDTH] and a
     * caller expecting a DOWNSAMPLED frame must lower it: a half-scale frame from a 4000 px sensor
     * would legitimately fall under the full-frame floor, so asserting that floor there would be
     * semantically wrong even though every 36..50 MP corpus sample happens to stay above it.
     */
    private suspend fun waitForDevelopedFrame(
        requireDifferentFrom: ByteArray? = null,
        minWidth: Int = FULL_FRAME_MIN_WIDTH,
    ): DevelopedFrame {
        StudioEngine.renderResult.filter { it is StudioRenderResult.Loading }.first()
        val ready = StudioEngine.renderResult
            .filterNot { it is StudioRenderResult.Loading }
            .filterIsInstance<StudioRenderResult.Ready>()
            .first()
        val bytes = toBytes(ready.model)
        if (requireDifferentFrom != null) {
            assertTrue(
                "developed frame must differ after the parameter change (redevelop actually recomputed)",
                !bytes.contentEquals(requireDifferentFrom),
            )
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        assertTrue("developed output is not a decodable PNG", opts.outWidth > 0)
        assertTrue(
            "developed frame is ${opts.outWidth}x${opts.outHeight} — below the $minWidth px floor",
            opts.outWidth >= minWidth,
        )
        return DevelopedFrame(opts.outWidth, opts.outHeight, bytes)
    }

    private data class DevelopedFrame(val outWidth: Int, val outHeight: Int, val bytes: ByteArray)

    // ---------------------------------------------------------------- staging

    /**
     * Makes the pushed file visible to the app the way a photo on the device is: index it into
     * MediaStore and return its `content://` uri.
     *
     * The uri MUST be a `content://` one: `LibraryCore.importUris` types the node with
     * `contentResolver.getType(uri)`, and a `file://` uri answers null — the node is then stored
     * as an unknown type and the grid treats it as "not media", so a tap would only select it.
     */
    private fun indexAndFind(sample: Sample): Uri? {
        val path = "/sdcard/Pictures/rawdb/${sample.file}"
        // The pushed RAW files live on the SD card: scanFile indexes them and returns the content://
        // uri the scanner produced. Use that directly — it is the authoritative result and avoids the
        // race where a DISPLAY_NAME re-query right after the scan returns nothing (the 5 raw failures:
        // scan returned media/19, the re-query a moment later found no row).
        val scanned = scanFile(path, sample.mime)
        if (scanned != null) {
            step("mediaStore", "content uri=$scanned")
            return scanned
        }
        // The PNG control is published straight into MediaStore (not on the SD card), so scanning the
        // sdcard path yields nothing. Fall back to a DISPLAY_NAME lookup, which is stable here because
        // the insert committed long before this call.
        step("mediaStore", "sdcard scan empty for ${sample.file}, querying MediaStore by name")
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
        )
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
            arrayOf(sample.file),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                step(
                    "mediaStore",
                    "row: name='${cursor.getString(1)}' mime='${cursor.getString(2)}' size=${cursor.getLong(3)}",
                )
                return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            }
        }
        step("mediaStore", "no MediaStore row for ${sample.file}")
        return null
    }

    /**
     * Index [path] into MediaStore via MediaScannerConnection and return the content:// uri the
     * scanner hands back. The callback uri is authoritative — re-querying MediaStore by DISPLAY_NAME
     * immediately afterwards races the scanner's own transaction commit and can return null. Returns
     * null when the scanner has nothing to index (e.g. the PNG control fixture, not on the SD card).
     */
    private fun scanFile(path: String, mime: String): Uri? {
        val latch = CountDownLatch(1)
        var result: Uri? = null
        MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime)) { scanned, uri ->
            step("scan", "scanned='$scanned' -> $uri")
            result = uri
            latch.countDown()
        }
        latch.await(60, TimeUnit.SECONDS)
        return result
    }

    /** Remove every live node so each test starts from an empty library grid (the root stays). */
    private suspend fun clearLibrary() {
        LibraryCore.childrenOf(LibraryRoot.ID).first().forEach { LibraryCore.removeNode(it) }
        LibraryCore.collections().first().forEach { LibraryCore.removeNode(it) }
    }

    /**
     * A tiny PNG published through MediaStore, as the Coil-branch control.
     *
     * The name is kept SHORT on purpose: the library grid renders names through
     * MiddleEllipsisText, which middle-truncates on the emulator's tiny 320px-wide screen, and
     * `onAllNodesWithText` matches the DISPLAYED (possibly truncated) string — so a long name like
     * `png_control.png` never satisfies the substring wait. `e2e.png` fits and matches, the same
     * convention the gesture tests use (`gNNN.png`).
     */
    private fun pngControl(): Sample {
        val name = "e2e.png"
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.MAGENTA)
        }
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        bitmap.recycle()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FotLabE2E")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw AssertionError("MediaStore insert returned null")
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        step("fixture", "published PNG control at $uri (${bytes.size} bytes)")
        return Sample(name, "image/png", name, "PNG control")
    }

    // ---------------------------------------------------------------- host

    /**
     * Replaces MainActivity's content view with [content]. The rule's `setContent` cannot be used:
     * MainActivity already composed in `onCreate` ("has already set content").
     */
    private fun hostContent(content: @Composable () -> Unit) {
        composeRule.runOnUiThread {
            val activity = composeRule.activity
            ComposeView(activity).let { cv ->
                cv.setContent(content)
                activity.setContentView(cv)
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        /** An embedded preview is at most ~2k px wide; every RAW here is 36 MP and up (7360 px+). */
        const val FULL_FRAME_MIN_WIDTH = 3000

        /** A 36..50 MP software demosaic on the emulator is slow; 8 min per sample (safety margin). */
        const val DECODE_TIMEOUT_MS = 480_000L

        /** BitmapFactory inSampleSize for the chroma check — keeps the decoded probe a few hundred KB. */
        const val COLOR_CHECK_SAMPLE_SHIFT = 32

        /** Min per-pixel R/G/B spread (8-bit levels) counted as "colored" on the linear (dark) PNG. */
        const val COLOR_SPREAD_MIN_LEVELS = 6

        /** At least 1/50 (2 %) of sampled pixels must be colored for the frame to count as demosaiced. */
        const val COLOR_COLORED_MIN_FRACTION = 50

        /**
         * The quarter-resolution demosaic's catalogue id. Spelled here rather than taken from
         * `StudioScreen` (a private Composable-file constant): this is the pipeline-side name the
         * native catalogue mints, and the UI's copy is a presentation detail.
         */
        const val SUPERPIXEL_ID = "rawler:superpixel"

        /**
         * Superpixel pass line: every axis must land strictly BELOW this fraction of that fork's
         * full-resolution baseline. Superpixel halves each axis, so the expected landing point is
         * 50 % and 55 % leaves room for the odd-dimension truncation.
         */
        const val DOWNSAMPLE_MAX_EDGE_RATIO = 0.55

        /**
         * Quarter-resolution sanity floor: a genuine half-scale frame sits near 50 %, so a frame
         * below 40 % is a truncated strip rather than a downsampled photograph — a one-sided
         * "smaller than the ceiling" test would accept it.
         */
        const val DOWNSAMPLE_MIN_EDGE_RATIO = 0.40

        /**
         * The grade-LUT fixture, fetched from fot-lab/V-Log-Alchemy by `smoke_emulator.yaml`:
         * a 33-point creative cube that expects V-Log/V-Gamut input. [LUT_FIXTURE_REF] is the
         * submodule commit the SHA-256 was taken from (external/V-Log-Alchemy tracks main).
         *
         * The hash pins the repository BLOB (LF line endings). Do NOT re-derive it from a
         * Windows working-tree copy of the submodule: git may check the cube out with CRLF
         * (that wrong hash silently shipped once and the CI checksum guard caught it). Rebuild
         * it with `git cat-file blob HEAD:<path> | sha256sum` or from the raw.githubusercontent
         * download.
         */
        const val LUT_FIXTURE_NAME = "FLog2C_to_CLASSIC-Neg_VLog.cube"
        const val LUT_FIXTURE_SHA256 = "3e2da957fc86cbe06d382ec68ae653df7a70d2de577d521c829b48d7c5a37d02"
        const val LUT_FIXTURE_REF = "e51ba9a23458ff5c316f630b860eb0201139d126"
    }
}
