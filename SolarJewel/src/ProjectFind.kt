package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.jetbrains.jewel.ui.component.HorizontalSplitLayout
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.rememberSplitLayoutState
import java.io.File

private val binaryExtensions=setOf("exe","dll","pdb","obj","lib","zip","jar","jpg","jpeg","png","gif","ttf","woff","woff2","pyc","class")
private const val limit=1000
internal data class Hit(val file:File,val row:Int,val col:Int,val line:String)
private fun File.contents():String? {
    if(!isFile || length()>8_388_608) return null
    return runCatching {
        val raw=readBytes()
        if(0.toByte() in raw) return null
        raw.decodeToString(throwOnInvalidSequence=true).removePrefix("\uFEFF").replace("\r\n","\n").replace('\r','\n')
    }.getOrNull()
}

internal suspend fun searchProject(dir:File,q:String,buffers:Map<File,String>):List<Hit> = withContext(Dispatchers.IO) {
    val result=ArrayList<Hit>()
    if(q.isBlank()) return@withContext result
    val candidates=dir.walkTopDown().maxDepth(36).onEnter { it==dir || it.showInTree() }
        .filter { it.showInTree() && it.isFile }
        .filter { it.extension.lowercase() !in binaryExtensions }
    for(file in candidates) {
        ensureActive()
        val text=buffers[file] ?: file.contents() ?: continue
        for((row,line) in text.lineSequence().withIndex()) {
            if(row%256==0) ensureActive()
            var start=0
            while(true) {
                val pos=line.indexOf(q,start,ignoreCase=true)
                if(pos<0) break
                result.add(Hit(file,row,pos,line))
                if(result.size>=limit) return@withContext result
                start=pos+q.length
            }
        }
    }
    result
}

private fun highlight(line:String,col:Int,q:String,p:Palette,compact:Boolean):AnnotatedString {
    val left=if(compact) (col-18).coerceAtLeast(0) else (col-120).coerceAtLeast(0)
    val part=line.drop(left).take(q.length.coerceAtMost(400)+260)
    val index=col-left
    return buildAnnotatedString {
        if(left>0) append("…")
        val prefix=length
        append(colored(part,p))
        if(index>=0 && index+q.length<=part.length) {
            addStyle(SpanStyle(background=p.accent.copy(.27f)),prefix+index,prefix+index+q.length)
        }
    }
}

@Composable fun ProjectFind(w:Workspace) {
    val p=palette
    val q=w.projectQuery
    val dir=w.dir
    val focus=remember { FocusRequester() }
    val buffers=w.tabs.mapNotNull { doc -> doc.path?.let { it to doc.text } }.toMap()
    var hits by remember(dir,q) { mutableStateOf(emptyList<Hit>()) }
    var selected by remember(dir,q) { mutableStateOf(0) }
    var hidden by remember(dir,q) { mutableStateOf(setOf<File>()) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    val state=rememberLazyListState()
    val groups=remember(hits) { hits.withIndex().groupBy { it.value.file } }
    val hit=hits.getOrNull(selected)
    val split=rememberSplitLayoutState(.48f)
    LaunchedEffect(w.projectFocus) { focus.requestFocus() }
    LaunchedEffect(dir,q,buffers,refresh,w.refresh) {
        w.foundCount=0
        busy=q.isNotBlank()
        if(!busy) return@LaunchedEffect
        delay(190)
        hits=searchProject(dir,q,buffers)
        w.foundCount=hits.size
        selected=0
        state.scrollToItem(0)
        busy=false
    }
    fun open() {
        val h=hit ?: return
        w.open(h.file,h.row,h.col)
        w.doc?.takeIf { it.path==h.file }?.let {
            val pos=it.value.selection.min
            if(it.text.startsWith(q,pos,true)) it.jump(pos,pos+q.length)
        }
    }
    val scope=rememberCoroutineScope()
    fun move(delta:Int) {
        if(hits.isEmpty()) return
        selected=(selected+delta).mod(hits.size)
        val target=hits[selected]
        hidden=hidden-target.file
        var position=1
        for((file,group) in groups) {
            if(file==target.file) { position+=selected-group.first().index;break }
            position+=1+if(file in hidden)0 else group.size
        }
        scope.launch { state.scrollToItem(position) }
    }
    fun close() {w.bottom=null;w.doc?.focus++}
    Column(Modifier.fillMaxSize().onPreviewKeyEvent {
        if(it.type!=KeyEventType.KeyDown) false
        else when(it.key) {
            Key.Enter -> { open();true }
            Key.DirectionUp -> { move(-1);true }
            Key.DirectionDown -> { move(1);true }
            Key.Escape -> { close();true }
            else -> false
        }
    }) {
        Row(Modifier.fillMaxWidth().height(42.dp).padding(horizontal=10.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            Txt("Find",bold=true)
            Box(Modifier.weight(1f)) {
                Field(q,"Find in files",Modifier.widthIn(max=265.dp).fillMaxWidth().focusRequester(focus)) {w.projectQuery=it}
            }
            if(q.isNotBlank()) Txt(when {
                busy -> "Searching…"
                hits.size==limit -> "First $limit results"
                else -> hits.size.toString()+" in "+groups.size+" files"
            },c=p.muted,size=12)
            Tool(Glyph.Minus,"Hide Find",dim=25){close()}
        }
        HRule()
        Row(Modifier.weight(1f)) {
            Column(Modifier.padding(5.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Tool(Glyph.Refresh,"Search again",dim=26){refresh++}
                Tool(Glyph.Up,"Previous match",dim=26){move(-1)}
                Tool(Glyph.Down,"Next match",dim=26){move(1)}
                Tool(Glyph.Collapse,"Collapse or expand all",dim=26){hidden=if(hidden.isEmpty()) groups.keys else emptySet()}
            }
            VRule()
            if(hits.isEmpty()) {
                Txt(when {
                    q.isBlank() -> "Search text in project files"
                    busy -> "Searching…"
                    else -> "No matches in project files"
                },Modifier.padding(14.dp),p.muted)
            } else HorizontalSplitLayout(first={
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(Modifier.fillMaxSize().padding(horizontal=6.dp),state=state) {
                        for((file,group) in groups) {
                            item {
                                Row(Modifier.fillMaxWidth().height(27.dp).clip(RoundedCornerShape(4.dp)).pick {
                                    hidden=if(file in hidden) hidden-file else hidden+file
                                }.padding(horizontal=5.dp),verticalAlignment=Alignment.CenterVertically,
                                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    IconLine(if(file in hidden) Glyph.Arrow else Glyph.Down,p.muted,12)
                                    FileBadge(file.name)
                                    Txt(file.relativeTo(dir).invariantSeparatorsPath,Modifier.weight(1f,fill=false),p.accent)
                                    Txt(group.size.toString()+if(group.size==1)" result" else " results",c=p.muted,size=12)
                                }
                            }
                            if(file !in hidden) items(group) { (i,h) ->
                                Row(Modifier.fillMaxWidth().height(25.dp).clip(RoundedCornerShape(4.dp))
                                    .background(if(i==selected)p.active else Color.Transparent)
                                    .pick { selected=i }.padding(start=19.dp,end=4.dp),
                                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    Txt((h.row+1).toString().padStart(3),c=p.muted,size=12)
                                    Text(remember(h,q,p){highlight(h.line,h.col,q,p,true)},color=p.fg,
                                        fontSize=12.sp,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(state),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            },second={
                if(hit!=null) MatchPreview(hit,q,buffers[hit.file],w.prefs.colors,::open)
            },state=split,firstPaneMinWidth=140.dp,secondPaneMinWidth=135.dp)
        }
    }
}

@Composable private fun MatchPreview(hit:Hit,q:String,buffer:String?,scheme:Palette,open:()->Unit) {
    val first=(hit.row-4).coerceAtLeast(0)
    val lines by produceState(emptyList<String>(),hit,buffer) {
        value=withContext(Dispatchers.IO) {
            (buffer ?: hit.file.contents()).orEmpty().lineSequence().drop(first).take(32).toList()
        }
    }
    Column(Modifier.fillMaxSize()) {
        key(hit) {
            Column(Modifier.weight(1f).fillMaxWidth().background(scheme.bg).verticalScroll(rememberScrollState())) {
                for((i,s) in lines.withIndex()) {
                    val current=first+i==hit.row
                    Row(Modifier.fillMaxWidth().height(21.dp).background(if(current) scheme.active else scheme.bg)
                        .pick(action=open).padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text((first+i+1).toString(),Modifier.width(40.dp),color=scheme.muted,fontSize=12.sp,
                            fontFamily=codeFont,textAlign=TextAlign.End)
                        Spacer(Modifier.width(12.dp))
                        Text(remember(hit,q,s,scheme,current) {
                            if(current) highlight(s,hit.col,q,scheme,false) else colored(s.take(600),scheme)
                        },Modifier.horizontalScroll(rememberScrollState()),color=scheme.fg,fontSize=13.sp,fontFamily=codeFont,softWrap=false)
                    }
                }
            }
        }
        HRule()
        Row(Modifier.fillMaxWidth().height(36.dp).padding(horizontal=7.dp),verticalAlignment=Alignment.CenterVertically) {
            Txt("Preview",Modifier.background(palette.selection,RoundedCornerShape(5.dp)).padding(horizontal=9.dp,vertical=5.dp))
            Spacer(Modifier.width(8.dp))
            Txt(hit.file.name,Modifier.weight(1f),palette.muted,12)
            Txt("Open ↵",Modifier.clip(RoundedCornerShape(4.dp)).pick(action=open).padding(6.dp),palette.accent,12)
        }
    }
}
