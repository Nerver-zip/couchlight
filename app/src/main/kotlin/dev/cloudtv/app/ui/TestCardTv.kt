package dev.cloudtv.app.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * What the drawn television shows. The bars are the status of the app: a grey line has nothing to
 * show, a coloured line is ready, and an open picture is shared.
 */
enum class TvMode { STANDBY, READY, STARTING, WAITING, CONNECTED, PLAYING, PAUSED }

/** Where one bar sits on the screen, from 0 at the top to 1 at the bottom, and how much colour it has. */
private data class BarPose(val top: Float, val bottom: Float, val colour: Float)

/**
 * The movement of one bar. A transition would replace these curves with a uniform spring whenever
 * the state changes quickly, and the picture always opens during such a change.
 */
private class Bar(private val index: Int, mode: TvMode) {
    private val start = pose(mode, index)
    val top = Animatable(start.top)
    val bottom = Animatable(start.bottom)
    val colour = Animatable(start.colour)

    /** The picture opens from the middle outwards, and closes towards it a little faster. */
    suspend fun moveTo(mode: TvMode) = coroutineScope {
        val distance = abs(index - MIDDLE)
        val closing = mode <= TvMode.READY
        val spec = if (closing) tween<Float>(300, (MIDDLE - distance) * 30, Settle) else tween(700, distance * 55, Settle)
        val target = pose(mode, index)
        launch { top.animateTo(target.top, spec) }
        launch { bottom.animateTo(target.bottom, spec) }
        launch { colour.animateTo(target.colour, tween(if (closing) 500 else 200)) }
    }
}

private val Settle = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
private const val BARS = 7
private const val MIDDLE = BARS / 2

/** Half the height of the line that a closed picture leaves. */
private const val LINE = 0.01f

/** On pause, the bars next to the middle one stay up and form a pause sign. */
private val PauseBars = setOf(MIDDLE - 1, MIDDLE + 1)

/** Uneven rhythms, so the bars never fall into step while a movie plays. */
private val Speeds = floatArrayOf(0.31f, 0.43f, 0.27f, 0.52f, 0.36f, 0.47f, 0.29f)
private val Offsets = floatArrayOf(0f, 0.35f, 0.62f, 0.15f, 0.8f, 0.5f, 0.92f)

/**
 * A television that opens from a standby line like an old tube, shows a test card while it waits,
 * and lets the bars rise and fall while a movie plays.
 */
@Composable
fun TestCardTv(mode: TvMode, modifier: Modifier = Modifier) {
    val bars = remember { List(BARS) { Bar(it, mode) } }
    LaunchedEffect(mode) { bars.forEach { launch { it.moveTo(mode) } } }
    val transition = updateTransition(mode, label = "tv")
    val level by transition.animateFloat({ tween(600, easing = Settle) }, label = "level") { if (it == TvMode.PLAYING) 1f else 0f }
    val sweep by transition.animateFloat({ tween(400) }, label = "sweep") { if (it == TvMode.STARTING || it == TvMode.WAITING) 1f else 0f }
    val moving = remember { ValueAnimator.areAnimatorsEnabled() }
    val running by remember { derivedStateOf { moving && (level > 0f || sweep > 0f) } }
    val seconds = seconds(running)
    val case = if (MaterialTheme.colorScheme.background.red < 0.5f) Color(0xFF39434B) else Color(0xFF14191D)

    Canvas(modifier.aspectRatio(16f / 10.4f)) {
        val body = Size(size.width, size.width * 0.6f)
        val edge = size.width * 0.017f
        val corner = size.width * 0.04f
        drawRoundRect(case, size = body, cornerRadius = CornerRadius(corner))
        val foot = Size(size.width * 0.3f, edge)
        drawRoundRect(
            case, Offset((size.width - foot.width) / 2, body.height + edge * 1.1f), foot, CornerRadius(foot.height / 2),
        )
        val origin = Offset(edge, edge)
        val screen = Size(body.width - 2 * edge, body.height - 2 * edge)
        val glass = Path().apply {
            addRoundRect(RoundRect(origin.x, origin.y, origin.x + screen.width, origin.y + screen.height, CornerRadius(corner - edge)))
        }
        clipPath(glass) {
            drawRect(Color(0xFF090B0D), origin, screen)
            bars.forEachIndexed { index, bar -> drawBar(index, bar, origin, screen, level, sweep, if (moving) seconds.value else 0f) }
        }
    }
}

private fun pose(mode: TvMode, index: Int): BarPose = when (mode) {
    TvMode.STANDBY -> BarPose(0.5f - LINE, 0.5f + LINE, 0f)
    TvMode.READY, TvMode.STARTING -> BarPose(0.5f - LINE, 0.5f + LINE, 1f)
    TvMode.WAITING, TvMode.CONNECTED -> BarPose(0f, 1f, 1f)
    TvMode.PLAYING -> BarPose(0.42f, 1f, 1f)
    TvMode.PAUSED -> if (index in PauseBars) BarPose(0.26f, 0.74f, 1f) else BarPose(0.5f, 0.5f, 1f)
}

private fun DrawScope.drawBar(index: Int, bar: Bar, origin: Offset, screen: Size, level: Float, sweep: Float, seconds: Float) {
    val width = screen.width / BARS
    val wave = sin(2 * PI * (seconds * Speeds[index] + Offsets[index])).toFloat()
    val top = bar.top.value - level * 0.3f * wave
    val height = (bar.bottom.value - top) * screen.height
    if (height <= 0f) return
    // A light passes over the bars while the phone looks for a television.
    val pass = ((seconds * 0.42f) % 1.4f) * BARS - 1f
    val near = (1f - abs(pass - index) / 1.6f).coerceIn(0f, 1f) * sweep
    val dimmed = lerp(Color(0xFF4A555D), TestCardBars[index], bar.colour.value)
    val settled = lerp(dimmed, Color.Black, 0.28f * sweep)
    drawRect(
        lerp(settled, TestCardBars[index], near),
        // The overlap hides hairlines between neighbours.
        topLeft = Offset(origin.x + index * width, origin.y + top * screen.height),
        size = Size(width + 0.6.dp.toPx(), height),
    )
}

/** Runs the clock only while something moves, so a still screen costs nothing. */
@Composable
private fun seconds(running: Boolean): State<Float> {
    val state = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var last = withInfiniteAnimationFrameMillis { it }
        while (true) {
            withInfiniteAnimationFrameMillis { now ->
                state.floatValue += (now - last) / 1000f
                last = now
            }
        }
    }
    return state
}
