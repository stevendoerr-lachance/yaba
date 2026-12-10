package dev.steven.s3control.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.steven.s3control.ui.theme.S3

/*
 * Small parts that began on the Klang screen and are shared by the whole shell now (Bike, Garage, account, entry rows):
 * the quiet underlined action at a row's end, the sub title and the chevron. Choosing a sound lives in Tonwahl
 * (TonwahlBits.kt) since 1.2.
 */

// --- Small parts ----------------------------------------------------------------------------------

/**
 * A row's one action as underlined text, 48 dp to touch: "Ersetzen", "Wählen", "Abbrechen". Never competes with a
 * BigButton; a button for TalkBack, with [description] naming what it acts on when the text alone does not.
 */
@Composable
internal fun UnderlinedAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = S3.colors.fog,
    description: String? = null,
) {
    val c = S3.colors
    Box(
        modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(horizontal = S3.s),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = S3.type.label,
            color = if (enabled) color else c.rib,
            textDecoration = TextDecoration.Underline,
            maxLines = 1,
        )
    }
}

/** A heading inside a block ("Lautstärke pro Ton", "Töne im Bike"): the expanded cut, one step below SectionTitle. */
@Composable
internal fun SoundSubTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = S3.type.section.copy(fontSize = 17.sp, lineHeight = 22.sp),
        color = S3.colors.paint,
        modifier = modifier.semantics { heading() },
    )
}

/** A plain disclosure chevron; [turn] in degrees (0 = closed, 180 = open). */
@Composable
internal fun Chevron(turn: Float, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.graphicsLayer { rotationZ = turn }) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.28f, h * 0.40f)
            lineTo(w * 0.50f, h * 0.62f)
            lineTo(w * 0.72f, h * 0.40f)
        }
        drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
