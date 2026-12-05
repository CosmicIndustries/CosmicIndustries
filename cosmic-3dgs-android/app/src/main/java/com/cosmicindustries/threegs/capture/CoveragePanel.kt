package com.cosmicindustries.threegs.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlin.math.abs
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * Pass picker plus a 36-sector ring for the selected pass. Filled sectors = headings
 * already photographed; red sectors = gaps between photos that were too far apart to join,
 * still to fill. A pass isn't done until the ring closes with no red. Put it beside the
 * preview in the landscape layout.
 */
@Composable
fun CoveragePanel(
    tracker: CoverageTracker,
    selected: Pass,
    onSelect: (Pass) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filledColor = MaterialTheme.colorScheme.primary
    val emptyColor = MaterialTheme.colorScheme.outlineVariant
    val gapColor = MaterialTheme.colorScheme.error
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Two rows of two so the chips fit the narrow landscape side panel.
        Pass.orbits.chunked(2).forEach { rowPasses ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowPasses.forEach { pass ->
                    FilterChip(
                        selected = pass == selected,
                        onClick = { onSelect(pass) },
                        label = {
                            val g = tracker.gapCount(pass)
                            Text("${pass.label} ${tracker.count(pass)}/${CoverageTracker.SECTORS}" + if (g > 0) " · $g gap" else "")
                        },
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val sectors = tracker.filled[selected] ?: emptySet()
            val gapSectors = tracker.gaps[selected] ?: emptySet()
            Canvas(modifier = Modifier.size(88.dp)) {
                val stroke = 14.dp.toPx()
                val inset = stroke / 2
                val sweep = 360f / CoverageTracker.SECTORS
                for (i in 0 until CoverageTracker.SECTORS) {
                    // Heading 0 (where the run started facing) at the top, clockwise.
                    drawArc(
                        color = when (i) {
                            in sectors -> filledColor
                            in gapSectors -> gapColor
                            else -> emptyColor
                        },
                        startAngle = -90f + i * sweep + 1f,
                        sweepAngle = sweep - 2f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = Size(size.width - stroke, size.height - stroke),
                        style = Stroke(width = stroke),
                    )
                }
            }
            val pose = tracker.latestPose
            Text(
                text = if (!tracker.hasSensor) "No motion sensor: coverage off."
                else if (pose == null) "Waiting for motion sensor..."
                else "Aim ${"%.0f".format(pose.elevationDeg)}° · heading ${"%.0f".format(pose.headingDeg)}°",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * Live "slow down" warning for walk-arounds (build 005): shows once the camera has turned more
 * than [CoverageTracker.WARN_TURN_DEG] since the last kept photo of [pass], and buzzes once each
 * time it appears while timed capture runs. Its own composable so the sensor-rate updates
 * only redraw this line.
 */
@Composable
fun TurnWarning(tracker: CoverageTracker, pass: Pass, timedRunning: Boolean, modifier: Modifier = Modifier) {
    val turn = tracker.turnSinceLast(pass)
    val tooFar = turn != null && abs(turn) > CoverageTracker.WARN_TURN_DEG
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(tooFar, timedRunning) {
        if (tooFar && timedRunning) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    if (tooFar) {
        val over = abs(turn!!) > CoverageTracker.MAX_STEP_DEG
        Text(
            text = if (over) "Gap: ${"%.0f".format(abs(turn))}° since the last photo. Step back and walk that bit again, slower."
            else "Slow down: ${"%.0f".format(abs(turn))}° since the last photo. Wait for the next shot.",
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.titleSmall,
            modifier = modifier,
        )
    }
}
