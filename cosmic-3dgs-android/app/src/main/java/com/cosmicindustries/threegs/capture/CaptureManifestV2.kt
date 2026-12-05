package com.cosmicindustries.threegs.capture

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.cosmicindustries.threegs.data.ProjectEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/** What build 003 knows about a frame beyond build 002's fields. */
data class FrameExtras(
    val sharpness: Double,
    val rejected: Boolean,
    val pass: Pass,
    val pose: CameraPose?,
    val locked: Boolean,
    val step: String? = null,      // walk-through step id (build 004)
    val turnDeg: Float? = null,    // heading change since the last kept photo of this pass (build 005)
    val matchPrev: Float? = null,  // thumbnail match with that photo, -1..1 (build 005)
)

/** Result of writing one frame, so the screen can warn right away. */
data class FrameReport(
    val widthPx: Int,
    val heightPx: Int,
    val sizeMismatch: Boolean,     // not the same pixel size as frame 1
    val exposureDrift: Boolean,    // exposure or ISO moved more than 10% from frame 1
)

/**
 * Replaces build 002's appendCaptureManifest. Same file (capture-manifest.json in the
 * images folder) and the same fields, plus: sharpness, rejected, pass, elevation/heading,
 * lock state, exposure time, ISO, white balance, and the original EXIF orientation.
 *
 * It also resets the JPEG's EXIF orientation tag to "normal" (pixels untouched), so
 * every tool reads the frames in the camera sensor's own layout and they all share one
 * size. The original tag is kept in the manifest. Gallery apps will show the
 * photos sideways; that is expected.
 */
fun appendCaptureManifestV2(
    project: ProjectEntity,
    imagesDirectory: File,
    imageFile: File,
    frameNumber: Int,
    extras: FrameExtras,
): FrameReport {
    val manifestFile = File(imagesDirectory, MANIFEST_NAME)
    val root = if (manifestFile.isFile) JSONObject(manifestFile.readText()) else JSONObject()
    val frames = root.optJSONArray("frames") ?: JSONArray()

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(imageFile.absolutePath, bounds)

    val exif = ExifInterface(imageFile.absolutePath)
    val originalOrientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
    val exposureS = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, Double.NaN)
    val iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1)
    val whiteBalance = exif.getAttribute(ExifInterface.TAG_WHITE_BALANCE)
    val focalLength = exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)

    if (!extras.rejected && originalOrientation != ExifInterface.ORIENTATION_NORMAL) {
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        exif.saveAttributes()
    }

    // Compare with the first kept frame.
    var first: JSONObject? = null
    for (i in 0 until frames.length()) {
        val f = frames.optJSONObject(i) ?: continue
        if (!f.optBoolean("rejected", false)) { first = f; break }
    }
    val sizeMismatch = first != null && !extras.rejected &&
        (first.optInt("widthPx") != bounds.outWidth || first.optInt("heightPx") != bounds.outHeight)
    val firstExposure = first?.optDouble("exposureTimeS", Double.NaN) ?: Double.NaN
    val firstIso = first?.optInt("iso", -1) ?: -1
    val exposureDrift = !extras.rejected && extras.locked && first != null &&
        ((!firstExposure.isNaN() && !exposureS.isNaN() && abs(exposureS - firstExposure) > 0.10 * firstExposure) ||
            (firstIso > 0 && iso > 0 && abs(iso - firstIso) > 0.10 * firstIso))

    val frame = JSONObject()
        .put("index", frameNumber)
        .put("file", imageFile.name)
        .put("capturedAtEpochMs", System.currentTimeMillis())
        .put("widthPx", bounds.outWidth)
        .put("heightPx", bounds.outHeight)
        .put("cameraFacing", "back")
        .put("orientation", ExifInterface.ORIENTATION_NORMAL)
        .put("originalExifOrientation", originalOrientation)
        .put("sharpness", extras.sharpness)
        .put("rejected", extras.rejected)
        .put("pass", extras.pass.name)
        .put("step", extras.step ?: JSONObject.NULL)
        .put("locked", extras.locked)
        .put("sizeMismatch", sizeMismatch)
        .put("exposureDrift", exposureDrift)
    if (focalLength != null) frame.put("focalLength", focalLength)
    if (!exposureS.isNaN()) frame.put("exposureTimeS", exposureS)
    if (iso > 0) frame.put("iso", iso)
    if (whiteBalance != null) frame.put("whiteBalance", whiteBalance)
    extras.pose?.let {
        frame.put("elevationDeg", it.elevationDeg.toDouble())
        frame.put("headingDeg", it.headingDeg.toDouble())
    }
    extras.turnDeg?.let { frame.put("turnDeg", it.toDouble()) }
    extras.matchPrev?.let { frame.put("matchPrev", it.toDouble()) }
    frames.put(frame)

    // Vehicle type and the tape-measured scale distance travel with the photos.
    val meta = readProjectMeta(File(project.directoryPath))
    root.put("vehicleType", meta.vehicle.name)
    if (meta.scaleDistanceM != null) root.put("scaleReference", JSONObject()
        .put("distanceM", meta.scaleDistanceM)
        .put("note", "tape-measured distance between the two marks shown in the SCALE photos"))
    root.put("schemaVersion", 2)
        .put("appBuild", "005")
        .put("projectId", project.id)
        .put("projectName", project.name)
        .put("captureMode", "multi_view_photogrammetry")
        .put("orientationNormalized", true)
        .put("updatedAtEpochMs", System.currentTimeMillis())
        .put("locationDataStored", false)
        .put("deviceIdentifiersStored", false)
        .put("frames", frames)
    manifestFile.writeText(root.toString(2))

    return FrameReport(bounds.outWidth, bounds.outHeight, sizeMismatch, exposureDrift)
}

/** Moves a blurry frame out of the export set into images/rejected/. Returns its new location. */
fun moveToRejected(imagesDirectory: File, imageFile: File): File {
    val dir = File(imagesDirectory, REJECTED_DIR).apply { mkdirs() }
    val target = File(dir, imageFile.name)
    if (!imageFile.renameTo(target)) {
        imageFile.copyTo(target, overwrite = true)
        imageFile.delete()
    }
    return target
}

/**
 * Replaces build 002's export. Writes the COLMAP/SuGaR layout:
 *   images/frame_000001.jpg ...
 *   capture-manifest.json
 * Rejected (blurry) frames stay on the phone. Returns the number of photos written.
 */
/** What an export wrote: photos inside, bytes on the destination, and whether it read back whole. */
data class ExportResult(val photos: Int, val bytes: Long)

/**
 * Builds the capture ZIP in the app's cache first, reads it back to check every entry is there,
 * then copies it to [destination] opened in truncate mode ("wt"). Plain "w" doesn't truncate on
 * some providers, so overwriting an older, longer export left its tail behind and broke the zip.
 * Throws if anything is short, so a broken file is never reported as exported.
 */
fun exportCaptureZip(
    context: Context,
    destination: Uri,
    imagesDirectory: File,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): ExportResult {
    val photos = imagesDirectory.listFiles { f ->
        f.isFile && (f.extension.equals("jpg", true) || f.extension.equals("jpeg", true))
    }?.sortedBy { it.name } ?: emptyList()
    check(photos.isNotEmpty()) { "No photos to export." }
    val manifest = File(imagesDirectory, MANIFEST_NAME)
    val temp = File(context.cacheDir, "export-${System.currentTimeMillis()}.zip")
    try {
        FileOutputStream(temp).use { fileOut ->
            ZipOutputStream(BufferedOutputStream(fileOut, 1 shl 16)).use { zip ->
                photos.forEachIndexed { i, photo ->
                    zip.putNextEntry(ZipEntry("images/${photo.name}"))
                    photo.inputStream().use { it.copyTo(zip, 1 shl 16) }
                    zip.closeEntry()
                    onProgress(i + 1, photos.size)
                }
                if (manifest.isFile) {
                    zip.putNextEntry(ZipEntry(MANIFEST_NAME))
                    manifest.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.finish()
            }
            fileOut.fd.sync()
        }
        val expected = photos.size + if (manifest.isFile) 1 else 0
        val found = ZipFile(temp).use { it.size() }
        check(found == expected) { "Export check failed: $found of $expected files in the ZIP." }

        val pfd = context.contentResolver.openFileDescriptor(destination, "wt")
            ?: throw IllegalStateException("Unable to open destination for writing.")
        pfd.use { fd ->
            FileOutputStream(fd.fileDescriptor).use { out ->
                temp.inputStream().use { it.copyTo(out, 1 shl 16) }
                out.flush()
                runCatching { out.fd.sync() }
            }
        }
        val written = context.contentResolver.openFileDescriptor(destination, "r")?.use { it.statSize } ?: -1L
        check(written < 0 || written == temp.length()) {
            "Export check failed: wrote $written of ${temp.length()} bytes."
        }
        return ExportResult(photos.size, temp.length())
    } finally {
        temp.delete()
    }
}

const val MANIFEST_NAME = "capture-manifest.json"
const val REJECTED_DIR = "rejected"
