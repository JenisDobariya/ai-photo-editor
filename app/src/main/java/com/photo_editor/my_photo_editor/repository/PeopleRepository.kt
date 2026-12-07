package com.photo_editor.my_photo_editor.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.photo_editor.my_photo_editor.db.AppDatabase
import com.photo_editor.my_photo_editor.db.FaceEntry
import com.photo_editor.my_photo_editor.db.FaceScan
import com.photo_editor.my_photo_editor.model.MediaFile
import com.photo_editor.my_photo_editor.model.MediaType
import com.photo_editor.my_photo_editor.utils.BitmapLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * On-device "People" albums. Every photo is scanned once for faces (ML Kit face detection);
 * each clear face is aligned by its eyes, nose and mouth and turned into a 128-number face
 * code by MobileFaceNet (assets/mobile_face_net.tflite). Faces whose codes point the same way
 * are grouped into one person.
 *
 * Runs incrementally in the background like [SmartIndexRepository]; nothing leaves the phone.
 */
object PeopleRepository {

    /** One person: every photo they appear on (newest first) and the face used as cover. */
    data class Person(
        val id: Long,
        val coverUri: Uri,
        val coverBox: FloatArray,
        val uris: List<Uri>
    ) {
        override fun equals(other: Any?) = other is Person && other.id == id &&
                other.coverUri == coverUri && other.uris == uris
        override fun hashCode() = id.hashCode() * 31 + uris.size
    }

    data class Progress(val total: Int = 0, val done: Int = 0, val running: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val _people = MutableStateFlow<List<Person>>(emptyList())
    val people: StateFlow<List<Person>> = _people.asStateFlow()

    private var job: Job? = null
    @Volatile private var pending: List<MediaFile>? = null
    private var detector: FaceDetector? = null
    private var model: Interpreter? = null

    /** Brings the face index in line with [media] (the full library). Safe to call often. */
    fun sync(context: Context, media: List<MediaFile>) {
        val appContext = context.applicationContext
        synchronized(this) {
            if (job?.isActive == true) {
                pending = media
                return
            }
            job = scope.launch {
                var next: List<MediaFile>? = media
                while (next != null && isActive) {
                    runPass(appContext, next)
                    next = pending
                    pending = null
                }
            }
        }
    }

    private suspend fun runPass(context: Context, media: List<MediaFile>) {
        val db = AppDatabase.getDatabase(context)
        val dao = db.faceDao()
        val hidden = db.hiddenDao().getHiddenUris().toHashSet()
        val images = media.filter { it.type == MediaType.IMAGE && it.size > 0 && !it.isScreenshot && !hidden.contains(it.uri.toString()) }
        val byUri = images.associateBy { it.uri.toString() }

        // Faces described by an older version of the face code can't be compared: start over.
        // Faces found by an older scan (other face code or detection settings) can't be mixed: start over.
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_SCAN_VERSION, 0) != SCAN_VERSION) {
            dao.clearAll()
            prefs.edit().putInt(KEY_SCAN_VERSION, SCAN_VERSION).apply()
        }
        val scans = dao.getScans().associateBy { it.uri }

        val stale = scans.keys.filter { !byUri.containsKey(it) }
        if (stale.isNotEmpty()) stale.chunked(500).forEach { dao.forget(it) }

        val todo = images.filter { f ->
            val s = scans[f.uri.toString()]
            s == null || s.dateAdded != f.dateAdded || s.size != f.size
        }
        // Show what is already known straight away, then refine as the scan goes on.
        if (_people.value.isEmpty() || stale.isNotEmpty()) publish(dao.getFaces(), images)
        if (todo.isEmpty()) {
            _progress.value = Progress(images.size, images.size, running = false)
            return
        }
        val interpreter = model ?: try {
            loadModel(context).also { model = it }
        } catch (e: Exception) {
            Log.e(TAG, "face model unavailable", e)
            return
        }

        _progress.value = Progress(todo.size, 0, running = true)
        val scanBatch = ArrayList<FaceScan>(BATCH)
        val faceBatch = ArrayList<FaceEntry>()
        todo.forEachIndexed { i, file ->
            if (!scope.isActive) return
            val uri = file.uri.toString()
            val faces = try {
                analyse(context, interpreter, file.uri, uri)
            } catch (e: Exception) {
                Log.w(TAG, "face scan failed", e)
                null
            }
            if (faces != null) {
                scanBatch.add(FaceScan(uri, file.dateAdded, file.size))
                faceBatch.addAll(faces)
            }
            if (scanBatch.size >= BATCH) {
                dao.saveScanned(scanBatch.toList(), faceBatch.toList())
                scanBatch.clear(); faceBatch.clear()
            }
            if ((i + 1) % REGROUP_EVERY == 0) publish(dao.getFaces(), images)
            _progress.value = Progress(todo.size, i + 1, running = true)
        }
        if (scanBatch.isNotEmpty()) dao.saveScanned(scanBatch, faceBatch)
        publish(dao.getFaces(), images)
        _progress.value = Progress(todo.size, todo.size, running = false)
    }

    private fun loadModel(context: Context): Interpreter {
        val fd = context.assets.openFd(MODEL_FILE)
        val buffer = FileInputStream(fd.fileDescriptor).channel
            .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        return Interpreter(buffer, Interpreter.Options().setNumThreads(2))
    }

    // ------------------------------------------------------------------ detection

    /** Faces worth grouping on one photo; null when the photo could not be read (retry later). */
    private fun analyse(context: Context, interpreter: Interpreter, uri: Uri, key: String): List<FaceEntry>? {
        // Fast path: the system thumbnail (capped around 512 px). Only when it shows a face too
        // small to group is the photo itself decoded bigger and scanned again.
        val thumb = BitmapLoader.loadSmall(context, uri, DETECT_SIZE) ?: return null
        val first = detect(interpreter, thumb, key) ?: return null
        val tooSmall = first.second.any { it.boundingBox.width() < MIN_GROUP_PX }
        if (!tooSmall || maxOf(thumb.width, thumb.height) >= DETECT_SIZE * 0.9f) return first.first
        val big = BitmapLoader.decodeUpright(context, uri, DETECT_SIZE) ?: return first.first
        return detect(interpreter, big, key)?.first ?: first.first
    }

    /** Detects faces on [bitmap] (recycled afterwards): the usable ones as entries, plus every face found. */
    private fun detect(interpreter: Interpreter, bitmap: Bitmap, key: String): Pair<List<FaceEntry>, List<Face>>? {
        try {
            val client = detector ?: FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .setMinFaceSize(0.05f)
                    .build()
            ).also { detector = it }
            val faces = Tasks.await(client.process(InputImage.fromBitmap(bitmap, 0)), 15, TimeUnit.SECONDS)
            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()
            if (Log.isLoggable(TAG, Log.DEBUG)) faces.forEach { f ->
                Log.d(TAG, "face ${key.substringAfterLast('/')} ${bitmap.width}x${bitmap.height} w=${f.boundingBox.width()} " +
                        "yaw=${f.headEulerAngleY.toInt()} pitch=${f.headEulerAngleX.toInt()} " +
                        "marks=${LANDMARKS.count { f.getLandmark(it) != null }}/5 usable=${isUsable(f)}")
            }
            val entries = faces.mapNotNull { face ->
                if (!isUsable(face)) return@mapNotNull null
                val code = embed(interpreter, bitmap, face) ?: return@mapNotNull null
                val box = face.boundingBox
                FaceEntry(
                    uri = key,
                    left = (box.left / w).coerceIn(0f, 1f),
                    top = (box.top / h).coerceIn(0f, 1f),
                    right = (box.right / w).coerceIn(0f, 1f),
                    bottom = (box.bottom / h).coerceIn(0f, 1f),
                    quality = box.width().toFloat(),
                    yaw = face.headEulerAngleY,
                    signature = code
                )
            }
            return entries to faces
        } finally {
            bitmap.recycle()
        }
    }

    private fun isUsable(face: Face): Boolean =
        face.boundingBox.width() >= MIN_FACE_PX &&
                abs(face.headEulerAngleY) <= MAX_YAW &&
                abs(face.headEulerAngleX) <= MAX_PITCH &&
                LANDMARKS.all { face.getLandmark(it) != null }

    // ------------------------------------------------------------------ face code

    /**
     * Warps the face onto the standard 112×112 layout the model was trained on (eyes, nose tip
     * and mouth corners at fixed points), then runs MobileFaceNet. Returns the 128-number code
     * (unit length) as little-endian float bytes.
     */
    private fun embed(interpreter: Interpreter, bitmap: Bitmap, face: Face): ByteArray? {
        val p = LANDMARKS.map { face.getLandmark(it)!!.position }
        // Order the pairs by x in the image: template point 0/3 are on the image's left side.
        val (eyeL, eyeR) = if (p[0].x <= p[1].x) p[0] to p[1] else p[1] to p[0]
        val (mouthL, mouthR) = if (p[3].x <= p[4].x) p[3] to p[4] else p[4] to p[3]
        val src = listOf(eyeL, eyeR, p[2], mouthL, mouthR)
        val m = similarity(src, TEMPLATE) ?: return null

        val patch = Bitmap.createBitmap(INPUT, INPUT, Bitmap.Config.ARGB_8888)
        Canvas(patch).apply {
            drawColor(Color.BLACK)
            drawBitmap(bitmap, m, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val px = IntArray(INPUT * INPUT)
        patch.getPixels(px, 0, INPUT, 0, 0, INPUT, INPUT)
        patch.recycle()

        val input = ByteBuffer.allocateDirect(INPUT * INPUT * 3 * 4).order(ByteOrder.nativeOrder())
        for (c in px) {
            input.putFloat((((c shr 16) and 0xFF) - 127.5f) / 128f)
            input.putFloat((((c shr 8) and 0xFF) - 127.5f) / 128f)
            input.putFloat(((c and 0xFF) - 127.5f) / 128f)
        }
        input.rewind()
        val output = Array(1) { FloatArray(EMBEDDING_SIZE) }
        interpreter.run(input, output)

        val out = ByteBuffer.allocate(EMBEDDING_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        output[0].forEach { out.putFloat(it) }
        return out.array()
    }

    /** Least-squares similarity transform (rotation, uniform scale, shift) mapping [src] onto [dst]. */
    private fun similarity(src: List<PointF>, dst: List<PointF>): Matrix? {
        val n = src.size
        val sx = src.sumOf { it.x.toDouble() } / n
        val sy = src.sumOf { it.y.toDouble() } / n
        val dx = dst.sumOf { it.x.toDouble() } / n
        val dy = dst.sumOf { it.y.toDouble() } / n
        var a = 0.0; var b = 0.0; var norm = 0.0
        for (i in 0 until n) {
            val x = src[i].x - sx; val y = src[i].y - sy
            val u = dst[i].x - dx; val v = dst[i].y - dy
            a += x * u + y * v
            b += x * v - y * u
            norm += x * x + y * y
        }
        if (norm < 1e-6) return null
        a /= norm; b /= norm
        val tx = dx - (a * sx - b * sy)
        val ty = dy - (b * sx + a * sy)
        return Matrix().apply {
            setValues(floatArrayOf(a.toFloat(), (-b).toFloat(), tx.toFloat(), b.toFloat(), a.toFloat(), ty.toFloat(), 0f, 0f, 1f))
        }
    }

    private fun decode(bytes: ByteArray): FloatArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(EMBEDDING_SIZE) { buf.getFloat() }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    // ------------------------------------------------------------------ grouping

    private class Cluster(first: Int, vec: FloatArray) {
        val members = mutableListOf(first)
        val sum = vec.copyOf()
        var centroid = vec.copyOf()
        fun add(i: Int, vec: FloatArray) {
            members.add(i)
            for (k in sum.indices) sum[k] += vec[k]
            centroid = unit(sum)
        }
        fun absorb(o: Cluster) {
            members.addAll(o.members)
            for (k in sum.indices) sum[k] += o.sum[k]
            centroid = unit(sum)
        }
        private fun unit(v: FloatArray): FloatArray {
            var n = 0f
            v.forEach { n += it * it }
            val inv = if (n > 0f) 1f / sqrt(n) else 0f
            return FloatArray(v.size) { v[it] * inv }
        }
    }

    private fun publish(faces: List<FaceEntry>, library: List<MediaFile>) {
        _people.value = group(faces, library)
    }

    private fun group(faces: List<FaceEntry>, library: List<MediaFile>): List<Person> {
        if (faces.isEmpty()) return emptyList()
        val order = library.withIndex().associate { it.value.uri.toString() to it.index } // newest first
        // Tiny faces give vague codes that look like everyone: leave them out of grouping.
        val known = faces.filter { order.containsKey(it.uri) && it.signature.size == EMBEDDING_BYTES && it.quality >= MIN_GROUP_PX }
            .sortedByDescending { frontalScore(it) }
        val vecs = known.map { decode(it.signature) }

        // Pass 1: best faces first. A face joins a person only when it closely matches one of that
        // person's own clearest faces (not just their average, which drifts towards "anyone").
        val clusters = mutableListOf<Cluster>()
        vecs.forEachIndexed { i, v ->
            var best: Cluster? = null
            var bestSim = -1f
            for (c in clusters) {
                if (dot(v, c.centroid) < JOIN_SIMILARITY) continue
                var s = -1f
                for (k in 0 until minOf(EXEMPLARS, c.members.size)) {
                    val e = dot(v, vecs[c.members[k]])
                    if (e > s) s = e
                }
                if (s > bestSim) { bestSim = s; best = c }
            }
            when {
                best != null && bestSim >= MATCH_SIMILARITY -> best.add(i, v)
                // A face turned well to the side may join someone it clearly matches, but never
                // starts a new person: side views alone make unreliable groups.
                abs(known[i].yaw) <= SEED_MAX_YAW -> clusters.add(Cluster(i, v))
            }
        }
        // Pass 2: merge people whose averages ended up alike.
        var merged = true
        while (merged) {
            merged = false
            outer@ for (x in clusters.indices) for (y in x + 1 until clusters.size) {
                if (dot(clusters[x].centroid, clusters[y].centroid) >= MERGE_SIMILARITY) {
                    clusters[x].absorb(clusters[y]); clusters.removeAt(y)
                    merged = true
                    break@outer
                }
            }
        }

        if (Log.isLoggable(TAG, Log.DEBUG)) logStats(vecs, clusters)

        return clusters.mapNotNull { c ->
            val photoUris = c.members.map { known[it].uri }.distinct()
            if (photoUris.size < MIN_PHOTOS) return@mapNotNull null
            val cover = known[c.members.first()] // members keep quality order
            Person(
                id = c.members.minOf { known[it].id },
                coverUri = Uri.parse(cover.uri),
                coverBox = floatArrayOf(cover.left, cover.top, cover.right, cover.bottom),
                uris = photoUris.sortedBy { order[it] }.map { Uri.parse(it) }
            )
        }.sortedByDescending { it.uris.size }.take(MAX_PEOPLE)
    }

    /** Bigger and more frontal faces first: they seed people and become covers. */
    private fun frontalScore(f: FaceEntry): Float = f.quality * (1f - abs(f.yaw) / 90f)

    /** Tuning aid (adb shell setprop log.tag.People DEBUG). */
    private fun logStats(vecs: List<FloatArray>, clusters: List<Cluster>) {
        val sample = vecs.take(300)
        val nearest = sample.indices.map { i ->
            sample.indices.filter { it != i }.maxOfOrNull { dot(sample[i], sample[it]) } ?: 0f
        }.sorted()
        if (nearest.isEmpty()) return
        val pct = listOf(10, 25, 50, 75, 90).joinToString { "p$it=${"%.2f".format(nearest[(nearest.size - 1) * it / 100])}" }
        val shown = clusters.count { c -> c.members.size >= MIN_PHOTOS }
        Log.d(TAG, "faces=${vecs.size} clusters=${clusters.size} (>=$MIN_PHOTOS: $shown) nearestSim: $pct")
    }

    private const val TAG = "People"
    private const val MODEL_FILE = "mobile_face_net.tflite"
    private const val INPUT = 112
    private const val EMBEDDING_SIZE = 128
    private const val EMBEDDING_BYTES = EMBEDDING_SIZE * 4
    private const val PREFS = "people_index"
    private const val KEY_SCAN_VERSION = "scan_version"
    /** Bump when detection or the face code changes, so every photo is scanned again. */
    private const val SCAN_VERSION = 4
    private const val DETECT_SIZE = 960
    private const val MIN_FACE_PX = 32
    private const val MAX_YAW = 55f
    private const val SEED_MAX_YAW = 35f
    private const val MAX_PITCH = 30f
    private const val BATCH = 20
    private const val REGROUP_EVERY = 150
    private const val MIN_PHOTOS = 2
    private const val MAX_PEOPLE = 150
    // Cosine similarity between MobileFaceNet codes: same person usually > 0.6.
    private const val JOIN_SIMILARITY = 0.50f   // close enough to the person's average…
    private const val MATCH_SIMILARITY = 0.70f  // …and clearly like one of their clearest faces
    private const val MERGE_SIMILARITY = 0.78f  // two people's averages: merge only when near-identical
    private const val EXEMPLARS = 24
    /** Faces narrower than this (px at [DETECT_SIZE]) are too vague to group. */
    private const val MIN_GROUP_PX = 72f

    private val LANDMARKS = listOf(
        FaceLandmark.LEFT_EYE, FaceLandmark.RIGHT_EYE, FaceLandmark.NOSE_BASE,
        FaceLandmark.MOUTH_LEFT, FaceLandmark.MOUTH_RIGHT
    )

    /** Standard 112×112 face layout (ArcFace): eyes, nose tip, mouth corners, image-left first. */
    private val TEMPLATE = listOf(
        PointF(38.2946f, 51.6963f), PointF(73.5318f, 51.5014f), PointF(56.0252f, 71.7366f),
        PointF(41.5493f, 92.3655f), PointF(70.7299f, 92.2041f)
    )
}
