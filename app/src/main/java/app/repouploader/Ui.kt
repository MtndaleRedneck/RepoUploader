package app.repouploader

import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 24x24 stroke icons. */
enum class Glyph(val d: String) {
    UP("M12 19V6M6 11l6-6 6 6M5 21h14"),
    GEAR("M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6zM19.4 15a1.7 1.7 0 0 0 .3 1.9l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.9-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.9.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.9 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.9l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.9.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.9-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.9V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z"),
    BACK("M19 12H5M11 5l-7 7 7 7"),
    CHEVRON("M9 6l6 6-6 6"),
    DOWN("M6 9l6 6 6-6"),
    FILE("M14 3H6v18h12V7zM14 3v4h4M9 13h6M9 17h6"),
    REPO("M5 19V4a1 1 0 0 1 1-1h13v14H7a2 2 0 0 0-2 2 2 2 0 0 0 2 2h12v-4"),
    FOLDER("M3 6h6l2 2h10v11H3z"),
    CHECK("M5 12l5 5 9-10"),
    CLOSE("M6 6l12 12M18 6L6 18"),
    LOCK("M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3"),
    GLOBE("M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM3 12h18M12 3c2.5 2.5 3.8 5.6 3.8 9s-1.3 6.5-3.8 9c-2.5-2.5-3.8-5.6-3.8-9s1.3-6.5 3.8-9z"),
    PIN("M9 4h6l-1 6 3.5 4h-11L10 10zM12 14v6"),
}

@Composable
fun Icon(g: Glyph, color: Color = C.Muted, size: Dp = 20.dp) {
    val path = remember(g) { PathParser().parsePathString(g.d).toPath() }
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(path, color, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
fun rememberTap(): () -> Unit {
    val view = LocalView.current
    return { if (Feel.vibrate) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
}

/** A tappable surface: press shrinks to 0.94 with a 15% black overlay; disabled is 0.45 alpha with no shadow. */
@Composable
fun Press(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: RoundedCornerShape = RoundedCornerShape(14.dp),
    elevation: Dp = 0.dp,
    label: String? = null,
    onClick: () -> Unit,
    fill: Modifier = Modifier,
    align: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val tap = rememberTap()
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val focused by src.collectIsFocusedAsState()
    val s by animateFloatAsState(if (pressed) 0.94f else 1f, tween(if (pressed) 90 else 120), label = "press")
    Box(
        modifier.graphicsLayer { scaleX = s; scaleY = s; alpha = if (enabled) 1f else 0.45f }
            .shadow(if (!enabled) 0.dp else if (pressed && elevation > 0.dp) 2.dp else elevation, shape)
            .clip(shape).then(fill)
            .then(if (focused) Modifier.border(2.dp, C.Text, shape) else Modifier)
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
            .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button) { tap(); onClick() },
        contentAlignment = align,
    ) {
        content()
        if (pressed && enabled) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.15f)))
    }
}

/** The pinned accent button. */
@Composable
fun BigButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Press(Modifier.fillMaxWidth().height(56.dp), enabled, RoundedCornerShape(18.dp), 6.dp, onClick = onClick, fill = Modifier.background(C.AccentBrush)) {
        Text(text, style = T.Button.copy(fontSize = 18.sp, color = C.OnAccent))
    }
}

@Composable
fun SmallButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, accent: Boolean = false, color: Color = C.Text, onClick: () -> Unit) {
    Press(modifier.heightIn(min = 48.dp), enabled, elevation = if (accent) 6.dp else 0.dp, onClick = onClick, fill = Modifier.background(if (accent) C.AccentBrush else C.RaisedBrush)) {
        Text(text, style = T.Button.copy(color = if (accent) C.OnAccent else color), modifier = Modifier.padding(horizontal = 8.dp))
    }
}

@Composable
fun Card(title: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(C.CardBrush).padding(16.dp)) {
        if (title != null) {
            Text(title, style = T.Heading)
            Spacer(Modifier.height(10.dp))
        }
        content()
    }
}

/** 52x32 pill switch. */
@Composable
fun Switch(checked: Boolean) {
    val fade by animateFloatAsState(if (checked) 1f else 0f, tween(190), label = "track")
    val pad by animateDpAsState(if (checked) 24.dp else 4.dp, tween(190), label = "thumb")
    Box(Modifier.width(52.dp).height(32.dp).clip(RoundedCornerShape(16.dp)).background(C.Track)) {
        Box(Modifier.fillMaxSize().alpha(fade).background(C.AccentBrush))
        Box(Modifier.padding(start = pad, top = 4.dp).size(24.dp).clip(CircleShape).background(if (checked) C.Bg else C.Text))
    }
}

@Composable
fun Field(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    lines: Int = 1,
    secret: Boolean = false,
    style: TextStyle = T.Body,
) {
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value, onChange,
        modifier = modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = hint },
        singleLine = lines == 1,
        minLines = lines,
        maxLines = if (lines == 1) 1 else 8,
        textStyle = style,
        cursorBrush = SolidColor(C.Accent),
        visualTransformation = if (secret) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        decorationBox = { inner ->
            Box(
                Modifier.heightIn(min = 48.dp).border(1.dp, if (focused) C.Accent else C.Track, RoundedCornerShape(13.dp)).padding(horizontal = 14.dp, vertical = 14.dp),
                contentAlignment = if (lines == 1) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty()) Text(hint, style = style.copy(color = C.Muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
                inner()
            }
        },
    )
}

/** A two-line "pick something" row: icon, small label, value, trailing glyph. */
@Composable
fun PickRow(icon: Glyph, label: String, value: String, end: Glyph = Glyph.DOWN, enabled: Boolean = true, onClick: () -> Unit) {
    Press(Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled, onClick = onClick, fill = Modifier.background(C.RaisedBrush)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = T.Caption.copy(lineHeight = 15.sp))
                Text(value, style = T.Strong.copy(fontSize = 15.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            Icon(end, size = 18.dp)
        }
    }
}

val Flat = RoundedCornerShape(0.dp)

@Composable
fun LinkRow(text: String, modifier: Modifier = Modifier, color: Color = C.AccentText, onClick: () -> Unit) {
    Press(modifier.fillMaxWidth().heightIn(min = 48.dp), shape = Flat, onClick = onClick) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = T.Button.copy(color = color), modifier = Modifier.weight(1f))
            Icon(Glyph.CHEVRON, color, 18.dp)
        }
    }
}

@Composable
fun HeaderTile(g: Glyph, label: String, onClick: () -> Unit) {
    Press(Modifier.size(48.dp), shape = RoundedCornerShape(12.dp), label = label, onClick = onClick, fill = Modifier.background(C.HeaderBtn)) {
        Icon(g, C.Text, 22.dp)
    }
}

/** The app's own launcher icon, drawn by Android so it takes the same shape as on the home screen. */
@Composable
fun AppIcon(size: Dp) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val icon = androidx.compose.runtime.remember(context) { context.getDrawable(R.mipmap.ic_launcher)!!.mutate() }
    androidx.compose.foundation.Canvas(Modifier.size(size)) {
        drawIntoCanvas {
            icon.setBounds(0, 0, this.size.width.toInt(), this.size.height.toInt())
            icon.draw(it.nativeCanvas)
        }
    }
}

/**
 * One screen: header, content with 14dp gaps, optional main button. All of it scrolls together; on a short
 * screen the button still rests at the bottom.
 * The scroll position is saved by the caller's state holder, so backing out returns to the same spot.
 */
@Composable
fun Page(
    title: String,
    onBack: (() -> Unit)?,
    trailing: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(C.Bg).systemBarsPadding().imePadding()) {
        val screen = maxHeight
        Column(Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            Column(Modifier.fillMaxWidth().heightIn(min = screen)) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) HeaderTile(Glyph.BACK, "Back", onBack)
                    else AppIcon(40.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(title, style = T.Screen, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    trailing?.invoke()
                }
                Column(
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = if (action == null) 16.dp else 0.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = content,
                )
                if (action != null) {
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp)) { action() }
                }
            }
        }
    }
}

/** Bottom sheet drawn over the screen it belongs to. */
@Composable
fun Sheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    androidx.activity.compose.BackHandler { onDismiss() }
    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.66f)).clickable(remember { MutableInteractionSource() }, null, onClickLabel = "Close") { onDismiss() })
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.9f).wrapContentHeight(Alignment.Bottom)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(C.Surface)
                .clickable(remember { MutableInteractionSource() }, null) {}
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
        ) {
            Text(title, style = T.Heading)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
fun SheetRow(text: String, selected: Boolean = false, icon: Glyph? = Glyph.REPO, onClick: () -> Unit) {
    Press(Modifier.fillMaxWidth().height(48.dp), onClick = onClick, fill = if (selected) Modifier.background(C.RaisedBrush) else Modifier) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) { Icon(icon); Spacer(Modifier.width(12.dp)) }
            Text(text, style = T.Body.copy(fontSize = 15.sp, color = if (selected) C.AccentText else C.Text), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (selected) Icon(Glyph.CHECK, C.Accent, 18.dp)
        }
    }
}

/** A repository in the picker: lock or globe, name, and a pin that keeps it at the top. */
@Composable
fun RepoRow(name: String, private: Boolean, selected: Boolean, pinned: Boolean, onPin: () -> Unit, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(14.dp)).then(if (selected) Modifier.background(C.RaisedBrush) else Modifier), verticalAlignment = Alignment.CenterVertically) {
        Press(Modifier.weight(1f).fillMaxHeight(), onClick = onClick, align = Alignment.CenterStart) {
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (private) Glyph.LOCK else Glyph.GLOBE)
                Spacer(Modifier.width(12.dp))
                Text(name, style = T.Body.copy(fontSize = 15.sp, color = if (selected) C.AccentText else C.Text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Press(Modifier.size(48.dp), label = if (pinned) "Unpin $name" else "Pin $name", onClick = onPin) {
            Icon(Glyph.PIN, if (pinned) C.Accent else C.Track, 20.dp)
        }
    }
}
