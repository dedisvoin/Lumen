@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.*
import androidx.compose.foundation.text.selection.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.separator
import kotlin.math.round
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
private object EditorScroll : BringIntoViewSpec {
    override fun calculateScrollDistance(offset:Float,size:Float,containerSize:Float):Float {
        if(offset < -10000) println("Native scroll requested "+offset+" size "+size)
        return 0f
    }
}

// Keep the layer viewport-sized, even when the document is hundreds of thousands
// of pixels tall. Compose maps pointer input through the same transform.
private fun Modifier.zoomViewport(zoom:Float,frozen:IntSize,wrapWidth:Int) = layout { measurable, constraints ->
    val width=constraints.maxWidth
    val height=constraints.maxHeight
    val logical=when {
        frozen!=IntSize.Zero -> frozen
        wrapWidth>0 -> IntSize(wrapWidth,height)
        else -> IntSize((width/zoom).roundToInt(),(height/zoom).roundToInt())
    }
    val content=measurable.measure(Constraints.fixed(logical.width,logical.height))
    layout(width,height) {
        content.placeWithLayer(0,0) {
            transformOrigin=TransformOrigin(0f,0f)
            scaleX=zoom
            scaleY=zoom
        }
    }
}

// Intercept Ctrl+wheel before the nested vertical and horizontal scroll handlers.
fun Modifier.codeZoom(opts:Options)=onPointerEvent(PointerEventType.Scroll,PointerEventPass.Initial) { event ->
    if(!event.keyboardModifiers.isCtrlPressed) return@onPointerEvent
    val wheel=event.changes.firstOrNull { !it.isConsumed && it.scrollDelta.y!=0f } ?: return@onPointerEvent
    opts.zoomBy(if(wheel.scrollDelta.y<0f) 1 else -1)
    event.changes.forEach { it.consume() }
}

private fun DrawScope.drawBlockCaret(layout:TextLayoutResult,offset:Int,cellWidth:Float) {
    val char=layout.layoutInput.text.text.getOrNull(offset)
    val glyph=if(char!=null && char!='\n' && char!='\t')
        layout.getBoundingBox(offset).takeIf { it.width>0 } else null
    val cell=glyph ?: layout.getCursorRect(offset)
    val width=glyph?.width ?: cellWidth
    val left=round(cell.left)
    val top=round(cell.top)
    // Invert the rendered cell so the glyph stays readable without relaying out the text.
    drawRect(Color.White,Offset(left,top),Size(round(cell.left+width)-left,round(cell.bottom)-top),
        blendMode=BlendMode.Difference)
}

// Measure only the visible logical lines. Slice the document once per viewport,
// then let TextMeasurer reuse unchanged lines across scrolls and folds.
private fun DrawScope.drawCodeLines(result:TextLayoutResult,source:AnnotatedString,style:TextStyle,
                                    measurer:TextMeasurer,first:Int,last:Int) {
    val text=source.text
    val from=text.lastIndexOf('\n',result.getLineStart(first)-1)+1
    val limit=result.getLineEnd(last)
    val end=if(limit>from && text[limit-1]=='\n') limit-1
        else text.indexOf('\n',limit).let { if(it<0) text.length else it }
    val block=source.subSequence(from,end)
    val constraints=Constraints(maxWidth=result.layoutInput.constraints.maxWidth)
    var start=from
    while(start<end) {
        val stop=text.indexOf('\n',start).let { if(it<0) end else minOf(it,end) }
        if(stop>start) {
            val row=block.subSequence(start-from,stop-from)
            val line=measurer.measure(row,style,constraints=constraints)
            val top=result.getLineTop(result.getLineForOffset(start))
            drawText(line,topLeft=Offset(0f,top))
        }
        start=stop+1
    }
}

private fun DrawScope.drawUnderlines(layout:TextLayoutResult,display:Display,p:Palette,first:Int,last:Int) {
    val visibleStart=layout.getLineStart(first)
    val visibleEnd=layout.getLineEnd(last)
    val thickness=1.dp.roundToPx().coerceAtLeast(1).toFloat()
    for(mark in display.underlines) {
        if(mark.end<visibleStart || mark.start>visibleEnd) continue
        val firstLine=maxOf(first,layout.getLineForOffset(mark.start))
        val lastLine=minOf(last,layout.getLineForOffset(maxOf(mark.start,mark.end-1)))
        for(line in firstLine..lastLine) {
            val start=maxOf(mark.start,layout.getLineStart(line))
            val end=minOf(mark.end,layout.getLineEnd(line))
            val a=if(start<end) layout.getBoundingBox(start) else layout.getCursorRect(start)
            val b=if(start<end) layout.getBoundingBox(end-1) else a
            val left=round(minOf(a.left,b.left))
            val width=(round(maxOf(a.right,b.right))-left).coerceAtLeast(5.dp.toPx())
            val top=round(layout.getLineBottom(line)-1.dp.toPx()-thickness)
            drawRect(if(mark.issue.warning) p.warn else p.red,Offset(left,top),Size(width,thickness))
        }
    }
}

// A caret on the right half of a glyph is after it. Use the actual glyph for pointer actions.
private fun TextLayoutResult.glyphAt(point:Offset):Int? {
    val caret=getOffsetForPosition(point)
    return when {
        caret>0 && getBoundingBox(caret-1).contains(point) -> caret-1
        caret<layoutInput.text.length && getBoundingBox(caret).contains(point) -> caret
        else -> null
    }
}

fun Workspace.navigate(d:Document,offset:Int=d.value.selection.end) {
    val revision=d.revision
    val root=dir
    val path=d.path
    d.tip=null
    d.dismissCompletion()
    scope.launch {
        val dest=service(d).definition(d,root,offset)
        if(d.revision!=revision || d.path!=path || root!=dir || (d!==active && d !in floating)) return@launch
        when {
            dest==null -> status="No definition found"
            dest.file==null -> d.goto(dest.row,dest.col)
            else -> open(dest.file,dest.row,dest.col)
        }
    }
}

private fun Workspace.handle(d:Document,e:KeyEvent):Boolean {
    if(e.type!=KeyEventType.KeyDown) return false
    val has=d.proposals.isNotEmpty()
    val pos=d.value.selection.min
    when {
        e.isCtrlPressed && e.key==Key.Spacebar -> d.suggestAt=d.value.selection.end
        e.key==Key.Escape -> { d.dismissCompletion();d.tip=null }
        has && e.key==Key.DirectionDown -> d.chosen=(d.chosen+1)%d.proposals.size
        has && e.key==Key.DirectionUp -> d.chosen=(d.chosen+d.proposals.size-1)%d.proposals.size
        has && e.key==Key.PageDown -> d.chosen=(d.chosen+7).coerceAtMost(d.proposals.lastIndex)
        has && e.key==Key.PageUp -> d.chosen=(d.chosen-7).coerceAtLeast(0)
        has && (e.key==Key.Enter || e.key==Key.NumPadEnter || e.key==Key.Tab) ->
            d.complete(d.proposals[d.chosen],replaceWord=e.key==Key.Tab)
        e.key==Key.Tab && !e.isCtrlPressed -> {
            val spaces=" ".repeat(prefs.tabSize)
            if(e.isShiftPressed || !d.value.selection.collapsed) {
                val first=d.offsets[d.offsets.line(pos)]
                val last=d.text.indexOf('\n',d.value.selection.max).let { if(it<0)d.text.length else it }
                val lines=d.text.substring(first,last).lines().joinToString("\n") {
                    if(e.isShiftPressed) it.drop(it.takeWhile { c -> c==' ' }.length.coerceAtMost(prefs.tabSize)).removePrefix("\t")
                    else spaces+it
                }
                d.replace(lines,first,last)
                d.jump(first,first+lines.length)
            } else d.replace(spaces)
        }
        e.key==Key.Enter && prefs.indent -> {
            val line=d.text.substring(d.offsets[d.offsets.line(pos)],pos)
            d.replace("\n"+line.takeWhile { it==' ' || it=='\t' }+
                if(line.trimEnd().endsWith("{")) " ".repeat(prefs.tabSize) else "")
        }
        e.isCtrlPressed && e.key==Key.Slash -> {
            val a=d.offsets[d.row]
            val marker=if(d.name.endsWith(".py")) "# " else "// "
            if(d.text.startsWith(marker,a)) d.replace("",a,a+marker.length) else d.replace(marker,a,a)
        }
        e.isCtrlPressed && e.key==Key.Z -> d.history(!e.isShiftPressed)
        e.isCtrlPressed && e.key==Key.Y -> d.history(false)
        e.key==Key.F12 -> navigate(d)
        e.key==Key.F2 -> d.bookmark()
        else -> return false
    }
    return true
}

@OptIn(ExperimentalFoundationApi::class)
@Composable fun Editor(w:Workspace,d:Document,query:String="",secondary:Boolean=false,detached:Boolean=false) = key(d) {
    val opts=w.prefs
    val p=opts.colors
    val focus=remember { FocusRequester() }
    val y=rememberScrollState(d.scrollY)
    if(System.getenv("SOLAR_TEST_FOLD")!=null) LaunchedEffect(y) {
        snapshotFlow { Pair(y.value,y.maxValue) }.collect { println("scroll "+it) }
    }
    val x=rememberScrollState(d.scrollX)
    val density=LocalDensity.current
    val large=d.text.length>=50_000 || d.offsets.size>=1500
    val targetSize=opts.size
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var reflowAnchor by remember(d.revision,d.reveal,opts.wrap,d.collapsed) { mutableStateOf<Int?>(null) }
    fun firstVisibleOffset()=layout?.let { it.getLineStart(it.getLineForVerticalPosition(y.value.toFloat())) }
    val size=when {
        !large -> targetSize
        !opts.wrap -> opts.baseSize
        else -> {
            // Freeze the line breaks during a gesture, then reflow once around the first visible line.
            var measuredSize by remember { mutableIntStateOf(targetSize) }
            LaunchedEffect(targetSize) {
                if(measuredSize==targetSize) return@LaunchedEffect
                delay(180)
                reflowAnchor=firstVisibleOffset()
                measuredSize=targetSize
            }
            measuredSize
        }
    }
    val zoom=targetSize.toFloat()/size
    val height=size+4+opts.spacing
    val lineHeight=with(density){height.sp.toPx()}
    var focused by remember { mutableStateOf(false) }
    var cursor by remember { mutableStateOf<Offset?>(null) }
    var tipAnchor by remember { mutableStateOf<Offset?>(null) }
    var overDocs by remember { mutableStateOf(false) }
    var context by remember { mutableStateOf<IntOffset?>(null) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val viewportHeight by remember { derivedStateOf { viewport.height } }
    val folds=remember(d.revision) { braces(d.text,d.offsets) }
    val byRow=remember(folds) { folds.keys.associateBy { d.offsets.line(it) } }
    val marks=remember(d.revision,d.analysis.marks) { d.analysis.marks.ifEmpty { lexical(d.text) } }
    val viewportColors=large && d.value.composition==null
    val display=remember(d.revision,p,d.analysis,opts.hints,d.collapsed,query,viewportColors) {
        Display(d.text,p,d.offsets,d.analysis,opts.hints,folds,d.collapsed,query,viewportColors,marks)
    }
    val visible=display.visibleRows
    val warningRows=remember(d.analysis.issues) {
        d.analysis.issues.groupBy { it.row }.filterValues { issues -> issues.all { it.warning } }.keys
    }
    val style=TextStyle(color=p.fg,fontFamily=codeFont,fontSize=size.sp,lineHeight=height.sp)
    val measurer=rememberTextMeasurer(cacheSize=if(large) 160 else 8)
    val cellWidth=remember(measurer,style) { measurer.measure("0",style).getBoundingBox(0).width }
    val digitWidth=maxOf(10.dp,with(density) { (cellWidth*zoom).toDp() })
    val gutter=if(opts.lines) 42.dp+digitWidth*d.offsets.size.toString().length else 26.dp
    val showCaret=focused && LocalWindowInfo.current.isWindowFocused && d.value.selection.collapsed && context==null
    var blinkOn by remember { mutableStateOf(true) }
    LaunchedEffect(showCaret,d.value.selection,d.revision) {
        blinkOn=true
        if(showCaret) while(isActive) {
            delay(530)
            blinkOn=!blinkOn
        }
    }
    fun original(offset:Offset):Int {
        val visual=layout?.getOffsetForPosition(offset) ?: return 0
        return display.transformedToOriginal(visual.coerceIn(0,display.annotated.length)).coerceAtMost(d.text.length)
    }
    fun navigationOffset(point:Offset):Int? {
        val result=layout?.takeIf { it.layoutInput.text==display.fieldText } ?: return null
        val glyph=result.glyphAt(point) ?: return null
        val offset=display.transformedToOriginal(glyph)
        if(display.originalToTransformed(offset)!=glyph) return null
        val ch=d.text.getOrNull(offset) ?: return null
        if(d.includeAt(offset)!=null) return offset
        return offset.takeIf { opts.lsp && d.language.isNotEmpty() && (ch.isLetterOrDigit() || ch=='_' || ch=='#') }
    }
    val ctrl=LocalWindowInfo.current.keyboardModifiers.isCtrlPressed
    val link=ctrl && cursor?.let { navigationOffset(it) }!=null
    fun caret()=layout?.takeIf { it.layoutInput.text.text==display.annotated.text }
        ?.getCursorRect(display.originalToTransformed(d.value.selection.end))
    val focusManager=LocalFocusManager.current
    LaunchedEffect(d.focus,w.settings) {
        if(!detached && w.settings && focused) focusManager.clearFocus()
        else if(!detached && !w.settings && w.active===d && !w.search && !w.finder) focus.requestFocus()
    }
    DisposableEffect(Unit) { onDispose { d.scrollY=y.value;d.scrollX=x.value } }
    LaunchedEffect(d.revision,d.path,opts.lsp,opts.hints,w.dir) {
        if(d.language.isNotEmpty() && opts.lsp) { delay(190);w.service(d).analyze(d,w.dir) }
        else d.analysis=Analysis()
    }
    LaunchedEffect(focused,d.suggestAt,d.value.selection,d.revision,d.path,opts.lsp,w.dir) {
        if(!focused || d.suggestAt<0 || d.language.isEmpty()) return@LaunchedEffect
        val requested=d.suggestAt
        val path=d.includePrefix()
        val choices=if(path!=null) {
            path.entries(w.dir)
        } else {
            if(!opts.lsp) return@LaunchedEffect
            delay(120)
            w.service(d).suggestions(d,w.dir)
        }
        if(!isActive || !focused || d.suggestAt!=requested) return@LaunchedEffect
        val prefix=d.prefix()
        val selected=d.proposals.getOrNull(d.chosen)
        val suffix=d.text.getOrNull(requested)?.let { it.isLetterOrDigit() || it=='_' }==true
        d.proposals=if(path!=null) choices else choices.filterNot { it.insert==prefix && d.value.selection.collapsed && !suffix }
        d.chosen=if(selected==null) 0 else d.proposals.indexOf(selected).coerceAtLeast(0)
    }
    LaunchedEffect(cursor,d.revision,opts.hover,display,x.value,y.value,overDocs,ctrl) {
        // Keep the popup stationary while the pointer crosses the gap to scroll or copy text.
        if(overDocs) return@LaunchedEffect
        if(d.tip?.markdown==true) delay(180)
        d.tip=null
        val pt=cursor ?: return@LaunchedEffect
        if(ctrl || !opts.hover || d.language.isEmpty()) return@LaunchedEffect
        delay(450)
        val result=layout?.takeIf { it.layoutInput.text==display.fieldText } ?: return@LaunchedEffect
        val glyph=result.glyphAt(pt) ?: run {
            // A missing token can have a zero-width range at the end of a line.
            val caret=result.getOffsetForPosition(pt)
            if(!result.getCursorRect(caret).inflate(2f).contains(pt)) return@LaunchedEffect
            caret
        }
        val offset=display.transformedToOriginal(glyph)
        val issue=display.issueAt(glyph)
        val tip=if(issue!=null) HoverTip(issue.message,error=!issue.warning)
                else w.service(d).hover(d,w.dir,offset)
        if(isActive) {
            tipAnchor=pt
            d.tip=tip
        }
    }
    val stickyRow=if(opts.sticky && !opts.wrap && viewportHeight>lineHeight*5 && y.value>=lineHeight) {
        val first=layout?.getLineForVerticalPosition(y.value.toFloat()) ?: 0
        val top=visible.getOrNull(first)?.let { d.offsets.getOrNull(it) } ?: 0
        folds.entries.lastOrNull { (a,b) -> a<top && b>top && a !in d.collapsed }?.let { d.offsets.line(it.key) }
    } else null
    // Keep the clicked row at its current screen position even if the caret is off screen.
    val caretOffset=d.value.selection.end
    var foldAnchor by remember(d.revision,d.reveal,caretOffset) { mutableStateOf<Pair<Int,Int>?>(null) }
    // A single navigation/edit can produce several layouts (folds, then LSP inlays).
    // Only the first matching layout should scroll to the requested caret.
    var revealPending by remember(d.revision,d.reveal,caretOffset) { mutableStateOf(true) }
    LaunchedEffect(d.revision,d.reveal,layout,caretOffset,viewportHeight>0) {
        if(System.getenv("SOLAR_TEST_FOLD")!=null) println("layout "+y.value+" offset "+caretOffset+" pending "+revealPending+" anchor "+foldAnchor)
        val result=layout ?: return@LaunchedEffect
        if(viewport.height<=0 || result.layoutInput.text!=display.fieldText) return@LaunchedEffect
        foldAnchor?.let { (offset,screenY) ->
            foldAnchor=null
            revealPending=false
            val line=result.getLineForOffset(display.originalToTransformed(offset))
            val target=result.getLineTop(line).roundToInt()-screenY
            if(target!=y.value) y.scrollTo(target)
            return@LaunchedEffect
        }
        reflowAnchor?.let { offset ->
            if(result.layoutInput.style.fontSize!=size.sp) return@LaunchedEffect
            reflowAnchor=null
            val line=result.getLineForOffset(offset.coerceAtMost(result.layoutInput.text.length))
            y.scrollTo(result.getLineTop(line).roundToInt())
            return@LaunchedEffect
        }
        if(!revealPending) return@LaunchedEffect
        revealPending=false
        val r=result.getCursorRect(display.originalToTransformed(caretOffset))
        val h=viewport.height-lineHeight
        if(r.top<y.value+(if(stickyRow!=null) lineHeight else 0f) || r.bottom>y.value+h) y.scrollTo((r.top-h*.4f).toInt().coerceAtLeast(0))
        if(!opts.wrap && (r.left<x.value || r.right>x.value+viewport.width-36))
            x.scrollTo((r.left-viewport.width*.55f).toInt().coerceAtLeast(0))
    }
    CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(p.accent,p.selection),
        LocalBringIntoViewSpec provides EditorScroll) {
        CompletionHost(d,opts,focused && context==null,layout,display,gutter,cellWidth,x,y,zoom) {
            Row(Modifier.fillMaxSize().codeZoom(opts).background(p.bg).padding(top=7.dp)) {
                Box(Modifier.width(gutter).fillMaxHeight().clipToBounds()) {
                    val top=y.value
                    // onTextLayout follows composition. Keep using the last measured
                    // rows until the next layout arrives, including soft wraps.
                    val result=layout ?: return@Box
                    val measuredText=result.layoutInput.text.text
                    val rowStarts=if(opts.wrap) remember(measuredText) { starts(measuredText) } else null
                    fun rowAt(yPx:Int):Int {
                        val line=result.getLineForVerticalPosition(yPx.toFloat())
                        return rowStarts?.line(result.getLineStart(line)) ?: line
                    }
                    val base=rowAt(top)
                    val last=minOf(visible.size,rowStarts?.size ?: result.lineCount,rowAt(top+viewportHeight)+1)
                    for(i in base until last) {
                        val row=visible[i]
                        val line=if(rowStarts==null) i else result.getLineForOffset(rowStarts[i])
                        val py=result.getLineTop(line)
                        val rowHeight=result.getLineBottom(line)-py
                        val mark=row in d.bookmarks
                        Row(Modifier.offset { IntOffset(0,((py-top)*zoom).roundToInt()) }.fillMaxWidth()
                            .height(with(density){(rowHeight*zoom).toDp()}),verticalAlignment=Alignment.CenterVertically) {
                            if(opts.lines) {
                                Box(Modifier.width(10.dp)) {
                                    if(mark || row in warningRows) Box(Modifier.size(7.dp).background(
                                        if(mark) p.accent else p.warn,
                                        androidx.compose.foundation.shape.CircleShape))
                                }
                                Text((row+1).toString(),Modifier.weight(1f).clickable {
                                    if(mark)d.bookmarks.remove(row) else d.bookmarks.add(row)
                                },color=if(row==d.row)p.fg else p.muted,fontSize=(targetSize-1).sp,fontFamily=codeFont,
                                    textAlign=androidx.compose.ui.text.style.TextAlign.End)
                            }
                            val brace=byRow[row]
                            Box(Modifier.width(24.dp).fillMaxHeight().then(if(brace!=null) Modifier.testTag("fold:"+row)
                                .focusProperties { canFocus=false }.clickable {
                                    foldAnchor=d.offsets[row] to (py.roundToInt()-top)
                                    d.collapsed=if(brace in d.collapsed)d.collapsed-brace else d.collapsed+brace
                                } else Modifier),contentAlignment=Alignment.Center) {
                                if(brace!=null) IconLine(if(brace in d.collapsed) Glyph.Arrow else Glyph.Down,p.muted,12)
                            }
                        }
                    }
                    if(stickyRow!=null) {
                        Box(Modifier.fillMaxWidth().height(height.dp*zoom).background(p.bg).clickable {d.goto(stickyRow)}) {
                            Text((stickyRow+1).toString(),Modifier.align(Alignment.CenterEnd).padding(end=24.dp),
                                color=p.muted,fontSize=(targetSize-1).sp,fontFamily=codeFont)
                            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line).align(Alignment.BottomCenter))
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                    // Track the physical width outside the zoom layer. While resizing, clip the
                    // previous wrapped layout and reflow once the divider has settled.
                    var wrapWidth by remember(opts.wrap) { mutableIntStateOf(0) }
                    val resize=if(opts.wrap) {
                        var available by remember { mutableIntStateOf(0) }
                        LaunchedEffect(d.revision,d.reveal,d.collapsed) {
                            snapshotFlow { available }.collectLatest { width ->
                                if(width<=0 || width==wrapWidth) return@collectLatest
                                if(wrapWidth>0) {
                                    delay(120)
                                    reflowAnchor=firstVisibleOffset()
                                }
                                wrapWidth=width
                            }
                        }
                        Modifier.onSizeChanged { available=it.width }
                    } else Modifier
                    val frozen=if(opts.wrap && zoom!=1f) viewport else IntSize.Zero
                    val scale=if(large || opts.wrap) Modifier.zoomViewport(zoom,frozen,wrapWidth) else Modifier
                    val codeScroll=if(opts.wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(x)
                    Box(Modifier.fillMaxSize().then(resize).then(scale).onSizeChanged { viewport=it }.verticalScroll(y).then(codeScroll),
                        propagateMinConstraints=true) {
                        BasicTextField(value=d.value,onValueChange=d::onEditorInput,
                            textStyle=if(viewportColors) style.copy(color=Color.Transparent) else style,
                            visualTransformation=display.transformation,
                            // Keep the full viewport clickable, but don't pass its changing
                            // minimum width to the paragraph inside the scrollable field.
                            decorationBox={ inner -> Box { inner() } },
                            cursorBrush=SolidColor(Color.Unspecified),onTextLayout={layout=it},
                            modifier=Modifier.focusRequester(focus).onFocusChanged {
                                if(focused && !it.isFocused) d.dismissCompletion()
                                focused=it.isFocused
                                if(focused) {
                                    w.focused=d
                                    if(!detached && w.settingsInSide) w.settings=false
                                }
                            }.onPreviewKeyEvent { w.handle(d,it) }
                                .pointerHoverIcon(if(link) PointerIcon.Hand else PointerIcon.Text,overrideDescendants=link)
                                .onPointerEvent(PointerEventType.Enter) { cursor=it.changes.first().position }
                                .onPointerEvent(PointerEventType.Move) { cursor=it.changes.first().position }
                                .onPointerEvent(PointerEventType.Exit) { cursor=null }
                                // Intercept navigation before BasicTextField changes the selection.
                                .onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) { event ->
                                    if(event.button==PointerButton.Primary) {
                                        d.dismissCompletion()
                                        if(event.keyboardModifiers.isCtrlPressed) {
                                            val change=event.changes.first()
                                            val offset=navigationOffset(change.position) ?: return@onPointerEvent
                                            change.consume()
                                            focus.requestFocus()
                                            w.navigate(d,offset)
                                        }
                                        return@onPointerEvent
                                    }
                                    if(event.button!=PointerButton.Secondary) return@onPointerEvent
                                    val change=event.changes.first()
                                    change.consume()
                                    focus.requestFocus()
                                    d.dismissCompletion()
                                    val pt=change.position
                                    val pos=original(pt)
                                    val selection=d.value.selection
                                    if(pos !in selection.min..selection.max)
                                        d.edit(d.value.copy(selection=TextRange(pos)))
                                    context=IntOffset(((pt.x-(if(opts.wrap) 0 else x.value))*zoom).roundToInt(),((pt.y-y.value)*zoom).roundToInt())
                                }.drawWithContent {
                                    val result=layout?.takeIf { it.layoutInput.text==display.fieldText }
                                    if(opts.caretLine) caret()?.let { c ->
                                        drawRect(p.active,Offset(0f,c.top),androidx.compose.ui.geometry.Size(this.size.width,c.height))
                                    }
                                    if(result==null) {
                                        drawContent()
                                    } else {
                                        val first=result.getLineForVerticalPosition(y.value.toFloat())
                                        val last=result.getLineForVerticalPosition((y.value+viewport.height).toFloat())
                                        val text=display.annotated.text
                                        for(line in first..last) {
                                            val start=result.getLineStart(line)
                                            val stop=result.getLineEnd(line)
                                            var i=start
                                            var depth=0
                                            while(i<stop && depth<80) {
                                                val step=when(text[i]) {
                                                    '\t' -> 1
                                                    ' ' -> opts.tabSize
                                                    else -> break
                                                }
                                                if(i+step>stop || step>1 && (i until i+step).any {text[it]!=' '}) break
                                                val left=result.getHorizontalPosition(i,true)
                                                drawLine(p.line,Offset(left,result.getLineTop(line)),Offset(left,result.getLineBottom(line)),1f)
                                                i+=step
                                                depth++
                                            }
                                        }
                                        val from=result.getLineStart(first)
                                        val end=result.getLineEnd(last)
                                        for(span in display.inlineSpans) {
                                            if(span.last<from) continue
                                            if(span.first>=end) break
                                            val a=result.getBoundingBox(span.first)
                                            val b=result.getBoundingBox(span.last)
                                            if(b.right<=a.left || b.top!=a.top) continue
                                            drawRoundRect(p.inlineHint,Offset(a.left,a.top+2.dp.toPx()),
                                                androidx.compose.ui.geometry.Size(b.right-a.left,(a.height-4.dp.toPx()).coerceAtLeast(1f)),
                                                androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()))
                                        }
                                        if(viewportColors) {
                                            if(!d.value.selection.collapsed) drawContent()
                                            drawCodeLines(result,display.annotated,style,measurer,first,last)
                                        } else drawContent()
                                        if(showCaret && blinkOn)
                                            drawBlockCaret(result,display.originalToTransformed(d.value.selection.end),cellWidth)
                                        drawUnderlines(result,display,p,first,last)
                                    }
                                }.padding(end=with(density) { cellWidth.toDp() }))
                    }
                    if(stickyRow!=null) {
                        val from=display.originalToTransformed(d.offsets[stickyRow])
                        val until=display.originalToTransformed(d.offsets[stickyRow+1]-1)
                        Box(Modifier.fillMaxWidth().height(height.dp*zoom).background(p.bg).clickable {d.goto(stickyRow)}) {
                            Text(display.annotated.subSequence(from,until),Modifier.offset {IntOffset((-x.value*zoom).roundToInt(),0)},
                                style=style.copy(fontSize=targetSize.sp,lineHeight=(height*zoom).sp),softWrap=false,maxLines=1)
                            Box(Modifier.fillMaxWidth().height(1.dp).background(p.line).align(Alignment.BottomCenter))
                        }
                    }
                    if(opts.lsp && d.language.isNotEmpty() && w.service(d).state=="Ready") {
                        val problems=d.analysis.issues
                        Box(Modifier.align(Alignment.TopEnd).padding(end=10.dp).background(p.bg.copy(.92f))) {
                            if(problems.isEmpty()) Tool(Glyph.Check,"No problems",dim=21) {w.toggle(Bottom.Problems)}
                            else Row(Modifier.clickable {w.toggle(Bottom.Problems)},verticalAlignment=Alignment.CenterVertically) {
                                IconLine(Glyph.Alert,if(problems.all {it.warning}) p.warn else p.red,15)
                                Txt(problems.size.toString(),Modifier.padding(horizontal=4.dp),p.fg,12)
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(y),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    if(!opts.wrap) HorizontalScrollbar(rememberScrollbarAdapter(x),Modifier.align(Alignment.BottomCenter).fillMaxWidth())
                    val tip=d.tip
                    val pt=tipAnchor
                    if(d.proposals.isEmpty() && tip!=null && pt!=null && context==null) {
                        Popup(offset=IntOffset(((pt.x-x.value)*zoom).roundToInt(),((pt.y-y.value)*zoom).roundToInt()+22),
                            onDismissRequest={d.tip=null}) {
                            if(tip.markdown) {
                                DisposableEffect(Unit) { onDispose { overDocs=false } }
                                Box(Modifier.onPointerEvent(PointerEventType.Enter) { overDocs=true }
                                    .onPointerEvent(PointerEventType.Move,PointerEventPass.Initial) { overDocs=true }
                                    .onPointerEvent(PointerEventType.Exit) { overDocs=false }) {
                                    HoverDocs(tip.text,p,d.isLumen)
                                }
                            } else CardPanel(Modifier.widthIn(max=485.dp),
                                background=if(tip.error) p.errorBackground else palette.panel,
                                border=if(tip.error) p.red else palette.line) {
                                Text(tip.text,Modifier.padding(7.dp),fontFamily=codeFont,
                                    color=if(tip.error) p.errorText else p.fg,maxLines=14)
                            }
                        }
                    }
                    context?.let { at ->
                        Box(Modifier.offset { at }.size(0.dp)) {
                            MenuList({context=null}) {
                                val clip=java.awt.Toolkit.getDefaultToolkit().systemClipboard
                                fun copySelection(cut:Boolean) {
                                    val selection=d.value.selection
                                    if(!selection.collapsed) try {
                                        val text=d.text.substring(selection.min,selection.max)
                                        clip.setContents(java.awt.datatransfer.StringSelection(text),null)
                                        if(cut) d.replace("")
                                    } catch(_:IllegalStateException) { w.status="Clipboard is busy" }
                                    context=null
                                }
                                if(!d.value.selection.collapsed) command("Cut","Ctrl+X") { copySelection(true) }
                                command("Copy","Ctrl+C") { copySelection(false) }
                                command("Paste","Ctrl+V") { runCatching { d.replace(clip.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as String) };context=null }
                                command("Select all","Ctrl+A") { d.jump(0,d.text.length);context=null }
                                separator()
                                command("Toggle bookmark","F2") { d.bookmark();context=null }
                                if(d.language.isNotEmpty()) command("Go to definition","F12") { w.navigate(d);context=null }
                                if(!secondary) {
                                    command("Open CodeSnap") { w.preview(Extra.Snap);context=null }
                                    if(d.isLumen) command("Show C++ for line") { w.preview(Extra.Cpp);context=null }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
