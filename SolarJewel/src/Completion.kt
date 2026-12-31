@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import org.jetbrains.jewel.ui.component.Text

private val tips=listOf(
    "Enter inserts, Tab replaces",
    "↑ and ↓ to select",
    "PgUp / PgDn to skip rows",
    "Esc to close",
    "Ctrl+Space to suggest"
)

private val detailGap=16.dp

// Keep the menu in the editor layer so its position follows scrolling, folding
// and inlay hints, without taking text input away from the editor.
@Composable fun CompletionHost(
    w:Workspace,d:Document,active:Boolean,layout:TextLayoutResult?,display:Display,
    gutter:Dp,cellWidth:Float,x:ScrollState,y:ScrollState,zoom:Float,targetSize:Int,content:@Composable ()->Unit
) {
    Box(Modifier.fillMaxSize()) {
        content()
        if(!active || d.proposals.isEmpty() || layout==null || layout.layoutInput.text.text!=display.annotated.text) return@Box
        val opts=w.prefs
        val caret=layout.getCursorRect(display.originalToTransformed(d.value.selection.end))
        val start=layout.getCursorRect(display.originalToTransformed(d.prefixStart()))
        val anchor=if(start.top==caret.top) start.left else caret.left
        val density=LocalDensity.current
        val left=gutter+with(density){ ((anchor-x.value)*zoom).toDp() }
        val top=7.dp+with(density){ ((caret.top-y.value)*zoom).toDp() }
        val bottom=7.dp+with(density){ ((caret.bottom-y.value)*zoom).toDp() }
        val fontSize=targetSize.coerceIn(11,24)
        val cell=with(density) { (cellWidth*zoom*fontSize/targetSize).toDp() }
        val indent=if(opts.completionIcons) 34.dp else 12.dp
        // Use the entire result set so scrolling the list never changes its width.
        val widest=d.proposals.maxOf { item ->
            val label=cell*(item.name.length+item.suffix.length)
            if(opts.completionDetails && item.detail.isNotBlank()) label+detailGap+cell*item.detail.length else label
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if(bottom<0.dp || top>maxHeight || maxWidth<80.dp) return@BoxWithConstraints
            val rowHeight=(fontSize+11).dp
            val width=minOf(maxWidth-12.dp,(indent+widest+20.dp).coerceIn(256.dp,540.dp))
            val below=maxHeight-bottom-6.dp
            val above=top-6.dp
            val desired=minOf(7,d.proposals.size)
            val footer=29.dp
            val up=below<rowHeight*desired+footer+8.dp && above>below
            val room=if(up) above else below
            val showFooter=room>=rowHeight+footer+8.dp
            val reserved=if(showFooter) footer else 0.dp
            val count=((room-reserved-8.dp)/rowHeight).toInt().coerceIn(1,desired)
            val height=rowHeight*count+reserved+8.dp
            val dx=(left-indent).coerceIn(6.dp,maxOf(6.dp,maxWidth-width-6.dp))
            val dy=(if(up) top-height-2.dp else bottom+2.dp).coerceIn(0.dp,maxOf(0.dp,maxHeight-height))
            Column(Modifier.offset(dx,dy)
                .width(width).testTag("completion-popup").popupSurface(palette.panel,palette.line)) {
                CompletionRows(d,opts,fontSize,rowHeight,count,width-indent-16.dp,cell)
                if(showFooter) CompletionFooter(opts,width,footer,d.includePrefix()!=null)
            }
            val selected=d.proposals.getOrNull(d.chosen)
            if(opts.lsp && opts.completionDocs && selected!=null && (selected.documentation!=null || selected.resolveItem!=null)) {
                CompletionDocs(w,d,selected,dx,dy,width,height,top,bottom,up)
            }
        }
    }
}

@Composable private fun BoxWithConstraintsScope.CompletionDocs(
    w:Workspace,d:Document,item:Suggestion,x:Dp,y:Dp,width:Dp,height:Dp,top:Dp,bottom:Dp,up:Boolean
) {
    val root=w.dir
    val cache=remember(d,root,d.path,d.revision,d.suggestAt) { mutableMapOf<Suggestion,HoverTip>() }
    // Key the whole state so an old reply is never shown under a different selection.
    val tip=key(d,root,d.path,d.revision,d.suggestAt,item) {
        val doc by produceState(item.documentation ?: cache[item]) {
            if(value==null) w.service(d).documentation(d,root,item)?.let {
                cache[item]=it
                value=it
            }
        }
        doc
    } ?: return

    val gap=6.dp
    val right=maxWidth-x-width-gap*2
    val left=x-gap*2
    val side=maxOf(left,right)>=210.dp
    val onRight=right>=minOf(320.dp,left)
    val cardWidth=minOf(380.dp,if(!side) maxWidth-gap*2 else if(onRight) right else left)
    val dx=when {
        !side -> x.coerceAtMost(maxWidth-cardWidth-gap)
        onRight -> x+width+gap
        else -> x-gap-cardWidth
    }
    // A narrow split can still show docs above or below the list without covering the typed line.
    val above=minOf(y,top)-gap
    val below=maxOf(y+height,bottom)+gap
    val anchorBottom=if(side) up else above>maxHeight-below
    val edge=when {
        !side -> if(anchorBottom) above else below
        anchorBottom -> maxOf(y+height,minOf(200.dp,maxHeight-gap))
        else -> minOf(y,maxOf(gap,maxHeight-200.dp))
    }
    val available=minOf(340.dp,(if(anchorBottom) edge else maxHeight-edge)-gap)
    if(available<55.dp) return
    Box(Modifier.offset(dx,if(anchorBottom) edge-available else edge).size(cardWidth,available),
        contentAlignment=if(anchorBottom) Alignment.BottomStart else Alignment.TopStart) {
        DocumentationCard(tip,palette,d.isLumen,Modifier.fillMaxWidth().testTag("completion-docs")
            .focusProperties { canFocus=false },selectable=false)
    }
}

@Composable private fun CompletionRows(d:Document,opts:Options,fontSize:Int,rowHeight:Dp,count:Int,available:Dp,cell:Dp) {
    val p=palette
    val items=d.proposals
    val prefix=d.prefix()
    val list=rememberLazyListState()
    LaunchedEffect(d.chosen,count,items) {
        val first=list.firstVisibleItemIndex
        when {
            d.chosen<first || d.chosen==first && list.firstVisibleItemScrollOffset>0 -> list.scrollToItem(d.chosen)
            d.chosen>=first+count -> list.scrollToItem(d.chosen-count+1)
        }
    }
    Box(Modifier.fillMaxWidth().padding(vertical=4.dp).height(rowHeight*count)) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal=5.dp),state=list) {
            itemsIndexed(items) { index,item ->
                val selected=index==d.chosen
                Row(Modifier.fillMaxWidth().height(rowHeight).clip(RoundedCornerShape(4.dp))
                    .background(if(selected) p.listHighlight else Color.Transparent)
                    .onPointerEvent(PointerEventType.Move) { d.chosen=index }
                    .completionClick { d.complete(item) }
                    .padding(start=7.dp,end=if(items.size>count) 11.dp else 6.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    if(opts.completionIcons) {
                        Box(Modifier.width(16.dp),contentAlignment=Alignment.Center) { CompletionIcon(item) }
                        Spacer(Modifier.width(6.dp))
                    }
                    val details=opts.completionDetails && item.detail.isNotBlank() && available>160.dp
                    val labelWidth=if(details) {
                        val space=available-detailGap
                        space-minOf(space*.44f,cell*item.detail.length+2.dp)
                    } else available.coerceAtLeast(0.dp)
                    val label=remember(item,prefix,p) {
                        buildAnnotatedString {
                            append(item.name)
                            if(item.match>=0 && prefix.isNotEmpty() && item.match+prefix.length<=length)
                                addStyle(SpanStyle(color=p.accent),item.match,item.match+prefix.length)
                            if(item.suffix.isNotEmpty()) withStyle(SpanStyle(color=p.muted)) { append(item.suffix) }
                        }
                    }
                    Text(label,Modifier.widthIn(max=labelWidth),
                        fontFamily=codeFont,fontSize=fontSize.sp,color=p.fg,
                        fontWeight=if(item.kind==14 || item.kind==1003) FontWeight.Bold else FontWeight.Normal,
                        maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                    if(details) {
                        Spacer(Modifier.width(detailGap))
                        Text(item.detail,Modifier.weight(1f),fontFamily=codeFont,fontSize=fontSize.sp,
                            color=p.muted,textAlign=androidx.compose.ui.text.style.TextAlign.End,
                            maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if(items.size>count) VerticalScrollbar(rememberScrollbarAdapter(list),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp))
    }
}

@Composable private fun CompletionIcon(item:Suggestion) {
    val p=palette
    val (letter,ink)=when(item.kind) {
        2,3,4 -> "ƒ" to p.style("function_name")
        5,6,10 -> "v" to p.terminal("blue")
        7,8,22,25 -> "T" to p.style("type")
        9 -> "N" to p.style("keyword")
        13,20 -> "E" to p.terminal("magenta")
        14,1003 -> return
        FILE_KIND -> { FileBadge(item.name);return }
        FOLDER_KIND -> { IconLine(Glyph.Folder);return }
        21 -> "C" to p.warn
        15,1000,1001,1002 -> "#" to p.green
        else -> return
    }
    Box(Modifier.size(13.dp).background(p.bg,RoundedCornerShape(2.dp))
        .border(1.dp,ink,RoundedCornerShape(2.dp)),contentAlignment=Alignment.Center) {
        Text(letter,fontFamily=codeFont,fontSize=10.sp,lineHeight=11.sp,fontWeight=FontWeight.Bold,color=ink)
    }
}

@Composable private fun Modifier.completionClick(action:()->Unit):Modifier =
    focusProperties { canFocus=false }.clickable(remember { MutableInteractionSource() },null,onClick=action)

@Composable private fun CompletionFooter(opts:Options,width:Dp,height:Dp,path:Boolean) {
    val p=palette
    var tip by remember { mutableIntStateOf(0) }
    var options by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(height).background(p.bg)
        .padding(start=12.dp,end=6.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            if(options) {
                Txt("Icons",Modifier.completionClick { opts.completionIcons=!opts.completionIcons },
                    if(opts.completionIcons) p.accent else p.muted,12)
                Txt("Details",Modifier.completionClick { opts.completionDetails=!opts.completionDetails },
                    if(opts.completionDetails) p.accent else p.muted,12)
            } else {
                Txt(if(path && tip==0) "Enter or Tab to select" else tips[tip],Modifier.weight(1f,fill=false),p.muted,12)
                if(width>215.dp) Txt("Next Tip",Modifier.completionClick { tip=(tip+1)%tips.size }
                    .pointerHoverIcon(PointerIcon.Hand),p.accent,12)
            }
        }
        Tool(Glyph.More,"Completion options",active=options,dim=22) {options=!options}
    }
}
