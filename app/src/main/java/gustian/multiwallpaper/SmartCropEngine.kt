package gustian.multiwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import gustian.multiwallpaper.data.AppDatabase
import gustian.multiwallpaper.data.FocalPointEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Intelligent Smart Crop Engine.
 * Features:
 * 1. Database-backed focal point caching to avoid redundant recalculations.
 * 2. High-speed proxy face detection via Google ML Kit with Human Skin-Tone Validation (Anti-Skull/Anti-Mask).
 * 3. Multi-Angle Sweep (0°, 90°, 270°) for sideways poses and lying down photos.
 * 4. Smart visual saliency fallback for anime, illustrations, scenery, and non-face wallpapers.
 *    Analyzes luminance gradients and color saturation with a photography Rule-of-Thirds prior.
 */
object SmartCropEngine {

    @Volatile
    private var globalFaceDetector: FaceDetector? = null

    // Background concurrency cap + in-flight URI deduplication so the same image is never scanned
    // multiple times simultaneously while pages process quickly without single-file stalling.
    private val backgroundSemaphore = Semaphore(2)
    private val inFlightDetections = ConcurrentHashMap<String, CompletableDeferred<PointF>>()

    private fun getFaceDetector(): FaceDetector {
        return globalFaceDetector ?: synchronized(this) {
            globalFaceDetector ?: run {
                val options = FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                    .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                    .setMinFaceSize(0.06f)
                    .build()
                FaceDetection.getClient(options).also { globalFaceDetector = it }
            }
        }
    }

    fun release() {
        synchronized(this) {
            try {
                globalFaceDetector?.close()
            } catch (_: Exception) {}
            globalFaceDetector = null
        }
    }

    /**
     * Detects optimal focal point for wallpaper cropping.
     * Strategy:
     * 1. Query database cache.
     * 2. ML Kit Fast Face Detection (0° upright) with Human Skin-Tone Validation.
     * 3. Multi-Angle Sweep (90° / 270°) if upright detection found 0 faces.
     * 4. Visual Saliency & High-Frequency Contrast Detection (Anime, 2D art, scenery, vehicles).
     * 5. User manual focal point or default upper-center fallback.
     */
    suspend fun detectFocalPoint(
        bitmap: Bitmap,
        uriString: String,
        prefsName: String,
        context: Context,
        scope: CoroutineScope,
        isBackground: Boolean = false,
        forceRefresh: Boolean = false
    ): PointF {
        val db = AppDatabase.getDatabase(context)
        val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val useFavorites = prefs.getBoolean("use_favorites_only", false)

        if (!forceRefresh) {
            // 1. Check permanent focal_points table first, then fallback to scanned_images / favorites across both targets
            val cached = withContext(Dispatchers.IO) {
                val permanent = db.focalPointDao().getFocalPoint(uriString)
                if (permanent?.focalX != null && permanent.focalY != null) {
                    permanent
                } else {
                    val primary = if (useFavorites) db.favoriteDao().getFocalPoint(uriString, targetName)
                    else db.scannedImageDao().getFocalPoint(uriString, targetName)

                    val found = if (primary?.focalX != null && primary.focalY != null) {
                        primary
                    } else {
                        val secondary = if (useFavorites) db.scannedImageDao().getFocalPoint(uriString, targetName)
                        else db.favoriteDao().getFocalPoint(uriString, targetName)
                        if (secondary?.focalX != null && secondary.focalY != null) {
                            secondary
                        } else {
                            db.scannedImageDao().getFocalPointAnyTarget(uriString, targetName)
                                ?.takeIf { it.focalX != null && it.focalY != null }
                                ?: db.favoriteDao().getFocalPointAnyTarget(uriString, targetName)
                                    ?.takeIf { it.focalX != null && it.focalY != null }
                        }
                    }
                    if (found?.focalX != null && found.focalY != null) {
                        // Backfill permanent focal_points table + both targets asynchronously
                        saveFocalPointToDb(db, scope, uriString, PointF(found.focalX, found.focalY))
                    }
                    found
                }
            }
            if (cached?.focalX != null && cached.focalY != null) {
                return PointF(cached.focalX, cached.focalY)
            }
        }

        val cacheKey = "$targetName|$uriString"
        inFlightDetections[cacheKey]?.takeIf { !it.isCompleted }?.let { existing ->
            try {
                return existing.await()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                if (!coroutineContext.isActive) throw ce
            }
        }

        val manX = prefs.getFloat("manual_focal_x", 0.5f)
        val manY = prefs.getFloat("manual_focal_y", 0.4f)
        val manualFallback = PointF(manX, manY)

        val ownDeferred = CompletableDeferred<PointF>()
        val raced = inFlightDetections.putIfAbsent(cacheKey, ownDeferred)
        if (raced != null && !raced.isCompleted) {
            try {
                return raced.await()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                if (!coroutineContext.isActive) throw ce
            }
        }

        val runInference: suspend () -> PointF = {
            withContext(Dispatchers.Default) {
                if (!forceRefresh) {
                    // Re-check cache after acquiring permit in case another job just persisted it
                    val rechecked = withContext(Dispatchers.IO) {
                        val perm = db.focalPointDao().getFocalPoint(uriString)
                        if (perm?.focalX != null && perm.focalY != null) perm
                        else {
                            val p = if (useFavorites) db.favoriteDao().getFocalPointAnyTarget(uriString, targetName)
                            else db.scannedImageDao().getFocalPointAnyTarget(uriString, targetName)
                            if (p?.focalX != null && p.focalY != null) p else null
                        }
                    }
                    if (rechecked?.focalX != null && rechecked.focalY != null) {
                        return@withContext PointF(rechecked.focalX, rechecked.focalY)
                    }
                }

                // Downscale proxy to 400px so mid-shot and full-body faces retain detail without slowing sweeps
                val targetSize = 400
                val scale = (targetSize.toFloat() / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1f)

                val scaledBitmap: Bitmap? = if (scale < 1f) {
                    try {
                        Bitmap.createScaledBitmap(
                            bitmap,
                            (bitmap.width * scale).toInt().coerceAtLeast(1),
                            (bitmap.height * scale).toInt().coerceAtLeast(1),
                            true
                        )
                    } catch (e: Exception) {
                        null
                    }
                } else {
                    null
                }

                val proxyBitmap = scaledBitmap ?: bitmap
                val dWidth = proxyBitmap.width
                val dHeight = proxyBitmap.height
                val detector = getFaceDetector()

                try {
                    var detectedFacePoint: PointF? = null

                    // --- STEP 1: Standard 0° Upright Detection ---
                    val faces0 = detectFacesAtRotation(detector, proxyBitmap, 0, 1800L)
                    if (faces0.isNotEmpty()) {
                        val bestFace = selectBestHumanFace(faces0, proxyBitmap)
                        detectedFacePoint = PointF(
                            (bestFace.boundingBox.centerX() / dWidth.toFloat()).coerceIn(0.1f, 0.9f),
                            (bestFace.boundingBox.centerY() / dHeight.toFloat()).coerceIn(0.1f, 0.9f)
                        )
                        WallpaperLog.d("MultiWallpaper", "Face detected at 0°: $detectedFacePoint")
                    }

                    // --- STEP 2: Multi-Angle Sweep (90° & 270°) for sideways/lying down poses ---
                    if (detectedFacePoint == null) {
                        yield()
                        val faces90 = detectFacesAtRotation(detector, proxyBitmap, 90, 900L)
                        if (faces90.isNotEmpty()) {
                            val bestFace = selectBestHumanFace(faces90, proxyBitmap)
                            // In 90° CW rotation: rotated width is dHeight, rotated height is dWidth
                            val nxRot = bestFace.boundingBox.centerX() / dHeight.toFloat()
                            val nyRot = bestFace.boundingBox.centerY() / dWidth.toFloat()
                            // Inverse rotate to original 0° space: nx_orig = ny_rot, ny_orig = 1.0 - nx_rot
                            val origX = nyRot.coerceIn(0.1f, 0.9f)
                            val origY = (1.0f - nxRot).coerceIn(0.1f, 0.9f)
                            detectedFacePoint = PointF(origX, origY)
                            WallpaperLog.d("MultiWallpaper", "Face detected at 90° tilt: $detectedFacePoint")
                        }
                    }

                    if (detectedFacePoint == null) {
                        yield()
                        val faces270 = detectFacesAtRotation(detector, proxyBitmap, 270, 900L)
                        if (faces270.isNotEmpty()) {
                            val bestFace = selectBestHumanFace(faces270, proxyBitmap)
                            // In 270° CW rotation: rotated width is dHeight, rotated height is dWidth
                            val nxRot = bestFace.boundingBox.centerX() / dHeight.toFloat()
                            val nyRot = bestFace.boundingBox.centerY() / dWidth.toFloat()
                            // Inverse rotate to original 0° space: nx_orig = 1.0 - ny_rot, ny_orig = nx_rot
                            val origX = (1.0f - nyRot).coerceIn(0.1f, 0.9f)
                            val origY = nxRot.coerceIn(0.1f, 0.9f)
                            detectedFacePoint = PointF(origX, origY)
                            WallpaperLog.d("MultiWallpaper", "Face detected at 270° tilt: $detectedFacePoint")
                        }
                    }

                    if (detectedFacePoint != null) {
                        saveFocalPointToDb(db, scope, uriString, detectedFacePoint, overwriteManual = forceRefresh)
                        return@withContext detectedFacePoint
                    }

                    // --- STEP 3: Smart Visual Saliency Fallback (Anime, 2D art, scenery, vehicles) ---
                    yield()
                    val saliencyFocal = computeSaliencyFocalPoint(proxyBitmap, manualFallback)
                    WallpaperLog.d("MultiWallpaper", "No human face found. Applied Smart Saliency: $saliencyFocal for $uriString")
                    saveFocalPointToDb(db, scope, uriString, saliencyFocal, overwriteManual = forceRefresh)
                    return@withContext saliencyFocal

                } catch (e: Exception) {
                    WallpaperLog.e("MultiWallpaper", "Error during smart crop detection: ${e.message}")
                    return@withContext manualFallback
                } finally {
                    try {
                        scaledBitmap?.recycle()
                    } catch (_: Exception) {}
                }
            }
        }

        return try {
            val detected = if (isBackground) {
                backgroundSemaphore.withPermit { runInference() }
            } else {
                runInference()
            }
            ownDeferred.complete(detected)
            detected
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) {
                ownDeferred.cancel(t)
            } else {
                ownDeferred.completeExceptionally(t)
            }
            throw t
        } finally {
            inFlightDetections.remove(cacheKey, ownDeferred)
        }
    }

    private suspend fun detectFacesAtRotation(
        detector: FaceDetector,
        bitmap: Bitmap,
        rotationDegrees: Int,
        timeoutMs: Long
    ): List<Face> {
        val input = InputImage.fromBitmap(bitmap, rotationDegrees)
        val task = detector.process(input)
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                task.addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
            }
        } ?: emptyList()
    }

    /**
     * Intelligently selects the best HUMAN face among candidates.
     * Prevents false positives where skulls, monsters, skeleton t-shirt prints, or logos
     * are mistakenly picked over the real person.
     */
    private fun selectBestHumanFace(faces: List<Face>, proxyBitmap: Bitmap): Face {
        if (faces.size == 1) return faces[0]

        return faces.maxByOrNull { face ->
            val box = face.boundingBox
            val area = (box.width().coerceAtLeast(1) * box.height().coerceAtLeast(1)).toFloat()

            // 1. Skin-tone score: Check proportion of warm human skin color inside bounding box
            val skinRatio = calculateSkinToneRatio(proxyBitmap, box)

            // 2. Vertical position prior: Humans in portraits are almost always in the upper 60%
            val normY = (box.centerY().toFloat() / proxyBitmap.height.toFloat()).coerceIn(0f, 1f)
            val verticalPrior = if (normY <= 0.60f) 1.0f else (1.0f - (normY - 0.60f) * 1.5f).coerceAtLeast(0.2f)

            // Heavy penalty if completely devoid of skin tone (monochrome skull or skeleton graphic)
            val skinWeight = if (skinRatio < 0.10f) 0.15f else (1.0f + skinRatio * 2.5f)

            area * skinWeight * verticalPrior
        } ?: faces[0]
    }

    /**
     * Samples an 8x8 grid within the inner 60% of the face bounding box to estimate human skin-tone presence.
     * Real humans (all ethnicities) exhibit warm hues (0°–50° HSV, saturation S > 0.14).
     * Skulls, skeletons, and monochrome drawings have low saturation (S < 0.10) or pure black/gray/white.
     */
    private fun calculateSkinToneRatio(bitmap: Bitmap, box: Rect): Float {
        val bWidth = bitmap.width
        val bHeight = bitmap.height

        val left = (box.left + box.width() * 0.2f).toInt().coerceIn(0, bWidth - 1)
        val right = (box.right - box.width() * 0.2f).toInt().coerceIn(0, bWidth - 1)
        val top = (box.top + box.height() * 0.2f).toInt().coerceIn(0, bHeight - 1)
        val bottom = (box.bottom - box.height() * 0.2f).toInt().coerceIn(0, bHeight - 1)

        if (left >= right || top >= bottom) return 0.5f

        var skinPixelCount = 0
        var totalSampled = 0
        val stepX = maxOf(1, (right - left) / 7)
        val stepY = maxOf(1, (bottom - top) / 7)
        val hsv = FloatArray(3)

        for (y in top..bottom step stepY) {
            for (x in left..right step stepX) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF

                Color.RGBToHSV(r, g, b, hsv)
                val hue = hsv[0]
                val sat = hsv[1]
                val value = hsv[2]

                val isWarmHue = (hue in 0f..50f || hue in 350f..360f)
                val hasColorSaturation = (sat in 0.14f..0.85f)
                val hasSufficientLuminance = (value in 0.22f..0.98f)
                val isRgbSkin = (r > g && g >= b && (r - g) >= 8)

                if (isWarmHue && hasColorSaturation && hasSufficientLuminance && isRgbSkin) {
                    skinPixelCount++
                }
                totalSampled++
            }
        }

        return if (totalSampled > 0) skinPixelCount.toFloat() / totalSampled.toFloat() else 0.5f
    }

    /**
     * Checks database cache without running ML Kit or saliency.
     * Useful for instant zero-lag rendering when waking up.
     */
    suspend fun getCachedFocalPoint(
        uriString: String,
        prefsName: String,
        context: Context
    ): PointF? = withContext(Dispatchers.IO) {
        val db = AppDatabase.getDatabase(context)
        val fromPermanent = db.focalPointDao().getFocalPoint(uriString)
        if (fromPermanent?.focalX != null && fromPermanent.focalY != null) {
            return@withContext PointF(fromPermanent.focalX, fromPermanent.focalY)
        }
        val targetName = if (prefsName.contains("lock")) "LOCK" else "HOME"
        val fromScanned = db.scannedImageDao().getFocalPointAnyTarget(uriString, targetName)
        if (fromScanned?.focalX != null && fromScanned.focalY != null) {
            return@withContext PointF(fromScanned.focalX, fromScanned.focalY)
        }
        val fromFav = db.favoriteDao().getFocalPointAnyTarget(uriString, targetName)
        if (fromFav?.focalX != null && fromFav.focalY != null) {
            return@withContext PointF(fromFav.focalX, fromFav.focalY)
        }
        null
    }

    /**
     * On-demand Smart Crop detection from a URI (e.g. triggered from Gallery / ImageDetailDialog).
     * Decodes a lightweight 480px proxy bitmap, detects focal point, and persists to both tables.
     */
    suspend fun detectFocalPointFromUri(
        uriString: String,
        targetName: String,
        context: Context,
        scope: CoroutineScope,
        forceRefresh: Boolean = false,
        isBackground: Boolean = false
    ): PointF? = withContext(Dispatchers.IO) {
        val prefsName = if (targetName == "LOCK") "multi_wallpaper_prefs_lock" else "multi_wallpaper_prefs"
        if (!forceRefresh) {
            getCachedFocalPoint(uriString, prefsName, context)?.let { return@withContext it }
        }

        val proxy = decodeProxyBitmap(context, Uri.parse(uriString), 480) ?: return@withContext null
        try {
            detectFocalPoint(
                bitmap = proxy,
                uriString = uriString,
                prefsName = prefsName,
                context = context,
                scope = scope,
                isBackground = isBackground,
                forceRefresh = forceRefresh
            )
        } finally {
            try {
                if (!proxy.isRecycled) proxy.recycle()
            } catch (_: Exception) {}
        }
    }

    /**
     * Persists a user-adjusted custom focal point for a specific image across both tables and both targets (HOME & LOCK).
     */
    suspend fun saveManualFocalPoint(
        uriString: String,
        x: Float,
        y: Float,
        context: Context
    ) = withContext(Dispatchers.IO) {
        val db = AppDatabase.getDatabase(context)
        val cx = x.coerceIn(0.05f, 0.95f)
        val cy = y.coerceIn(0.05f, 0.95f)
        try {
            db.focalPointDao().upsertFocalPoint(
                FocalPointEntity(uriString = uriString, focalX = cx, focalY = cy, isManual = true)
            )
        } catch (_: Exception) {}
        try { db.scannedImageDao().updateFocalPointAllTargets(uriString, cx, cy) } catch (_: Exception) {}
        try { db.favoriteDao().updateFocalPointAllTargets(uriString, cx, cy) } catch (_: Exception) {}
    }

    private fun decodeProxyBitmap(context: Context, uri: Uri, targetMaxDim: Int): Bitmap? {
        return try {
            val cr = context.contentResolver
            val orientation = cr.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while ((bounds.outWidth / sampleSize) > targetMaxDim * 2 ||
                (bounds.outHeight / sampleSize) > targetMaxDim * 2
            ) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null

            val matrix = Matrix()
            var needsTransform = false
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> { matrix.postRotate(90f); needsTransform = true }
                ExifInterface.ORIENTATION_ROTATE_180 -> { matrix.postRotate(180f); needsTransform = true }
                ExifInterface.ORIENTATION_ROTATE_270 -> { matrix.postRotate(270f); needsTransform = true }
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> { matrix.postScale(-1f, 1f); needsTransform = true }
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> { matrix.postScale(1f, -1f); needsTransform = true }
            }

            val maxSide = maxOf(decoded.width, decoded.height)
            if (maxSide > targetMaxDim) {
                val scale = targetMaxDim.toFloat() / maxSide.toFloat()
                matrix.postScale(scale, scale)
                needsTransform = true
            }

            if (needsTransform) {
                val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                if (transformed != decoded) decoded.recycle()
                transformed
            } else {
                decoded
            }
        } catch (e: Exception) {
            WallpaperLog.e("MultiWallpaper", "Proxy decode failed for $uri: ${e.message}")
            null
        }
    }

    private fun saveFocalPointToDb(
        db: AppDatabase,
        scope: CoroutineScope,
        uriString: String,
        focal: PointF,
        overwriteManual: Boolean = false
    ) {
        scope.launch(Dispatchers.IO) {
            var effectiveX = focal.x
            var effectiveY = focal.y
            try {
                val existing = db.focalPointDao().getFocalPointEntity(uriString)
                if (!overwriteManual && existing?.isManual == true) {
                    effectiveX = existing.focalX
                    effectiveY = existing.focalY
                } else {
                    val entity = FocalPointEntity(
                        uriString = uriString,
                        focalX = focal.x,
                        focalY = focal.y,
                        isManual = false
                    )
                    if (overwriteManual) {
                        db.focalPointDao().upsertFocalPoint(entity)
                    } else {
                        db.focalPointDao().insertIfAbsent(entity)
                    }
                }
            } catch (_: Exception) {}
            if (overwriteManual) {
                try {
                    db.scannedImageDao().updateFocalPointAllTargets(uriString, effectiveX, effectiveY)
                } catch (_: Exception) {}
                try {
                    db.favoriteDao().updateFocalPointAllTargets(uriString, effectiveX, effectiveY)
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Fast visual saliency & high-contrast centroid detector with photography Rule-of-Thirds weighting.
     * Ideal for anime characters, illustrations, vehicles, and aesthetic wallpapers with no detected human faces.
     */
    fun computeSaliencyFocalPoint(sourceBitmap: Bitmap, defaultFallback: PointF): PointF {
        val gridW = 64
        val gridH = 64
        val small = try {
            Bitmap.createScaledBitmap(sourceBitmap, gridW, gridH, false)
        } catch (e: Exception) {
            return defaultFallback
        }

        try {
            val pixels = IntArray(gridW * gridH)
            small.getPixels(pixels, 0, gridW, 0, 0, gridW, gridH)

            // Calculate luminance for each grid cell: Y = 0.299 R + 0.587 G + 0.114 B
            val lum = FloatArray(gridW * gridH)
            val sat = FloatArray(gridW * gridH)
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                lum[i] = 0.299f * r + 0.587f * g + 0.114f * b
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                sat[i] = (maxC - minC).toFloat()
            }

            var sumWeight = 0f
            var sumX = 0f
            var sumY = 0f
            var maxEnergy = 0f

            // Sobel-like gradient energy + color saturation + Rule-of-Thirds prior
            for (y in 1 until gridH - 1) {
                val ny = y.toFloat() / gridH.toFloat()
                // Upper-center photography prior (center ~0.5x, sweet spot ~0.38y)
                val dy = ny - 0.38f
                val yPrior = exp(-(dy * dy) / (2f * 0.30f * 0.30f))

                for (x in 1 until gridW - 1) {
                    val nx = x.toFloat() / gridW.toFloat()
                    val dx = nx - 0.50f
                    val xPrior = exp(-(dx * dx) / (2f * 0.35f * 0.35f))
                    val spatialPrior = xPrior * yPrior

                    val idx = y * gridW + x
                    val gradX = abs(lum[idx + 1] - lum[idx - 1])
                    val gradY = abs(lum[idx + gridW] - lum[idx - gridW])
                    val edgeEnergy = gradX + gradY
                    val saturationEnergy = sat[idx] * 0.4f

                    val cellEnergy = (edgeEnergy + saturationEnergy) * spatialPrior
                    if (cellEnergy > maxEnergy) {
                        maxEnergy = cellEnergy
                    }

                    sumWeight += cellEnergy
                    sumX += nx * cellEnergy
                    sumY += ny * cellEnergy
                }
            }

            if (sumWeight <= 1.0f || maxEnergy < 5.0f) {
                return defaultFallback
            }

            val finalX = (sumX / sumWeight).coerceIn(0.20f, 0.80f)
            val finalY = (sumY / sumWeight).coerceIn(0.20f, 0.65f)
            return PointF(finalX, finalY)
        } finally {
            try { small.recycle() } catch (_: Exception) {}
        }
    }
}
