package com.photo_editor.my_photo_editor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.photo_editor.my_photo_editor.databinding.ActivityDocumentScanBinding
import com.photo_editor.my_photo_editor.ui.AppDialog
import com.photo_editor.my_photo_editor.ui.scan.DocumentDetector
import com.photo_editor.my_photo_editor.ui.scan.DocumentScanViewModel
import com.photo_editor.my_photo_editor.ui.scan.ScanFilter
import com.photo_editor.my_photo_editor.ui.scan.ScanPage
import com.photo_editor.my_photo_editor.ui.scan.ScanScreen
import com.photo_editor.my_photo_editor.utils.AnalyticsManager
import com.photo_editor.my_photo_editor.utils.BitmapLoader
import com.photo_editor.my_photo_editor.utils.appColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * The app's own document scanner: camera with live page outline, corner adjustment with a
 * magnifier, clean-up looks (Auto, Greyscale, Black & white), several pages, saved as a PDF.
 * Everything runs on the phone. Returns the PDF and the page JPEGs to the caller.
 */
class DocumentScanActivity : BaseActivity() {

    companion object {
        const val EXTRA_PDF = "SCAN_PDF"
        const val EXTRA_PAGES = "SCAN_PAGES"

        fun intent(context: Context) = Intent(context, DocumentScanActivity::class.java)

        private const val ANALYZE_INTERVAL_MS = 220L
    }

    override fun getScreenTag(): String = "DocumentScan"

    // Camera and pages look best on dark, like the other photo tools.
    override val alwaysDark = true

    private lateinit var binding: ActivityDocumentScanBinding
    private val viewModel: DocumentScanViewModel by viewModels()

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private lateinit var analysisExecutor: ExecutorService
    private var lastAnalysis = 0L
    private var torchOn = false
    private var capturing = false
    /** Picture shape seen by the analyser (upright), to place the outline over the preview. */
    @Volatile private var pictureAspect = 3f / 4f

    private val thumbCache = LruCache<String, Bitmap>(24)
    private lateinit var pagesAdapter: PagesAdapter
    private val filterChips = HashMap<ScanFilter, TextView>()
    private var shownPageKey: String? = null

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showPermissionNeeded()
    }

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        if (uris.isNotEmpty()) viewModel.onImported(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDocumentScanBinding.inflate(layoutInflater)
        setContentView(binding.root)
        analysisExecutor = Executors.newSingleThreadExecutor()

        applyBottomInsets(binding.cameraControls, 20)
        applyBottomInsets(binding.adjustControls, 12)
        applyBottomInsets(binding.reviewBottom, 12)

        setupHeader()
        setupCamera()
        setupAdjust()
        setupReview()
        observe()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
    }

    private fun applyBottomInsets(view: View, baseDp: Int) {
        val base = (baseDp * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            v.updatePadding(bottom = base + insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }

    // ------------------------------------------------------------------ header & back

    private fun setupHeader() {
        binding.btnBack.setOnClickListener {
            AnalyticsManager.logEvent("DocumentScan_btnBack_click")
            goBack()
        }
        binding.btnFlash.setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
            binding.btnFlash.setImageResource(if (torchOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
        }
    }

    private fun goBack() {
        when (viewModel.screen.value) {
            ScanScreen.ADJUST -> viewModel.cancelAdjust()
            ScanScreen.CAMERA -> if (viewModel.pages.value.isNotEmpty()) viewModel.showReview() else finish()
            ScanScreen.REVIEW -> confirmDiscard()
        }
    }

    private fun confirmDiscard() {
        val count = viewModel.pages.value.size
        AppDialog.Builder(this)
            .setIcon(R.drawable.ic_g_delete, R.color.lumina_danger)
            .setTitle("Discard scan?")
            .setMessage(if (count == 1) "The scanned page will be lost." else "The $count scanned pages will be lost.")
            .setNegativeButton("Keep editing", null)
            .setPositiveButton("Discard") { _, _ -> finish() }
            .setDestructive()
            .show()
    }

    // ------------------------------------------------------------------ camera

    private fun setupCamera() {
        binding.btnShutter.setOnClickListener { takePhoto() }
        binding.btnGallery.setOnClickListener {
            AnalyticsManager.logEvent("DocumentScan_import_click")
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        binding.btnPages.setOnClickListener { viewModel.showReview() }
        binding.btnAllowCamera.setOnClickListener {
            if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                requestCamera.launch(Manifest.permission.CAMERA)
            } else {
                // Permanently denied: only the system settings can turn it back on.
                startActivity(
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.fromParts("package", packageName, null))
                )
            }
        }
        binding.previewFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateOverlayRect() }
    }

    private fun ensureCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else if (!getSharedPreferences("scan", MODE_PRIVATE).getBoolean("camera_asked", false)) {
            getSharedPreferences("scan", MODE_PRIVATE).edit().putBoolean("camera_asked", true).apply()
            requestCamera.launch(Manifest.permission.CAMERA)
        } else {
            showPermissionNeeded()
        }
    }

    private fun showPermissionNeeded() {
        binding.permissionLayout.isVisible = true
        binding.tvHint.isVisible = false
        binding.btnShutter.isEnabled = false
        binding.btnFlash.isVisible = false
    }

    private fun startCamera() {
        binding.permissionLayout.isVisible = false
        binding.tvHint.isVisible = true
        binding.btnShutter.isEnabled = true
        if (cameraProvider != null) {
            bindCamera()
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                cameraProvider = future.get()
                bindCamera()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "Camera isn't available", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        if (viewModel.screen.value != ScanScreen.CAMERA) return
        val rotation = binding.previewView.display?.rotation ?: android.view.Surface.ROTATION_0
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        val preview = Preview.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(rotation)
            .build()
            .also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(selector)
            .setTargetRotation(rotation)
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(rotation)
            .build()
            .also { it.setAnalyzer(analysisExecutor, ::analyze) }
        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis)
            imageCapture = capture
            val hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
            binding.btnFlash.isVisible = hasFlash
            if (hasFlash && torchOn) camera?.cameraControl?.enableTorch(true)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Camera isn't available", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopCamera() {
        cameraProvider?.unbindAll()
        camera = null
        imageCapture = null
        binding.overlay.setQuad(null)
    }

    /** Finds the page in a camera frame (grey plane only) and shows its outline. */
    private fun analyze(image: ImageProxy) {
        image.use { img ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalysis < ANALYZE_INTERVAL_MS || capturing) return
            lastAnalysis = now
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val w = img.width
            val h = img.height
            // Sample every few pixels so the detector gets ~360px on the long edge.
            val step = max(1, max(w, h) / 360)
            val sw = w / step
            val sh = h / step
            val gray = FloatArray(sw * sh)
            for (y in 0 until sh) {
                val row = y * step * rowStride
                for (x in 0 until sw) gray[y * sw + x] = (buf.get(row + x * step).toInt() and 0xFF).toFloat()
            }
            val quad = DocumentDetector.detectGray(gray, sw, sh)
            val rot = img.imageInfo.rotationDegrees
            val upright = quad?.let { rotateQuad(it, rot) }
            pictureAspect = if (rot % 180 == 0) w.toFloat() / h else h.toFloat() / w
            runOnUiThread {
                if (viewModel.screen.value != ScanScreen.CAMERA || isFinishing) return@runOnUiThread
                updateOverlayRect()
                binding.overlay.setQuad(upright)
                binding.tvHint.text = if (upright != null) "Page found · tap the button to scan" else "Point the camera at a page"
            }
        }
    }

    /** Turns sensor-space corners upright and keeps them clockwise from top-left. */
    private fun rotateQuad(q: FloatArray, degrees: Int): FloatArray {
        val pts = Array(4) { i ->
            val x = q[i * 2]; val y = q[i * 2 + 1]
            when (degrees) {
                90 -> floatArrayOf(1 - y, x)
                180 -> floatArrayOf(1 - x, 1 - y)
                270 -> floatArrayOf(y, 1 - x)
                else -> floatArrayOf(x, y)
            }
        }
        return orderClockwise(pts)
    }

    private fun orderClockwise(pts: Array<FloatArray>): FloatArray {
        // Top-left has the smallest x+y, bottom-right the largest; top-right the smallest y-x.
        val tl = pts.minBy { it[0] + it[1] }
        val br = pts.maxBy { it[0] + it[1] }
        val tr = pts.minBy { it[1] - it[0] }
        val bl = pts.maxBy { it[1] - it[0] }
        return floatArrayOf(tl[0], tl[1], tr[0], tr[1], br[0], br[1], bl[0], bl[1])
    }

    private fun updateOverlayRect() {
        val vw = binding.previewFrame.width.toFloat()
        val vh = binding.previewFrame.height.toFloat()
        if (vw <= 0 || vh <= 0) return
        val a = pictureAspect
        val (cw, ch) = if (vw / vh > a) vh * a to vh else vw to vw / a
        binding.overlay.setContentRect(RectF((vw - cw) / 2, (vh - ch) / 2, (vw + cw) / 2, (vh + ch) / 2))
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (capturing) return
        AnalyticsManager.logEvent("DocumentScan_shutter_click")
        capturing = true
        binding.btnShutter.isEnabled = false
        val file = viewModel.newCaptureFile()
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    capturing = false
                    binding.btnShutter.isEnabled = true
                    viewModel.onCaptured(file)
                }

                override fun onError(exception: ImageCaptureException) {
                    exception.printStackTrace()
                    capturing = false
                    binding.btnShutter.isEnabled = true
                    Toast.makeText(this@DocumentScanActivity, "Couldn't take the photo. Try again.", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    // ------------------------------------------------------------------ corners

    private fun setupAdjust() {
        binding.btnRetake.setOnClickListener {
            if (viewModel.adjust.value?.pageId != null) viewModel.cancelAdjust() else viewModel.retake()
        }
        binding.btnAutoCorners.setOnClickListener {
            val state = viewModel.adjust.value ?: return@setOnClickListener
            val full = binding.cornerView.corners().contentEquals(DocumentScanViewModel.FULL)
            if (full && state.detected != null) binding.cornerView.setCorners(state.detected)
            else binding.cornerView.setCorners(DocumentScanViewModel.FULL)
            updateAutoButton()
        }
        binding.cornerView.onChanged = { updateAutoButton() }
        binding.btnApply.setOnClickListener {
            if (!binding.cornerView.isValid()) {
                Toast.makeText(this, "The corners cross over. Move them to the page's corners.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AnalyticsManager.logEvent("DocumentScan_apply_click")
            viewModel.applyAdjust(binding.cornerView.corners())
        }
    }

    private fun updateAutoButton() {
        val state = viewModel.adjust.value ?: return
        val full = binding.cornerView.corners().contentEquals(DocumentScanViewModel.FULL)
        binding.btnAutoCorners.text = if (full && state.detected != null) "Detect page" else "Full photo"
        // Nothing to switch to when no page was found and the outline already is the whole photo.
        binding.btnAutoCorners.isEnabled = !(full && state.detected == null)
        binding.btnAutoCorners.alpha = if (binding.btnAutoCorners.isEnabled) 1f else 0.4f
    }

    // ------------------------------------------------------------------ review

    private fun setupReview() {
        pagesAdapter = PagesAdapter()
        binding.rvPages.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        binding.rvPages.adapter = pagesAdapter

        val density = resources.displayMetrics.density
        ScanFilter.values().forEachIndexed { i, filter ->
            val chip = TextView(this).apply {
                text = filter.label
                gravity = android.view.Gravity.CENTER
                textSize = 13f
                setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
                setOnClickListener {
                    AnalyticsManager.logEvent("DocumentScan_filter_${filter.name.lowercase()}")
                    viewModel.setFilter(filter)
                }
                setOnLongClickListener {
                    viewModel.setFilter(filter)
                    viewModel.applyFilterToAll()
                    Toast.makeText(this@DocumentScanActivity, "${filter.label} applied to all pages", Toast.LENGTH_SHORT).show()
                    true
                }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (i > 0) lp.marginStart = (8 * density).toInt()
            binding.filterChips.addView(chip, lp)
            filterChips[filter] = chip
        }

        binding.actionAdd.setOnClickListener { viewModel.addPage() }
        binding.actionCrop.setOnClickListener { viewModel.cropCurrent() }
        binding.actionRotate.setOnClickListener { viewModel.rotateCurrent() }
        binding.actionDelete.setOnClickListener { confirmDeletePage() }
        binding.btnSavePdf.setOnClickListener {
            AnalyticsManager.logEvent("DocumentScan_save_click")
            viewModel.save()
        }
    }

    private fun confirmDeletePage() {
        val pages = viewModel.pages.value
        if (pages.isEmpty()) return
        AppDialog.Builder(this)
            .setIcon(R.drawable.ic_g_delete, R.color.lumina_danger)
            .setTitle("Delete this page?")
            .setMessage("Page ${viewModel.current.value + 1} will be removed from the scan.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ -> viewModel.deleteCurrent() }
            .setDestructive()
            .show()
    }

    private fun styleChip(chip: TextView, selected: Boolean) {
        chip.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
        val color = if (selected) appColor(R.color.white) else appColor(R.color.lumina_text_secondary)
        chip.setTextColor(color)
        chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        TextViewCompat.setCompoundDrawableTintList(chip, ColorStateList.valueOf(color))
    }

    // ------------------------------------------------------------------ state

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.screen.collect { showScreen(it) } }
                launch {
                    viewModel.adjust.collect { state ->
                        if (state != null) {
                            binding.cornerView.setImage(state.bitmap, state.quad)
                            binding.btnRetake.text = if (state.pageId != null) "Cancel" else if (state.ownsSource) "Retake" else "Cancel"
                            binding.tvAdjustHint.text = if (state.detected == null && state.pageId == null)
                                "No page edges found. Drag the corners to the page."
                            else "Drag the corners to the edges of the page"
                            updateAutoButton()
                        } else {
                            binding.cornerView.setImage(null, null)
                        }
                    }
                }
                launch { viewModel.pages.collect { renderPages() } }
                launch { viewModel.current.collect { renderPages() } }
                launch {
                    viewModel.busy.collect { text ->
                        binding.busyLayout.isVisible = text != null
                        binding.tvBusy.text = text
                    }
                }
                launch { viewModel.events.collect { handleEvent(it) } }
            }
        }
    }

    private fun showScreen(screen: ScanScreen) {
        binding.cameraPanel.isVisible = screen == ScanScreen.CAMERA
        binding.adjustPanel.isVisible = screen == ScanScreen.ADJUST
        binding.reviewPanel.isVisible = screen == ScanScreen.REVIEW
        binding.btnFlash.isVisible = screen == ScanScreen.CAMERA && camera?.cameraInfo?.hasFlashUnit() == true
        binding.tvTitle.text = when (screen) {
            ScanScreen.CAMERA -> "Scan document"
            ScanScreen.ADJUST -> "Adjust corners"
            ScanScreen.REVIEW -> "Review scan"
        }
        if (screen == ScanScreen.CAMERA) ensureCamera() else stopCamera()
    }

    private fun renderPages() {
        val pages = viewModel.pages.value
        val current = viewModel.current.value.coerceIn(0, max(0, pages.size - 1))
        pagesAdapter.submit(pages, current)

        // Camera: last page thumbnail with the count.
        binding.btnPages.visibility = if (pages.isEmpty()) View.INVISIBLE else View.VISIBLE
        binding.tvPageCount.text = pages.size.toString()
        pages.lastOrNull()?.let { loadThumb(it, binding.ivLastPage) }

        val page = pages.getOrNull(current) ?: return
        filterChips.forEach { (f, chip) -> styleChip(chip, f == page.filter) }
        binding.actionDelete.isEnabled = pages.isNotEmpty()
        binding.btnSavePdf.text = if (pages.size == 1) "Save PDF" else "Save PDF · ${pages.size} pages"

        val key = "${page.id}_${page.version}"
        binding.pageProgress.isVisible = page.output == null
        if (key == shownPageKey) return
        val file = page.output ?: return
        shownPageKey = key
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                BitmapLoader.decodeUpright(this@DocumentScanActivity, Uri.fromFile(file), 1800)
            }
            if (shownPageKey == key) binding.ivPage.setImageBitmap(bmp)
        }
    }

    private fun loadThumb(page: ScanPage, into: ImageView) {
        val file = page.output
        if (file == null) { into.setImageDrawable(null); return }
        val key = "${page.id}_${page.version}"
        into.tag = key
        thumbCache.get(key)?.let { into.setImageBitmap(it); return }
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                BitmapLoader.decodeUpright(this@DocumentScanActivity, Uri.fromFile(file), 240)
            } ?: return@launch
            thumbCache.put(key, bmp)
            if (into.tag == key) into.setImageBitmap(bmp)
        }
    }

    private fun handleEvent(event: DocumentScanViewModel.Event) {
        when (event) {
            is DocumentScanViewModel.Event.Message -> Toast.makeText(this, event.text, Toast.LENGTH_SHORT).show()
            is DocumentScanViewModel.Event.Saved -> {
                setResult(
                    RESULT_OK,
                    Intent()
                        .putExtra(EXTRA_PDF, event.pdf.toString())
                        .putStringArrayListExtra(EXTRA_PAGES, ArrayList(event.pages.map { it.toString() }))
                )
                finish()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::analysisExecutor.isInitialized) analysisExecutor.shutdown()
    }

    // ------------------------------------------------------------------ page strip

    private inner class PagesAdapter : RecyclerView.Adapter<PagesAdapter.Holder>() {
        private var items: List<ScanPage> = emptyList()
        private var selected = 0

        @SuppressLint("NotifyDataSetChanged")
        fun submit(list: List<ScanPage>, current: Int) {
            items = list
            selected = current
            notifyDataSetChanged()
            if (list.isNotEmpty()) binding.rvPages.scrollToPosition(min(current, list.size - 1))
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.ivThumb)
            val frame: View = view.findViewById(R.id.selectedFrame)
            val number: TextView = view.findViewById(R.id.tvNumber)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_scan_page, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val page = items[position]
            holder.number.text = (position + 1).toString()
            holder.frame.isVisible = position == selected
            loadThumb(page, holder.thumb)
            holder.itemView.setOnClickListener { viewModel.select(holder.bindingAdapterPosition) }
        }
    }
}
