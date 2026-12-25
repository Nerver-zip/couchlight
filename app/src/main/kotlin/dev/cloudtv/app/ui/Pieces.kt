package dev.cloudtv.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.concurrent.CancellationException

/** Rows that belong together share one outline: round at the ends and tight in between. */
fun groupShape(index: Int, count: Int): Shape {
    val outer = 24.dp
    val inner = 6.dp
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return RoundedCornerShape(top, top, bottom, bottom)
}

/** One line of a group: icon, title, detail and an optional control at the end. */
@Composable
fun GroupRow(
    @DrawableRes icon: Int,
    title: String,
    detail: String?,
    shape: Shape,
    modifier: Modifier = Modifier,
    detailColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    detailOnOneLine: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val content = @Composable {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurface)
            // A row that can be tapped is read as one already. Without this, a screen reader puts [trailing] between the two.
            val words = if (onClick == null) Modifier.semantics(mergeDescendants = true) {} else Modifier
            Column(words.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (detail != null) Text(
                    detail, style = MaterialTheme.typography.bodyMedium, color = detailColor,
                    maxLines = if (detailOnOneLine) 1 else Int.MAX_VALUE,
                    overflow = if (detailOnOneLine) TextOverflow.MiddleEllipsis else TextOverflow.Clip,
                )
            }
            trailing()
        }
    }
    val color = MaterialTheme.colorScheme.surfaceContainer
    if (onClick == null) Surface(modifier, shape, color, content = content)
    else Surface(onClick, modifier, shape = shape, color = color, content = content)
}

/** The text of [id] with [name] set apart, wherever the language puts it. */
@Composable
fun named(id: Int, name: String): AnnotatedString {
    val text = stringResource(id, name)
    val start = text.indexOf(name)
    val style = SpanStyle(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
    return buildAnnotatedString {
        append(text)
        if (start >= 0) addStyle(style, start, start + name.length)
    }
}

/** Lets a screen follow the back gesture and settles it again when the gesture is given up. */
@Composable
fun BackScreen(onBack: () -> Unit, content: @Composable () -> Unit) {
    val progress = remember { Animatable(0f) }
    PredictiveBackHandler { events ->
        try {
            events.collect { progress.snapTo(it.progress) }
            onBack()
            // The screen may stay and show the level above.
            progress.animateTo(0f)
        } catch (e: CancellationException) {
            progress.animateTo(0f)
            throw e
        }
    }
    Box(
        Modifier.fillMaxSize().graphicsLayer {
            val scale = 1f - 0.08f * progress.value
            scaleX = scale
            scaleY = scale
            transformOrigin = TransformOrigin(0.9f, 0.5f)
            clip = progress.value > 0f
            shape = RoundedCornerShape((32 * progress.value).dp)
        },
    ) { content() }
}
