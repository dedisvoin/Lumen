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
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.separator
import kotlin.math.round
import kotlin.math.roundToInt

// BasicTextField requests the focused caret again whenever its bounds change.
// The editor already handles explicit navigation, edits and selection changes.
@OptIn(ExperimentalFoundationApi::class)
private object EditorScroll : BringIntoViewSpec {
    override fun calculateScrollDistance(offset:Float,size:Float,containerSize:Float)=0f
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun CodeViewport(modifier:Modifier,content:@Composable BoxScope.()->Unit) {
    CompositionLocalProvider(LocalBringIntoViewSpec provides EditorScroll) {
        Box(modifier,propagateMinConstraints=true,content=content)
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

// Keep a text position, rather than a pixel count, across changes of line height
// and soft wrapping. Reuse the same offset throughout a zoom gesture to avoid drift.
private class TopLineAnchor {
    private var previous:TextLayoutResult?=null
    private var scale=1f
    private var offset=0
    private var fraction=0f
    private var anchoredY=-1
    private var extra=0
    var viewportHeight=0
    var pendingY:Int?=null

    fun contentHeight(result:TextLayoutResult?,zoom:Float,scroll:ScrollState,height:Int):Int {
        val old=previous
        val resized=zoom!=scale
        scale=zoom
        previous=result
        if(old==null || result==null || old.layoutInput.text.text!=result.layoutInput.text.text) {
            anchoredY=-1
            extra=0
        } else if(resized || old.layoutInput.style.fontSize!=result.layoutInput.style.fontSize ||
            old.layoutInput.style.lineHeight!=result.layoutInput.style.lineHeight ||
            old.layoutInput.constraints.maxWidth!=result.layoutInput.constraints.maxWidth) {
            val y=scroll.value
            if(y!=anchoredY) {
                val line=old.getLineForVerticalPosition(y.toFloat())
                offset=old.getLineStart(line)
                val top=old.getLineTop(line)
                fraction=((y-top)/(old.getLineBottom(line)-top).coerceAtLeast(1f)).coerceIn(0f,1f)
            }
            val line=result.getLineForOffset(offset)
            val top=result.getLineTop(line)
            val bottom=result.getLineBottom(line)
            anchoredY=(top+fraction*(bottom-top)).roundToInt()
                .coerceIn(kotlin.math.ceil(top).toInt(),kotlin.math.ceil(bottom).toInt()-1)
            pendingY=anchoredY
            // At EOF the newly visible space belongs below the last line.
            extra=(anchoredY+viewportHeight-height).coerceAtLeast(0)
        }
        return height+extra
    }
}

// Compute the new scroll range before verticalScroll clamps its value, then
// correct the offset after measurement and before the first frame is placed.
private fun Modifier.anchoredScroll(y:ScrollState,anchor:TopLineAnchor,zoom:Float,
                                    textLayout:()->TextLayoutResult?)=layout { measurable,constraints ->
    anchor.viewportHeight=constraints.maxHeight
    val child=measurable.measure(constraints)
    anchor.pendingY?.let { target ->
        anchor.pendingY=null
        if(target!=y.value) y.dispatchRawDelta((target-y.value).toFloat())
    }
    layout(child.width,child.height) { child.place(0,0) }
}.verticalScroll(y).layout { measurable,constraints ->
    val child=measurable.measure(constraints)
    val height=anchor.contentHeight(textLayout(),zoom,y,child.height)
    layout(child.width,height) { child.place(0,0) }
}

// Intercept Ctrl+wheel before the nested vertical and horizontal scroll handlers.
fun Modifier.codeZoom(opts:Options,local:MutableIntState?=null)=onPointerEvent(PointerEventType.Scroll,PointerEventPass.Initial) { event ->
    if(!opts.wheelZoom || !event.keyboardModifiers.isCtrlPressed) return@onPointerEvent
    val wheel=event.changes.firstOrNull { !it.isConsumed && it.scrollDelta.y!=0f } ?: return@onPointerEvent
    val step=if(wheel.scrollDelta.y<0f) 1 else -1
    if(opts.zoomAll || local==null) opts.zoomBy(step)
    else local.intValue=(local.intValue+step).coerceIn(8,36)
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
private fun DrawScope.drawCodeLines(result:TextLayoutResult,display:Display,style:TextStyle,
                                    measurer:TextMeasurer,first:Int,last:Int) {
    val text=display.annotated.text
    val from=text.lastIndexOf('\n',result.getLineStart(first)-1)+1
    val limit=result.getLineEnd(last)
    val end=if(limit>from && text[limit-1]=='\n') limit-1
        else text.indexOf('\n',limit).let { if(it<0) text.length else it }
    val block=display.section(from,end)
    val constraints=Constraints(maxWidth=result.layoutInput.constraints.maxWidth)
    var start=from
    while(start<end) {
        val stop=text.indexOf('\n',start).let { if(it<0) end else minOf(it,end) }
        if(stop>start) {
            val row=block.subSequence(start-from,stop-from)
            val line=measurer.measure(row,style,constraints=constraints)
            // A standalone paragraph can have different leading from a line in
            // the field. Keep its glyphs on the field's baseline, including inlays.
            val top=result.getLineBaseline(result.getLineForOffset(start))-line.firstBaseline
            drawText(line,topLeft=Offset(0f,top))
        }
        start=stop+1
    }
}

// Draw in the same coordinate system as the glyphs. The viewport applies
// scrolling and zoom exactly once, without changing text layout or caret offsets.
private fun DrawScope.drawLenses(layout:TextLayoutResult,display:Display,p:Palette,style:TextStyle,
                                 measurer:TextMeasurer,first:Int,last:Int,right:Float,wrap:Boolean) {
    if(display.lenses.isEmpty()) return
    val text=display.annotated.text
    var start=layout.getLineStart(first)
    if(wrap) start=text.lastIndexOf('\n',start-1)+1
    val ratio=.82f
    for(line in first..last) {
        val offset=layout.getLineStart(line)
        if(!wrap || offset==0 || text[offset-1]=='\n') start=offset
        val issues=display.lenses[start] ?: continue
        val top=layout.getLineTop(line)
        val bottom=layout.getLineBottom(line)
        val tint=if(issues.first().warning) p.warn else p.red
        drawRect(tint.copy(alpha=.11f),Offset(0f,top),Size(size.width,bottom-top))

        // Only the last visual fragment has room after the logical line.
        if(wrap && line+1<layout.lineCount && text.getOrNull(layout.getLineStart(line+1)-1)!='\n') continue
        var left=layout.getLineRight(line)+style.fontSize.toPx()
        val gap=12.dp.toPx()
        val limit=right-if(line==first) 48.dp.toPx() else gap
        val center=(top+bottom)*.5f
        val baseline=center+(layout.getLineBaseline(line)-center)*ratio
        for((index,issue) in issues.withIndex()) {
            val remaining=issues.size-index
            val width=((limit-left-gap*(remaining-1))/remaining).toInt()
            if(width<style.fontSize.toPx()) break
            val message=issue.message.trimStart().substringBefore('\n').trimEnd().take(240)
            val label=measurer.measure(message,
                TextStyle(fontFamily=style.fontFamily,fontSize=style.fontSize*ratio),
                maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                constraints=Constraints(maxWidth=width))
            drawText(label,color=(if(issue.warning) p.warn else p.red).copy(.9f),
                topLeft=Offset(left,baseline-label.firstBaseline))
            left+=label.size.width+gap
        }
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
            else -> visitDefinition(d,offset,dest)
        }
    }
}

private fun Workspace.handle(d:Document,e:KeyEvent):Boolean {
    // Compose Desktop maps AWT KEY_TYPED (the character after keyboard layout
    // and modifiers) to Unknown. Keep paste, IME composition and key presses separate.
    if(e.type==KeyEventType.Unknown) {
        return prefs.autoPairs && d.value.composition==null && !e.isMetaPressed &&
            (!e.isCtrlPressed || e.isAltPressed) && d.typePair(e.utf16CodePoint.toChar())
    }
    if(e.type!=KeyEventType.KeyDown) return false
    val has=d.proposals.isNotEmpty()
    when {
        e.key==Key.Backspace && prefs.autoPairs && !e.isCtrlPressed && !e.isAltPressed &&
            !e.isMetaPressed && d.value.composition==null -> return d.eraseEmptyPair()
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
            if(e.isShiftPressed || !d.value.selection.collapsed) d.indentLines(prefs.tabSize,e.isShiftPressed)
            else d.replace(spaces)
        }
        (e.key==Key.Enter || e.key==Key.NumPadEnter) && prefs.indent -> d.insertIndentedLine(prefs.tabSize)
        e.isCtrlPressed && e.key==Key.Slash -> d.toggleComments()
        e.isCtrlPressed && e.key==Key.Z -> d.history(!e.isShiftPressed)
        e.isCtrlPressed && e.key==Key.Y -> d.history(false)
        else -> return false
    }
    return true
}

// Moving a tab to another branch recreates its composable. The scroll state
// travels with the document, while a detached window gets an independent view.
internal class EditorViewState {
    private var sizeKey:Triple<Int,Int,Boolean>?=null
    private var zoomSize=mutableIntStateOf(0)
    fun fontSize(opts:Options):MutableIntState {
        val key=Triple(opts.size,opts.zoomGeneration,opts.zoomAll)
        if(sizeKey!=key) {
            sizeKey=key
            zoomSize=mutableIntStateOf(opts.size)
        }
        return zoomSize
    }
    val x=ScrollState(0)
    val y=ScrollState(0)
    var lastNavigation:Triple<Int,Int,Int>?=null
}

@Composable fun Editor(w:Workspace,d:Document,query:String="",detached:Boolean=false) = key(d) {
    val opts=w.prefs
    val server=opts.server(d.language)
    val p=opts.colors
    val focus=remember { FocusRequester() }
    val view=if(detached) remember { EditorViewState() } else d.view
    val y=view.y
    val x=view.x
    val density=LocalDensity.current
    val large=d.text.length>=50_000 || d.offsets.size>=1500
    val localSize=view.fontSize(opts)
    val targetSize=if(opts.zoomAll) opts.size else localSize.intValue
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val topLine=remember(d.revision,d.reveal,opts.wrap,d.collapsed) { TopLineAnchor() }
    val size=when {
        !large -> targetSize
        !opts.wrap -> opts.baseSize
        else -> {
            // Freeze the line breaks during a gesture, then reflow once around the first visible line.
            var measuredSize by remember { mutableIntStateOf(targetSize) }
            LaunchedEffect(targetSize) {
                if(measuredSize==targetSize) return@LaunchedEffect
                delay(180)
                measuredSize=targetSize
            }
            measuredSize
        }
    }
    val zoom=targetSize.toFloat()/size
    val height=opts.codeLineHeight(size)
    val lineHeight=with(density){height.sp.toPx()}
    var focused by remember { mutableStateOf(false) }
    var cursor by remember { mutableStateOf<Offset?>(null) }
    var tipAnchor by remember { mutableStateOf<Offset?>(null) }
    var overDocs by remember { mutableStateOf(false) }
    var context by remember { mutableStateOf<IntOffset?>(null) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val viewportHeight by remember { derivedStateOf { viewport.height } }
    val local=remember(d.revision) { d.syntax.get(d.text,d.offsets) }
    val folds=local.folds
    val byRow=remember(local) { folds.keys.associateBy { d.offsets.line(it) } }
    val analysis=d.analysis
    val marks=analysis.marks.ifEmpty { local.marks }
    val hints=if(server.hints) analysis.hints else emptyList()
    val projection=remember(d,d.revision,hints,d.collapsed) {
        TextProjection(d.text,d.offsets,hints,folds,d.collapsed)
    }
    val viewportColors=(large || d.isLumen) && d.value.composition==null
    val display=remember(projection,p,analysis,query,viewportColors,server.lens,opts.underline,d.language) {
        Display(d.text,p,d.offsets,if(server.lens) analysis else analysis.copy(issues=emptyList()),
            server.hints,folds,d.collapsed,query,viewportColors,marks,opts.underline && (d.language=="cpp" || d.language=="c"),
            projection,orderedMarks=d.isLumen || analysis.marks.isEmpty())
    }
    val visible=display.visibleRows
    val style=TextStyle(color=p.fg,fontFamily=codeFont,fontSize=size.sp,lineHeight=height.sp,
        lineHeightStyle=LineHeightStyle(LineHeightStyle.Alignment.Center,LineHeightStyle.Trim.None))
    val measurer=rememberTextMeasurer(cacheSize=if(viewportColors) 160 else 8)
    val cellWidth=remember(measurer,style) { measurer.measure("0",style).getBoundingBox(0).width }
    val digitWidth=maxOf(10.dp,with(density) { (cellWidth*zoom).toDp() })
    val margin=if(opts.foldMargin) 24.dp else 8.dp
    val gutter=margin+if(opts.lines) 18.dp+digitWidth*d.offsets.size.toString().length else 2.dp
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
    LaunchedEffect(d.focus,w.settings,w.active==null) {
        if(!detached && (w.settings || w.active==null) && focused) focusManager.clearFocus()
        else if(!detached && !w.settings && w.active===d && !w.search && !w.finder && w.terminal.focusTarget==null) focus.requestFocus()
    }
    LaunchedEffect(opts.foldMargin) { if(!opts.foldMargin) d.collapsed=emptySet() }
    LaunchedEffect(d.revision,d.path?.path,opts.lsp,w.serverGeneration,w.dir,server.checkDelay) {
        if(d.language=="lisp" && opts.lsp) {delay(server.checkDelay.toLong());w.checkLisp(d,false)}
    }
    LaunchedEffect(d.revision,d.path?.path,opts.lsp,server.hints,w.dir,w.serverGeneration) {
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
    val completing=d.proposals.isNotEmpty()
    LaunchedEffect(cursor,d.revision,server.hover,display,x.value,y.value,overDocs,ctrl,completing) {
        if(completing) { d.tip=null;return@LaunchedEffect }
        // Keep the popup stationary while the pointer crosses the gap to scroll or copy text.
        if(overDocs) return@LaunchedEffect
        if(d.tip?.kind==HoverKind.Markdown) delay(180)
        d.tip=null
        val pt=cursor ?: return@LaunchedEffect
        if(ctrl || !server.hover || d.language.isEmpty()) return@LaunchedEffect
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
        val tip=if(issue!=null) HoverTip(issue.message,if(issue.warning) HoverKind.Warning else HoverKind.Error)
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
    val navigation=Triple(d.revision,d.reveal,caretOffset)
    LaunchedEffect(navigation,layout,viewportHeight>0) {
        val result=layout ?: return@LaunchedEffect
        if(viewport.height<=0 || result.layoutInput.text!=display.fieldText) return@LaunchedEffect
        foldAnchor?.let { (offset,screenY) ->
            foldAnchor=null
            view.lastNavigation=navigation
            val line=result.getLineForOffset(display.originalToTransformed(offset))
            val target=result.getLineTop(line).roundToInt()-screenY
            if(target!=y.value) y.scrollTo(target)
            return@LaunchedEffect
        }
        if(view.lastNavigation==navigation) return@LaunchedEffect
        view.lastNavigation=navigation
        val r=result.getCursorRect(display.originalToTransformed(caretOffset))
        val h=viewport.height-lineHeight
        if(r.top<y.value+(if(stickyRow!=null) lineHeight else 0f) || r.bottom>y.value+h) y.scrollTo((r.top-h*.4f).toInt().coerceAtLeast(0))
        if(!opts.wrap && (r.left<x.value || r.right>x.value+viewport.width-36))
            x.scrollTo((r.left-viewport.width*.55f).toInt().coerceAtLeast(0))
    }
    CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(p.accent,p.selection)) {
        CompletionHost(w,d,focused && context==null,layout,display,gutter,cellWidth,x,y,zoom,targetSize) {
            Row(Modifier.fillMaxSize().codeZoom(opts,localSize).background(p.bg).padding(top=7.dp)) {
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
                                    if(mark) Box(Modifier.size(7.dp).background(p.accent,
                                        androidx.compose.foundation.shape.CircleShape))
                                }
                                Text((row+1).toString(),Modifier.weight(1f).clickable {
                                    if(mark)d.bookmarks.remove(row) else d.bookmarks.add(row)
                                },color=if(row==d.row)p.fg else p.muted,fontSize=(targetSize-1).sp,fontFamily=codeFont,
                                    textAlign=androidx.compose.ui.text.style.TextAlign.End)
                            }
                            val brace=if(opts.foldMargin) byRow[row] else null
                            Box(Modifier.width(margin).fillMaxHeight().then(if(brace!=null) Modifier.testTag("fold:"+row)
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
                            if(opts.lines) Text((stickyRow+1).toString(),Modifier.align(Alignment.CenterEnd).padding(end=margin),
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
                                if(wrapWidth>0) delay(120)
                                wrapWidth=width
                            }
                        }
                        Modifier.onSizeChanged { available=it.width }
                    } else Modifier
                    val frozen=if(opts.wrap && zoom!=1f) viewport else IntSize.Zero
                    val scale=if(large || opts.wrap) Modifier.zoomViewport(zoom,frozen,wrapWidth) else Modifier
                    val codeScroll=if(opts.wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(x)
                    CodeViewport(Modifier.fillMaxSize().then(resize).then(scale).onSizeChanged { viewport=it }
                        .anchoredScroll(y,topLine,zoom) { layout }.then(codeScroll)) {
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
                                    // Reparenting a Swing terminal briefly returns focus to Skia.
                                    // Only an explicit editor press may cancel that pending transfer.
                                    if(!detached && w.terminal.focusTarget==null) w.focusEditor(d)
                                }
                            }.onPreviewKeyEvent { w.handle(d,it) }
                                .pointerHoverIcon(if(link) PointerIcon.Hand else PointerIcon.Text,overrideDescendants=link)
                                .onPointerEvent(PointerEventType.Enter) { cursor=it.changes.first().position }
                                .onPointerEvent(PointerEventType.Move) { cursor=it.changes.first().position }
                                .onPointerEvent(PointerEventType.Exit) { cursor=null }
                                // Intercept navigation before BasicTextField changes the selection.
                                .onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) { event ->
                                    if(event.button==PointerButton.Primary) {
                                        if(!detached) w.focusEditor(d)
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
                                        val right=viewport.width.toFloat()+(if(opts.wrap) 0 else x.value)
                                        drawLenses(result,display,p,style,measurer,first,last,right,opts.wrap)
                                        val text=display.annotated.text
                                        for(line in first..last) {
                                            val start=result.getLineStart(line)
                                            val stop=result.getLineEnd(line)
                                            if(opts.whitespace) {
                                                val left=x.value.toFloat()
                                                val mid=(result.getLineTop(line)+result.getLineBottom(line))/2
                                                val a=maxOf(start,result.getOffsetForPosition(Offset(left,mid))-1)
                                                val b=minOf(stop,result.getOffsetForPosition(Offset(left+viewport.width/zoom,mid))+2)
                                                for(j in a until b) {
                                                    if(text[j]!=' ' && text[j]!='\t') continue
                                                    val box=result.getBoundingBox(j)
                                                    val ink=p.muted.copy(.52f)
                                                    if(text[j]==' ') drawCircle(ink,1.dp.toPx(),box.center)
                                                    else {
                                                        val tip=Offset(box.right-2,mid)
                                                        drawLine(ink,Offset(box.left+2,mid),tip)
                                                        drawLine(ink,tip,tip-Offset(3f,3f))
                                                        drawLine(ink,tip,tip-Offset(3f,-3f))
                                                    }
                                                }
                                            }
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
                                        if(viewportColors) {
                                            if(!d.value.selection.collapsed) drawContent()
                                            drawCodeLines(result,display,style,measurer,first,last)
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
                            Text(display.section(from,until),Modifier.offset {IntOffset((-x.value*zoom).roundToInt(),0)},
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
                    EditorScrollbars(opts,x,y)
                    val tip=d.tip
                    val pt=tipAnchor
                    if(d.proposals.isEmpty() && tip!=null && pt!=null && context==null) {
                        Popup(offset=IntOffset(((pt.x-x.value)*zoom).roundToInt(),((pt.y-y.value)*zoom).roundToInt()+22),
                            onDismissRequest={d.tip=null}) {
                            if(tip.kind==HoverKind.Markdown) {
                                DisposableEffect(Unit) { onDispose { overDocs=false } }
                                Box(Modifier.onPointerEvent(PointerEventType.Enter) { overDocs=true }
                                    .onPointerEvent(PointerEventType.Move,PointerEventPass.Initial) { overDocs=true }
                                    .onPointerEvent(PointerEventType.Exit) { overDocs=false }) {
                                    HoverDocs(tip.text,p,d.isLumen)
                                }
                            } else {
                                val colors=when(tip.kind) {
                                    HoverKind.Warning -> p.warningHover
                                    HoverKind.Error -> p.errorHover
                                    else -> p.plainHover
                                }
                                CardPanel(Modifier.widthIn(max=485.dp).testTag("hover-message"),
                                    background=colors.background,border=colors.border) {
                                    Text(tip.text,Modifier.padding(7.dp),fontFamily=codeFont,color=colors.text,maxLines=14)
                                }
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
                                command("Toggle bookmark",w.prefs.keyLabel("bookmarks.toggle")) { d.bookmark();context=null }
                                if(d.language.isNotEmpty()) command("Go to definition",w.prefs.keyLabel("view.goto_definition")) { w.navigate(d);context=null }
                                if(!detached) {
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

@Composable private fun BoxScope.EditorScrollbars(opts:Options,x:ScrollState,y:ScrollState) {
    var visible by remember { mutableStateOf(true) }
    var over by remember { mutableStateOf(false) }
    LaunchedEffect(opts.hideBars,opts.barDelay,over,opts.wrap) {
        visible=true
        if(!opts.hideBars || over) return@LaunchedEffect
        snapshotFlow { Triple(x.value,y.value,x.isScrollInProgress || y.isScrollInProgress) }.collectLatest {
            visible=true
            if(!it.third) { delay(opts.barDelay.toLong());visible=false }
        }
    }
    val opacity by androidx.compose.animation.core.animateFloatAsState(if(visible) 1f else 0f,
        androidx.compose.animation.core.tween(if(visible || !opts.fadeBars) 0 else 210))
    val bar=Modifier.onPointerEvent(PointerEventType.Enter) {over=true}
        .onPointerEvent(PointerEventType.Exit) {over=false}.graphicsLayer { alpha=opacity }
    VerticalScrollbar(rememberScrollbarAdapter(y),Modifier.align(Alignment.CenterEnd).fillMaxHeight().then(bar))
    if(!opts.wrap) HorizontalScrollbar(rememberScrollbarAdapter(x),Modifier.align(Alignment.BottomCenter).fillMaxWidth().then(bar))
}
