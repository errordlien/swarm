package app.swarm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.swarm.core.Answer
import app.swarm.core.BrowserFrame
import app.swarm.core.BrowserPlace
import app.swarm.core.BrowserView
import app.swarm.core.BrowserViewState
import app.swarm.core.HAND_OVER
import app.swarm.core.HERE
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.isPreview
import app.swarm.core.nameOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Where a browser is, in the middle of a sentence. */
fun SwarmState.browserOn(place: String): String = when (place) { HERE -> "this PC"; BrowserPlace.HONEYCOMB -> "your Honeycomb"; else -> if (isPreview(place)) "this chat's workspace" else nameOf(place) }

/** The browser at [place] as it happens. With a [chat], it's the one that its AI uses, and the person can step in. */
@Composable
fun BrowserWindow(place: String, chat: String?, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    val view = remember(place, chat) { swarm.watchBrowser(place, chat) }
    val seen by view.state.collectAsState()
    val reply = chat?.let { state.chats[it]?.path()?.lastOrNull() }?.takeIf { it.state == MessageState.STREAMING }
    var holding by remember { mutableStateOf<Message?>(null) }
    // It gets the browser back whenever this closes, however that comes about.
    val held by rememberUpdatedState(holding)
    DisposableEffect(view) { onDispose { view.close(); held?.let { swarm.holdBrowser(it, chat!!, false) } } }
    fun hold(on: Boolean) { (if (on) reply else holding)?.let { swarm.holdBrowser(it, chat!!, on) }; holding = reply.takeIf { on } }
    Dialog(onClose, DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        BrowserPage(place, seen, view, reply, holding != null && reply != null, state, platform, ::hold, { chat?.let(swarm::stop) }, { step, call, answer -> reply?.let { swarm.answer(it, step, call, answer) } }, onClose)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowserPage(
    place: String, seen: BrowserViewState, view: BrowserView?, reply: Message?, held: Boolean, state: SwarmState, platform: Platform,
    onHold: (Boolean) -> Unit, onStop: () -> Unit, onAnswer: (Int, Int, Answer) -> Unit, onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val quiet = colors.onSurfaceVariant
    val step = reply?.steps?.lastIndex ?: -1
    /** The AI asked them to do something here. */
    val over = reply?.steps?.lastOrNull()?.calls?.indexOfFirst { it.asking && it.name == HAND_OVER }?.takeIf { it >= 0 }
    val mine = reply == null || held || over != null
    val typing = remember { FocusRequester() }
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (isPreview(place)) "Your app" else "Browser on ${state.browserOn(place)}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                IconButton(onClose) { Icon(Icons.Outlined.Close, "Close") }
            }
            if (seen.tabs.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                seen.tabs.forEach { tab -> FilterChip(tab.id == seen.tab, { view?.pick(tab.id) }, { Text(tab.title.ifBlank { "New tab" }.take(30), maxLines = 1) }) }
            }
            Address(seen, view, mine)
            Box(Modifier.weight(1f).fillMaxWidth().background(colors.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                val frame = seen.frame
                when {
                    seen.problem != null -> Text(seen.problem!!, Modifier.padding(24.dp), color = quiet)
                    frame == null -> if (seen.tab == null && seen.tabs.isEmpty()) Text("No page is open.", color = quiet) else CircularProgressIndicator()
                    else -> Picture(frame, view, mine, platform) { runCatching { typing.requestFocus() } }
                }
            }
            if (mine && seen.frame != null) Typing(view, typing)
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val why = over?.let { reply!!.steps.last().calls[it].why }
                Text(
                    when {
                        why != null -> why
                        reply == null -> if (isPreview(place)) "This is the app as it runs in this chat's workspace. What you do here goes straight to it." else "What you do here goes straight to the browser. The AI doesn't see what you type."
                        held -> "The AI waits while you use the browser. It doesn't see what you type, but it can read the page afterwards, apart from passwords, codes and card details."
                        else -> "The AI is using the browser."
                    },
                    style = MaterialTheme.typography.bodyMedium, color = if (why != null) colors.onSurface else quiet,
                )
                if (reply != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (over != null) {
                        Button({ onAnswer(step, over, Answer.ONCE); onClose() }) { Text("I'm done") }
                        TextButton({ onAnswer(step, over, Answer.NO); onClose() }) { Text("Skip this") }
                    } else if (held) Button({ onHold(false) }) { Text("Give it back to the AI") } else Button({ onHold(true) }) { Text("Step in") }
                    OutlinedButton(onStop) { Text("Stop the AI") }
                }
            }
        }
        seen.asks?.takeIf { mine }?.let { (question, words) -> Question(question, words, view) }
    }
}

@Composable
private fun Address(seen: BrowserViewState, view: BrowserView?, mine: Boolean) {
    val colors = MaterialTheme.colorScheme
    val url = seen.tabs.firstOrNull { it.id == seen.tab }?.url?.takeIf { it != "about:blank" }.orEmpty()
    var text by remember(url) { mutableStateOf(url) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ view?.back() }, enabled = mine) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", Modifier.size(20.dp)) }
        IconButton({ view?.reload() }, enabled = mine) { Icon(Icons.Outlined.Refresh, "Load again", Modifier.size(20.dp)) }
        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh).padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Outlined.Language, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            BasicTextField(
                text, { text = it }, Modifier.weight(1f), enabled = mine, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { view?.go(text) }),
            )
        }
    }
}

/** What a tap or click hits is worked out from where the page is drawn. Two fingers look closer, one scrolls the page. */
@Composable
private fun Picture(frame: BrowserFrame, view: BrowserView?, mine: Boolean, platform: Platform, onTap: () -> Unit) {
    // The one before stays until the next is ready, or it would flicker.
    val image by produceState<ImageBitmap?>(null, frame) { withContext(Dispatchers.Default) { platform.decodeImage(frame.picture, 1_400) }?.let { value = it } }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.TopCenter) {
        val wide = constraints.maxWidth.toFloat()
        val high = constraints.maxHeight.toFloat()
        val fits = minOf(wide / frame.width.toFloat(), high / frame.height.toFloat())
        var zoom by remember { mutableFloatStateOf(1f) }
        var at by remember { mutableStateOf(Offset.Zero) }
        val left = (wide - frame.width.toFloat() * fits) / 2
        fun inside(spot: Offset) = Offset(spot.x.coerceIn(wide - wide * zoom, 0f), spot.y.coerceIn(high - high * zoom, 0f))
        fun onPage(spot: Offset): Pair<Double, Double> = ((spot.x - at.x) / zoom - left).toDouble() / fits to ((spot.y - at.y) / zoom).toDouble() / fits
        val page by rememberUpdatedState(::onPage)
        val keep by rememberUpdatedState(::inside)
        Box(
            Modifier.fillMaxSize()
                .pointerInput(view, mine) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val one = event.changes.first()
                            if (one.type != PointerType.Mouse || !mine) continue
                            val (x, y) = page(one.position)
                            when (event.type) {
                                PointerEventType.Scroll -> view?.scroll(x, y, one.scrollDelta.x * 100.0, one.scrollDelta.y * 100.0)
                                PointerEventType.Press -> { view?.press(x, y, true); onTap() }
                                PointerEventType.Release -> view?.press(x, y, false)
                                PointerEventType.Move -> view?.move(x, y)
                                else -> continue
                            }
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
                .pointerInput(view, mine) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.type == PointerType.Mouse) return@awaitEachGesture
                        var moved = Offset.Zero
                        var several = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed }
                            if (fingers > 1) {
                                several = true
                                val middle = event.calculateCentroid()
                                val closer = (zoom * event.calculateZoom()).coerceIn(1f, 5f)
                                at = (middle - (middle - at) * (closer / zoom) + event.calculatePan()).also { zoom = closer }.let(keep)
                            } else if (fingers == 1 && !several) {
                                val by = event.calculatePan()
                                moved += by
                                if (mine && (abs(moved.x) > viewConfiguration.touchSlop || abs(moved.y) > viewConfiguration.touchSlop)) {
                                    val (x, y) = page(down.position)
                                    view?.scroll(x, y, -by.x / (fits * zoom).toDouble(), -by.y / (fits * zoom).toDouble())
                                }
                            }
                            event.changes.forEach { it.consume() }
                            if (fingers == 0) break
                        }
                        if (mine && !several && abs(moved.x) <= viewConfiguration.touchSlop && abs(moved.y) <= viewConfiguration.touchSlop) { val (x, y) = page(down.position); view?.tap(x, y); onTap() }
                    }
                },
        ) {
            image?.let { Image(it, "The page", Modifier.fillMaxSize().graphicsLayer { transformOrigin = TransformOrigin(0f, 0f); scaleX = zoom; scaleY = zoom; translationX = at.x; translationY = at.y }, alignment = Alignment.TopCenter, contentScale = ContentScale.Fit) }
        }
    }
}

/** Always has one space in it, so that deleting shows too. */
private val EMPTY = TextFieldValue(" ", TextRange(1))

/** Passes on each letter as it's typed and keeps none. To the keyboard it's a password, so that doesn't learn it either. */
@Composable
private fun Typing(view: BrowserView?, focus: FocusRequester) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, colors.outlineVariant, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Outlined.Keyboard, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        Box(Modifier.weight(1f)) {
            Text("Tap a field on the page, then type here", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            BasicTextField(
                EMPTY, { now -> if (now.text.length > 1) view?.write(now.text.removePrefix(" ")) else if (now.text.isEmpty()) view?.key("Backspace") },
                Modifier.fillMaxWidth().heightIn(min = 20.dp).focusRequester(focus).onPreviewKeyEvent { event ->
                    val name = KEYS[event.key] ?: return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) view?.key(name, event.isShiftPressed)
                    true
                },
                singleLine = true, cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { view?.key("Enter") }),
            )
        }
    }
}

private val KEYS = mapOf(
    Key.Enter to "Enter", Key.NumPadEnter to "Enter", Key.Tab to "Tab", Key.Backspace to "Backspace", Key.Delete to "Delete", Key.DirectionLeft to "ArrowLeft", Key.DirectionRight to "ArrowRight",
    Key.DirectionUp to "ArrowUp", Key.DirectionDown to "ArrowDown", Key.PageUp to "PageUp", Key.PageDown to "PageDown", Key.MoveHome to "Home", Key.MoveEnd to "End",
)

@Composable
private fun Question(question: String, words: Boolean, view: BrowserView?) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { view?.reply(false) },
        title = { Text("The page asks") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(question); if (words) OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth()) } },
        confirmButton = { TextButton({ view?.reply(true, text.takeIf { words }) }) { Text("OK") } },
        dismissButton = { TextButton({ view?.reply(false) }) { Text("Cancel") } },
    )
}
