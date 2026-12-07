package com.photo_editor.my_photo_editor.ui.scan

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.photo_editor.my_photo_editor.utils.BitmapLoader
import com.photo_editor.my_photo_editor.utils.PdfMaker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** One scanned page: where it came from, how it is cut, turned and cleaned, and the result. */
data class ScanPage(
    val id: Long,
    val source: Uri,
    /** Delete [source] when the page goes (it is our own camera file). */
    val ownsSource: Boolean,
    val quad: FloatArray,
    val rotation: Int,
    val filter: ScanFilter,
    val output: File?,
    /** Changes every time [output] is rewritten, so screens reload it. */
    val version: Int
)

enum class ScanScreen { CAMERA, ADJUST, REVIEW }

/** What the corner screen is editing. */
class AdjustState(
    val source: Uri,
    val ownsSource: Boolean,
    /** Page being re-cropped, or null for a new page. */
    val pageId: Long?,
    val bitmap: Bitmap,
    val quad: FloatArray,
    /** Corners found automatically (null when no page was found). */
    val detected: FloatArray?
)

class DocumentScanViewModel(app: Application) : AndroidViewModel(app) {

    sealed class Event {
        data class Saved(val pdf: Uri, val pages: List<Uri>) : Event()
        data class Message(val text: String) : Event()
    }

    private val dir = File(app.cacheDir, "scan").apply { mkdirs() }
    private var nextId = System.currentTimeMillis()
    private val renderLock = Mutex()

    private val _screen = MutableStateFlow(ScanScreen.CAMERA)
    val screen: StateFlow<ScanScreen> = _screen.asStateFlow()

    private val _pages = MutableStateFlow<List<ScanPage>>(emptyList())
    val pages: StateFlow<List<ScanPage>> = _pages.asStateFlow()

    private val _current = MutableStateFlow(0)
    val current: StateFlow<Int> = _current.asStateFlow()

    private val _adjust = MutableStateFlow<AdjustState?>(null)
    val adjust: StateFlow<AdjustState?> = _adjust.asStateFlow()

    /** Non-null while something slow runs ("Saving PDF…"). */
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 4)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    /** Filter for new pages: the last one the person picked. */
    private var defaultFilter = ScanFilter.AUTO

    init {
        // Leftovers from an earlier scan are no longer needed.
        dir.listFiles()?.forEach { it.delete() }
    }

    fun newCaptureFile(): File = File(dir, "capture_${nextId++}.jpg")

    // ------------------------------------------------------------------ camera / import

    fun onCaptured(file: File) = openAdjust(Uri.fromFile(file), ownsSource = true, pageId = null)

    fun onImported(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            openAdjust(uris[0], ownsSource = false, pageId = null)
            return
        }
        viewModelScope.launch {
            _busy.value = "Finding pages…"
            var failed = 0
            for (uri in uris) {
                val quad = withContext(Dispatchers.Default) {
                    BitmapLoader.decodeUpright(getApplication(), uri, DISPLAY_EDGE)?.let { bmp ->
                        (DocumentDetector.detect(bmp) ?: FULL.copyOf()).also { bmp.recycle() }
                    }
                }
                if (quad == null) { failed++; continue }
                val page = ScanPage(nextId++, uri, false, quad, 0, defaultFilter, null, 0)
                _pages.value = _pages.value + page
                render(page.id)
            }
            _busy.value = null
            if (failed > 0) _events.emit(Event.Message("$failed photo(s) couldn't be opened"))
            if (_pages.value.isNotEmpty()) {
                _current.value = _pages.value.lastIndex
                _screen.value = ScanScreen.REVIEW
            }
        }
    }

    private fun openAdjust(source: Uri, ownsSource: Boolean, pageId: Long?) {
        viewModelScope.launch {
            _busy.value = "Finding the page…"
            val result = withContext(Dispatchers.Default) {
                val bmp = BitmapLoader.decodeUpright(getApplication(), source, DISPLAY_EDGE) ?: return@withContext null
                bmp to DocumentDetector.detect(bmp)
            }
            _busy.value = null
            if (result == null) {
                _events.emit(Event.Message("Couldn't open this photo"))
                if (ownsSource) File(source.path ?: "").delete()
                return@launch
            }
            val (bmp, detected) = result
            val existing = pageId?.let { id -> _pages.value.firstOrNull { it.id == id } }
            val quad = existing?.quad ?: detected ?: FULL.copyOf()
            _adjust.value = AdjustState(source, ownsSource, pageId, bmp, quad, detected)
            _screen.value = ScanScreen.ADJUST
        }
    }

    // ------------------------------------------------------------------ corners

    fun applyAdjust(quad: FloatArray) {
        val state = _adjust.value ?: return
        val id: Long
        if (state.pageId == null) {
            id = nextId++
            _pages.value = _pages.value + ScanPage(id, state.source, state.ownsSource, quad, 0, defaultFilter, null, 0)
            _current.value = _pages.value.lastIndex
        } else {
            id = state.pageId
            update(id) { it.copy(quad = quad) }
        }
        closeAdjust()
        _screen.value = ScanScreen.REVIEW
        viewModelScope.launch { render(id) }
    }

    /** Leaves the corner screen: back to the pages when re-cropping, else to the camera. */
    fun cancelAdjust() {
        val state = _adjust.value
        if (state?.pageId != null) {
            closeAdjust()
            _screen.value = ScanScreen.REVIEW
        } else {
            retake()
        }
    }

    /** Back to the camera for another shot of this page. */
    fun retake() {
        val state = _adjust.value
        if (state != null && state.pageId == null && state.ownsSource) File(state.source.path ?: "").delete()
        closeAdjust()
        _screen.value = ScanScreen.CAMERA
    }

    private fun closeAdjust() {
        _adjust.value = null
    }

    // ------------------------------------------------------------------ review

    fun select(index: Int) {
        if (index in _pages.value.indices) _current.value = index
    }

    fun addPage() {
        _screen.value = ScanScreen.CAMERA
    }

    fun showReview() {
        if (_pages.value.isNotEmpty()) _screen.value = ScanScreen.REVIEW
    }

    fun cropCurrent() {
        val page = _pages.value.getOrNull(_current.value) ?: return
        openAdjust(page.source, page.ownsSource, page.id)
    }

    fun rotateCurrent() {
        val page = _pages.value.getOrNull(_current.value) ?: return
        update(page.id) { it.copy(rotation = (it.rotation + 90) % 360) }
        viewModelScope.launch { render(page.id) }
    }

    fun setFilter(filter: ScanFilter) {
        val page = _pages.value.getOrNull(_current.value) ?: return
        defaultFilter = filter
        if (page.filter == filter) return
        update(page.id) { it.copy(filter = filter) }
        viewModelScope.launch { render(page.id) }
    }

    /** Same look on every page. */
    fun applyFilterToAll() {
        val filter = _pages.value.getOrNull(_current.value)?.filter ?: return
        _pages.value.filter { it.filter != filter }.forEach { p ->
            update(p.id) { it.copy(filter = filter) }
            viewModelScope.launch { render(p.id) }
        }
    }

    fun deleteCurrent() {
        val list = _pages.value
        val page = list.getOrNull(_current.value) ?: return
        page.output?.delete()
        if (page.ownsSource) File(page.source.path ?: "").delete()
        _pages.value = list - page
        _current.value = _current.value.coerceAtMost((_pages.value.size - 1).coerceAtLeast(0))
        if (_pages.value.isEmpty()) _screen.value = ScanScreen.CAMERA
    }

    fun move(from: Int, to: Int) {
        val list = _pages.value.toMutableList()
        if (from !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(from))
        _pages.value = list
        _current.value = to
    }

    private fun update(id: Long, change: (ScanPage) -> ScanPage) {
        _pages.value = _pages.value.map { if (it.id == id) change(it) else it }
    }

    /** Cuts, turns and cleans one page into its JPEG. */
    private suspend fun render(id: Long): Unit = renderLock.withLock {
        val page = _pages.value.firstOrNull { it.id == id } ?: return@withLock
        val file = withContext(Dispatchers.Default) {
            try {
                val src = BitmapLoader.decodeUpright(getApplication(), page.source, SOURCE_EDGE) ?: return@withContext null
                val warped = ScanProcessor.warp(src, page.quad, page.rotation)
                src.recycle()
                val done = ScanProcessor.applyFilter(warped, page.filter)
                warped.recycle()
                val f = File(dir, "page_${page.id}_${System.nanoTime()}.jpg")
                FileOutputStream(f).use { done.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                done.recycle()
                f
            } catch (e: OutOfMemoryError) {
                null
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
        if (file == null) {
            _events.emit(Event.Message("Couldn't process this page"))
            return@withLock
        }
        // The page may have changed or gone while this ran.
        val now = _pages.value.firstOrNull { it.id == id }
        if (now == null || now.quad !== page.quad || now.rotation != page.rotation || now.filter != page.filter) {
            file.delete()
            if (now != null) viewModelScope.launch { render(id) }
            return@withLock
        }
        now.output?.delete()
        update(id) { it.copy(output = file, version = it.version + 1) }
    }

    // ------------------------------------------------------------------ save

    fun save() {
        val pages = _pages.value
        if (pages.isEmpty()) return
        viewModelScope.launch {
            _busy.value = "Saving PDF…"
            // Wait for pages still being processed.
            renderLock.withLock { }
            val ready = _pages.value.mapNotNull { it.output?.takeIf { f -> f.exists() } }
            if (ready.size != _pages.value.size) {
                _busy.value = null
                _events.emit(Event.Message("Some pages are still being prepared. Try again."))
                return@launch
            }
            val pdf = File(dir, "scan_${System.currentTimeMillis()}.pdf")
            val result = withContext(Dispatchers.IO) {
                try {
                    PdfMaker.create(
                        getApplication(),
                        ready.map { Uri.fromFile(it) },
                        PdfMaker.Options(
                            pageSize = PdfMaker.PageSize.FIT,
                            margin = PdfMaker.Margin.NONE,
                            quality = PdfMaker.Quality.HIGH
                        ),
                        pdf
                    )
                } catch (e: Exception) {
                    e.printStackTrace()
                    null
                }
            }
            _busy.value = null
            if (result == null || result.pages == 0) {
                _events.emit(Event.Message("Couldn't create the PDF"))
            } else {
                _events.emit(Event.Saved(Uri.fromFile(pdf), ready.map { Uri.fromFile(it) }))
            }
        }
    }

    override fun onCleared() {
        _adjust.value = null
    }

    companion object {
        val FULL = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        const val DISPLAY_EDGE = 1600
        const val SOURCE_EDGE = 3200
    }
}
