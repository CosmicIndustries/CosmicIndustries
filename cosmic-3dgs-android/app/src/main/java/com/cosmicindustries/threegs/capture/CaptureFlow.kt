package com.cosmicindustries.threegs.capture

import androidx.camera.view.LifecycleCameraController
import com.cosmicindustries.threegs.data.ProjectEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.abs

/** What happened to one shot, for the status line. */
data class ShotOutcome(val frameNumber: Int, val kept: Boolean, val message: String, val gap: Boolean = false)

/**
 * One frame, start to finish: take the photo, score sharpness, move it aside if blurry,
 * log it in the manifest, and fill the coverage ring. Both the Capture button and the
 * timed shutter call this, so they behave the same.
 *
 * Replaces the body of build 002's capture-button lambda (the takePicture call plus
 * appendCaptureManifest in onImageSaved).
 */
suspend fun captureOneFrame(
    controller: LifecycleCameraController,
    mainExecutor: Executor,
    project: ProjectEntity,
    imagesDirectory: File,
    nextNumber: Int,
    pass: Pass,
    locked: Boolean,
    tracker: CoverageTracker,
    judge: BlurJudge,
    step: String? = null,
    overlap: OverlapCheck? = null,
): ShotOutcome {
    val pose = tracker.latestPose   // where the camera pointed when the shutter fired
    val file = File(imagesDirectory, "frame_" + nextNumber.toString().padStart(6, '0') + ".jpg")
    controller.takePictureTo(file, mainExecutor)

    return withContext(Dispatchers.IO) {
        val score = Sharpness.score(file)
        val blurry = judge.isBlurry(score)
        val stored = if (blurry) moveToRejected(imagesDirectory, file) else file
        // Build 005: how far the camera turned since the last kept photo of this pass, and
        // whether the two photos still look alike. Both go in the manifest.
        val turn = if (!blurry && pass.orbit && pose != null) {
            tracker.lastHeading[pass]?.let { CoverageTracker.turnBetween(it, pose.headingDeg) }
        } else null
        val match = if (!blurry && pass.orbit) runCatching { overlap?.measure(stored, pass) }.getOrNull() else null
        val report = appendCaptureManifestV2(
            project, imagesDirectory, stored, nextNumber,
            FrameExtras(sharpness = score, rejected = blurry, pass = pass, pose = pose, locked = locked, step = step,
                turnDeg = turn, matchPrev = match?.match),
        )
        val bigTurn = turn != null && abs(turn) > CoverageTracker.MAX_STEP_DEG
        val noMatch = match != null && match.match < OverlapCheck.MIN_MATCH
        val message = when {
            blurry -> "Frame $nextNumber looked blurry, set aside. Hold still and take it again."
            bigTurn -> "Frame $nextNumber is ${"%.0f".format(abs(turn!!))}° from the last photo: too far to join. " +
                "Step back to where the last photo was and walk that bit again, slower. The gap shows red on the ring."
            noMatch -> "Frame $nextNumber doesn't look like the last photo. If the view jumped, go back and shoot the bit in between."
            report.sizeMismatch -> "Frame $nextNumber came out a different size than frame 1. Hold the phone the same way."
            report.exposureDrift -> "Frame $nextNumber: exposure changed. Unlock and lock again."
            !locked -> "Saved frame $nextNumber. Settings aren't locked yet."
            else -> "Saved frame $nextNumber."
        }
        if (!blurry) withContext(Dispatchers.Main) { tracker.recordFrame(pass, pose, step) }
        ShotOutcome(nextNumber, kept = !blurry, message = message, gap = bigTurn || noMatch)
    }
}
