package dev.cloudtv.app.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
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

/** What the drawn television shows. The bars are the status of the app. */
enum class TvMode { STANDBY, STARTING, WAITING, CONNECTED, PLAYING, PAUSED }

/** Where one bar sits on the screen, from 0 at the top to 1 at the bottom. */
private class Bar(val top: State<Float>, val bottom: State<Float>, val colour: State<Float>)

private val Settle = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
private const val BARS = 7
private const val MIDDLE = BARS / 2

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
    val transition = updateTransition(mode, label = "tv")
    val bars = List(BARS) { bar(transition, it) }
    val level by transition.animateFloat({ tween(600, easing = Settle) }, label = "level") { if (it == TvMode.PLAYING) 1f else 0f }
    val sweep by transition.animateFloat({ tween(400) }, label = "sweep") { if (it == TvMode.STARTING || it == TvMode.WAITING) 1f else 0f }
    val moving = remember { ValueAnimator.areAnimatorsEnabled() }
    val seconds = seconds(running = moving && (level > 0f || sweep > 0f))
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

@Composable
private fun bar(transition: Transition<TvMode>, index: Int): Bar {
    // The picture opens from the middle outwards and closes faster than it opens.
    val distance = abs(index - MIDDLE)
    @Composable
    fun value(label: String, target: (TvMode) -> Float) = transition.animateFloat(
        transitionSpec = {
            if (targetState == TvMode.STANDBY) tween(260, (MIDDLE - distance) * 18, Settle) else tween(620, distance * 42, Settle)
        },
        label = label,
    ) { target(it) }
    val line = 0.008f
    return Bar(
        top = value("top") {
            when (it) {
                TvMode.STANDBY, TvMode.STARTING -> 0.5f - line
                TvMode.WAITING, TvMode.CONNECTED -> 0f
                TvMode.PLAYING -> 0.42f
                TvMode.PAUSED -> if (index in PauseBars) 0.26f else 0.5f
            }
        },
        bottom = value("bottom") {
            when (it) {
                TvMode.STANDBY, TvMode.STARTING -> 0.5f + line
                TvMode.WAITING, TvMode.CONNECTED, TvMode.PLAYING -> 1f
                TvMode.PAUSED -> if (index in PauseBars) 0.74f else 0.5f
            }
        },
        colour = value("colour") { if (it == TvMode.STANDBY) 0f else 1f },
    )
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
        var last = withFrameMillis { it }
        while (true) {
            withFrameMillis { now ->
                state.floatValue += (now - last) / 1000f
                last = now
            }
        }
    }
    return state
}
