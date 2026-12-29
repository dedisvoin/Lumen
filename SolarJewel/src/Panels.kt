package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.jetbrains.jewel.ui.component.*
import org.jetbrains.skia.Image as SkImage
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import javax.swing.*

private fun Color.awt()=java.awt.Color(toArgb(),true)

fun snapshot(code:String,name:String,fontName:String,p:Palette,semantic:List<Mark> = emptyList()):ByteArray {
    val font=Font(fontName,Font.PLAIN,30)
    val sample=BufferedImage(1,1,BufferedImage.TYPE_INT_ARGB).createGraphics()
    val metrics=sample.getFontMetrics(font)
    val rows=code.replace("\t","    ").lines()
    val width=maxOf(790,(rows.maxOfOrNull { metrics.stringWidth(it) } ?: 0)+204)
    val lineHeight=metrics.height+10
    val height=rows.size*lineHeight+218
    sample.dispose()
    require(width in 1..8192 && height in 1..8192 && width.toLong()*height<24_000_000) { "Select a shorter snippet to export." }
    val image=BufferedImage(width,height,BufferedImage.TYPE_INT_RGB)
    val g=image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.paint=GradientPaint(0f,0f,p.accent.awt(),width.toFloat(),height.toFloat(),p.style("function_name").awt())
    g.fillRect(0,0,width,height)
    g.color=java.awt.Color(0,0,0,35)
    g.fillRoundRect(52,68,width-104,height-106,38,38)
    g.color=p.bg.awt()
    g.fillRoundRect(52,52,width-104,height-104,38,38)
    listOf(p.red,p.warn,p.green).forEachIndexed { i,c -> g.color=c.awt();g.fillOval(92+28*i,86,16,16) }
    g.color=p.muted.awt()
    g.font=Font("Segoe UI",Font.PLAIN,23)
    g.drawString(name.take(36),(width-g.fontMetrics.stringWidth(name.take(36)))/2,103)
    g.font=font
    val s=rows.joinToString("\n")
    val spans=if(semantic.isEmpty() || '\t' in code) lexical(s) else semantic
    var off=0
    var i=0
    rows.forEachIndexed { row,line ->
        val end=off+line.length
        var x=98
        while(off<end) {
            while(i<spans.size && spans[i].until<=off) i++
            val mark=spans.getOrNull(i)
            val inside=mark!=null && mark.from<=off
            val stop=minOf(end,if(inside) mark.until else mark?.from ?: end)
            val word=s.substring(off,stop)
            g.color=(if(inside) p.style(mark.kind) else p.fg).awt()
            g.drawString(word,x,163+lineHeight*row)
            x+=metrics.stringWidth(word)
            off=stop
        }
        off=end+1
    }
    g.dispose()
    return ByteArrayOutputStream().use { ImageIO.write(image,"png",it);it.toByteArray() }
}

@Composable fun SnapPane(w:Workspace,d:Document) {
    val p=w.prefs.colors
    val selection=d.value.selection
    val piece=if(selection.collapsed) "" else d.text.substring(selection.min,selection.max)
    var frame by remember { mutableStateOf<ByteArray?>(null) }
    var message by remember { mutableStateOf("") }
    val family=w.prefs.font
    val analysis=d.analysis
    LaunchedEffect(piece,p,family,d.name,selection,analysis) {
        frame=null
        message=""
        if(piece.isNotEmpty()) {
            delay(85)
            try { frame=withContext(Dispatchers.Default) {
                val spans=if(!d.isLumen) emptyList() else analysis.marks.mapNotNull { m ->
                    val a=maxOf(m.from,selection.min)
                    val b=minOf(m.until,selection.max)
                    if(a<b) Mark(a-selection.min,b-selection.min,m.kind) else null
                }
                snapshot(piece,d.name,family,p,spans)
            } }
            catch(e:IllegalArgumentException) { message=e.message.orEmpty() }
        }
    }
    Column(Modifier.fillMaxSize().padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
            val data=frame
            if(data!=null) {
                val bitmap=remember(data) { SkImage.makeFromEncoded(data).toComposeImageBitmap() }
                Image(bitmap,"CodeSnap preview",Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
            } else Txt(message.ifEmpty { if(piece.isEmpty()) "Select code in the editor" else "Rendering…" },c=p.muted)
        }
        DefaultButton(enabled=frame!=null,onClick={
            val png=frame ?: return@DefaultButton
            val chooser=JFileChooser(w.dir)
            chooser.selectedFile=w.dir.resolve(d.name.substringBeforeLast('.')+".png")
            if(chooser.showSaveDialog(w.parent)==JFileChooser.APPROVE_OPTION) {
                val path=chooser.selectedFile
                val dest=if(path.extension.equals("png",true)) path else File(path.path+".png")
                if(!dest.exists() || JOptionPane.showConfirmDialog(w.parent,"Replace "+dest.name+"?","CodeSnap",
                    JOptionPane.YES_NO_OPTION)==JOptionPane.YES_OPTION) {
                    w.status=runCatching { dest.writeBytes(png);"Saved "+dest.name }.getOrElse { it.message.orEmpty() }
                }
            }
        }) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                IconLine(Glyph.Camera,palette.onAccent)
                Text("Save PNG")
            }
        }
    }
}

@Composable fun CppPane(w:Workspace,d:Document) {
    val p=w.prefs.colors
    val style=TextStyle(fontFamily=codeFont,fontSize=w.prefs.size.sp,
        lineHeight=(w.prefs.size+4+w.prefs.spacing).sp)
    var data by remember(d) { mutableStateOf<Cpp?>(null) }
    var error by remember(d) { mutableStateOf("") }
    LaunchedEffect(d,d.revision,w.dir) {
        data=null
        error=""
        delay(300)
        try { data=translate(w.prefs.compiler,w.dir,d.text) }
        catch(e:CancellationException) { throw e }
        catch(e:Exception) { error=e.message.orEmpty() }
    }
    val cpp=data
    if(cpp==null) {
        SelectionContainer { Text(error.ifBlank { "Generating C++…" },Modifier.padding(14.dp).verticalScroll(rememberScrollState()),
            color=if(error.isBlank())p.muted else p.red,fontSize=13.sp) }
        return
    }
    val rows=remember(cpp) { cpp.code.lines() }
    val selected=cpp.match(d.row)
    val state=rememberLazyListState()
    LaunchedEffect(selected) { if(selected!=null) state.scrollToItem(maxOf(0,selected[2]-4)) }
    val horizontal=rememberScrollState()
    val measurer=rememberTextMeasurer()
    val digits=rows.size.toString().length
    val numberWidth=remember(measurer,style,digits) { measurer.measure("0".repeat(digits),style).size.width }
    val gutter=maxOf(55.dp,with(LocalDensity.current) { numberWidth.toDp() }+20.dp)
    Box(Modifier.fillMaxSize().testTag("cpp-preview").codeZoom(w.prefs)) {
        SelectionContainer(Modifier.background(p.bg)) {
            LazyColumn(Modifier.fillMaxSize().horizontalScroll(horizontal),state=state) {
                itemsIndexed(rows) { i,s ->
                    val hit=selected!=null && i in selected[2]..selected[3]
                    Row(Modifier.background(if(hit)p.accent.copy(.14f) else Color.Transparent)) {
                        Text((i+1).toString(),Modifier.width(gutter).alignByBaseline().clickable {
                            cpp.spans.filter { i in it[2]..it[3] }.minByOrNull { it[3]-it[2] }?.let { d.goto(it[0]) }
                        }.padding(horizontal=10.dp),color=if(hit)p.accent else p.muted,style=style,
                            textAlign=TextAlign.End,softWrap=false,maxLines=1)
                        Text(remember(s,p) { colored(s,p) },Modifier.alignByBaseline(),color=p.fg,
                            style=style,softWrap=false)
                    }
                }
            }
        }
        androidx.compose.foundation.VerticalScrollbar(rememberScrollbarAdapter(state),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        androidx.compose.foundation.HorizontalScrollbar(rememberScrollbarAdapter(horizontal),Modifier.align(Alignment.BottomCenter).fillMaxWidth())
    }
}

@Composable fun SideEditor(w:Workspace,d:Document,mode:Extra,drag:TabDrag) {
    Column(Modifier.fillMaxSize().background(palette.bg)) {
        if(mode==Extra.Split) Tabs(w,drag,secondary=true)
        else Row(Modifier.fillMaxWidth().height(41.dp).background(palette.bg).padding(horizontal=10.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            IconLine(if(mode==Extra.Cpp) Glyph.Code else Glyph.Camera,palette.accent)
            Txt(if(mode==Extra.Cpp) "C++ preview" else "CodeSnap",bold=true)
            Txt(d.name,c=palette.muted,size=12)
            Spacer(Modifier.weight(1f))
            Tool(Glyph.Close,"Close panel",dim=25) { w.closeSide() }
        }
        HRule()
        when(mode) {
            Extra.Cpp -> CppPane(w,d)
            Extra.Snap -> SnapPane(w,d)
            Extra.Split -> if(w.settingsInSide) Preferences(w) else w.secondary?.let { Editor(w,it,secondary=true) }
        }
    }
}

@Composable fun BottomPanel(w:Workspace,mode:Bottom) {
    val p=palette
    if(mode==Bottom.Find) { ProjectFind(w);return }
    val console=if(mode==Bottom.Terminal)w.terminal else w.output
    Column(Modifier.fillMaxSize().background(p.bg)) {
        Row(Modifier.height(38.dp).fillMaxWidth().padding(horizontal=8.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
            Txt(if(mode==Bottom.Output)"Run" else mode.name,Modifier.padding(horizontal=6.dp),bold=true)
            Txt(when(mode) {
                Bottom.Output -> "Console"
                Bottom.Problems -> w.active?.name ?: "Current file"
                else -> "Local"
            },Modifier.clip(RoundedCornerShape(5.dp)).background(p.selection).padding(horizontal=10.dp,vertical=5.dp))
            Spacer(Modifier.weight(1f))
            if(mode!=Bottom.Problems) {
                if(console.running) Tool(Glyph.Stop,"Stop",color=p.red){console.stop()}
                if(mode==Bottom.Terminal) Tool(Glyph.Refresh,"Restart shell"){console.start(listOf("cmd.exe","/D","/Q"),w.dir)}
                Tool(Glyph.Clear,"Clear output"){console.text=""}
            }
            Tool(Glyph.Minus,"Hide tool window"){w.bottom=null;w.doc?.focus++}
        }
        HRule()
        if(mode==Bottom.Problems) {
            val problems=w.active?.analysis?.issues.orEmpty()
            if(problems.isEmpty()) Txt("No problems in the active file",Modifier.padding(14.dp),p.muted)
            LazyColumn {
                items(problems) { issue ->
                    Row(Modifier.fillMaxWidth().pick { w.active?.goto(issue.row,issue.col) }.padding(9.dp),
                        horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        IconLine(Glyph.Alert,if(issue.warning)p.warn else p.red,15)
                        Txt((issue.row+1).toString()+":"+(issue.col+1),c=p.muted)
                        Text(issue.message,color=p.fg)
                    }
                }
            }
        } else {
            val y=rememberScrollState()
            LaunchedEffect(console.text,y.maxValue) { y.scrollTo(y.maxValue) }
            SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(y).padding(horizontal=14.dp,vertical=6.dp)) {
                Text(console.text.ifEmpty { "No output yet" },color=p.fg,fontFamily=codeFont,fontSize=14.sp)
            }
            if(console.running) {
                var input by remember(console) { mutableStateOf("") }
                Field(input,"Send input  ↵",Modifier.fillMaxWidth().padding(6.dp).onPreviewKeyEvent {
                    if(it.key==Key.Enter && it.type==KeyEventType.KeyDown) { console.input(input);input="";true } else false
                }) { input=it }
            }
        }
    }
}
