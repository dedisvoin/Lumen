package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.strikethrough.*
import org.commonmark.ext.gfm.tables.*
import org.commonmark.node.*
import org.commonmark.node.Text as MarkdownText
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.jetbrains.jewel.ui.component.Text

private val parser by lazy {
    Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS)
        .extensions(listOf(TablesExtension.create(),StrikethroughExtension.create())).build()
}
private fun Node.children()=generateSequence(firstChild) { it.next }

private class Signature(val source:String):CustomNode() {
    val marks=lexical(source,signature=true)
}

private fun parseDocs(markdown:String,lumen:Boolean):List<Node> {
    val blocks=parser.parse(markdown).children().toList()
    if(!lumen) return blocks
    // Lumen wraps each overload in **...**. Read the original line so Markdown
    // cannot consume pointer stars, underscores or a generic [T](...) as a link.
    for(block in blocks) {
        if(block.previous!=null && block.previous !is ThematicBreak) continue
        if(block !is org.commonmark.node.Paragraph && block !is Heading) continue
        val span=block.sourceSpans.firstOrNull() ?: continue
        val line=markdown.substring(span.inputIndex,span.inputIndex+span.length).trimEnd()
        if(line.length<=4 || !line.startsWith("**") || !line.endsWith("**")) continue
        val source=line.substring(2,line.length-2)
        if(!isLumenSignature(source)) continue
        while(block.firstChild!=null && block.firstChild !is HardLineBreak && block.firstChild !is SoftLineBreak)
            block.firstChild.unlink()
        block.prependChild(Signature(source))
    }
    return blocks
}

private fun inlineText(parent:Node,font:FontFamily,p:Palette)=buildAnnotatedString {
    fun visit(node:Node,depth:Int) {
        if(depth>32) return
        when(node) {
            is Signature -> withStyle(SpanStyle(fontFamily=font,fontWeight=FontWeight.Bold)) {
                append(colored(node.source,p,node.marks))
            }
            is MarkdownText -> append(node.literal)
            is Code -> withStyle(SpanStyle(fontFamily=font,background=p.inlineCode,color=p.accent)) {
                append(node.literal)
            }
            is HardLineBreak -> append('\n')
            is SoftLineBreak -> append(' ')
            is HtmlInline -> if(node.literal.lowercase() in listOf("<br>","<br/>","<br />")) append('\n')
            else -> {
                val start=length
                node.children().forEach { visit(it,depth+1) }
                if(start==length) return
                val style=when(node) {
                    is StrongEmphasis -> SpanStyle(fontWeight=FontWeight.Bold)
                    is Emphasis -> SpanStyle(fontStyle=FontStyle.Italic)
                    is Strikethrough -> SpanStyle(textDecoration=TextDecoration.LineThrough)
                    is Link -> SpanStyle(color=p.accent,textDecoration=TextDecoration.Underline)
                    else -> null
                }
                if(style!=null) addStyle(style,start,length)
                if(node is Link && (node.destination.startsWith("https://") || node.destination.startsWith("http://")))
                    addLink(LinkAnnotation.Url(node.destination),start,length)
            }
        }
    }
    parent.children().forEach { visit(it,0) }
}

@Composable private fun Prose(node:Node,modifier:Modifier=Modifier,bold:Boolean=false) {
    val p=palette
    val font=codeFont
    val heading=node is Heading
    val signature=node.firstChild is StrongEmphasis && node.firstChild===node.lastChild
    Text(remember(node,font,p) { inlineText(node,font,p) },modifier,
        color=p.fg,fontSize=if(heading) 15.sp else 13.sp,lineHeight=if(heading) 21.sp else 19.sp,
        fontFamily=if(signature) font else FontFamily.Default,
        fontWeight=if(heading || bold) FontWeight.SemiBold else FontWeight.Normal)
}

@Composable private fun Example(source:String,scheme:Palette) {
    Text(remember(source,scheme) { colored(source.removeSuffix("\n"),scheme) },
        modifier=Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=8.dp),
        fontFamily=codeFont,color=scheme.fg,fontSize=13.sp,lineHeight=19.sp)
}

@Composable private fun DocBlock(node:Node,scheme:Palette,depth:Int=0) {
    if(depth>12) return
    when(node) {
        is Heading -> Column(verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Prose(node)
            if(node.level<=2) HRule()
        }
        is ThematicBreak -> HRule()
        is FencedCodeBlock -> Example(node.literal,scheme)
        is IndentedCodeBlock -> Example(node.literal,scheme)
        is BlockQuote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Spacer(Modifier.width(3.dp).fillMaxHeight().background(palette.accent))
            Column(Modifier.padding(start=9.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                node.children().forEach { DocBlock(it,scheme,depth+1) }
            }
        }
        is ListBlock -> Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            val start=(node as? OrderedList)?.markerStartNumber ?: 1
            node.children().forEachIndexed { index,item ->
                Row(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    Txt(if(node is OrderedList) (start+index).toString()+"." else "•",c=palette.muted)
                    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        item.children().forEach { DocBlock(it,scheme,depth+1) }
                    }
                }
            }
        }
        is TableBlock -> Column {
            node.children().forEach { group ->
                group.children().forEach { row ->
                    Row(Modifier.fillMaxWidth()) {
                        row.children().forEach { cell ->
                            Prose(cell,Modifier.weight(1f).padding(5.dp),bold=group is TableHead)
                        }
                    }
                    HRule()
                }
            }
        }
        is org.commonmark.node.Paragraph -> Prose(node)
        is HtmlBlock -> Text(node.literal.trim(),color=palette.fg,fontSize=13.sp)
    }
}

@Composable fun HoverDocs(markdown:String,scheme:Palette,lumen:Boolean) {
    DocumentationCard(HoverTip(markdown,HoverKind.Markdown),scheme,lumen,Modifier.widthIn(max=530.dp).testTag("hover-docs"))
}

@Composable internal fun DocumentationCard(tip:HoverTip,scheme:Palette,lumen:Boolean,modifier:Modifier,
                                           selectable:Boolean=true) = key(tip,lumen) {
    val blocks by produceState<List<Node>>(emptyList()) {
        value=withContext(Dispatchers.Default) {
            if(tip.kind==HoverKind.Markdown) parseDocs(tip.text,lumen)
            else listOf(org.commonmark.node.Paragraph().apply { appendChild(MarkdownText(tip.text)) })
        }
    }
    if(blocks.isNotEmpty()) CardPanel(modifier) {
        val scroll=rememberLazyListState()
        Box(Modifier.heightIn(max=360.dp)) {
            val body:@Composable ()->Unit={
                // Keep the popup under the pointer when the widest paragraph scrolls out.
                LazyColumn(modifier=if(blocks.size>1) Modifier.fillMaxWidth() else Modifier,
                    state=scroll,contentPadding=PaddingValues(horizontal=9.dp,vertical=7.dp),
                    verticalArrangement=Arrangement.spacedBy(9.dp)) {
                    items(blocks) { DocBlock(it,scheme) }
                }
            }
            if(selectable) SelectionContainer(content=body) else body()
            if(scroll.canScrollForward || scroll.canScrollBackward) Box(Modifier.matchParentSize()) {
                VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}
