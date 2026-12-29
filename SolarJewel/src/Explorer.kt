package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.jetbrains.jewel.foundation.lazy.tree.*
import org.jetbrains.jewel.foundation.lazy.SelectionMode
import androidx.compose.foundation.shape.CornerSize
import java.io.File
import java.nio.file.Files

private val ignored=setOf(".git",".gradle",".idea","node_modules","__pycache__",".pytest_cache","build","build_input",".venv")
internal fun File.showInTree()=name !in ignored && !name.startsWith(".__sem_") && !Files.isSymbolicLink(toPath())
private data class Entry(val f:File,val folder:Boolean)
private fun listing(dir:File,open:Set<File>):List<Entry> = buildList {
    fun addDir(folder:File,depth:Int) {
        folder.listFiles().orEmpty().filter { it.showInTree() }.map { Entry(it,it.isDirectory) }
            .sortedWith(compareBy<Entry>({ !it.folder },{ it.f.name.lowercase() })).forEach {
                add(it)
                if(it.folder && it.f in open && depth<50) addDir(it.f,depth+1)
            }
    }
    addDir(dir,0)
}

@Composable fun ProjectPanel(w:Workspace,drawer:Drawer) {
    val p=palette
    val list=rememberLazyListState()
    val treeState=key(w.dir) {
        rememberTreeState(list,org.jetbrains.jewel.foundation.lazy.SelectableLazyListState(list,SelectionMode.Single))
    }
    val expanded=treeState.openNodes.filterIsInstance<File>().toSet()
    val entries by produceState(emptyList<Entry>(),expanded,w.dir,w.refresh) {
        val dir=w.dir
        value=withContext(Dispatchers.IO) { listing(dir,expanded) }
    }
    val tree=remember(entries,w.dir) {
        val children=entries.groupBy { it.f.parentFile }
        fun TreeGeneratorScope<Entry>.fill(parent:File) {
            for(e in children[parent].orEmpty()) {
                if(e.folder) addNode(e,e.f){ fill(e.f) }
                else addLeaf(e,e.f)
            }
        }
        buildTree<Entry> { fill(w.dir) }
    }
    LaunchedEffect(w.doc?.path,treeState) {
        treeState.selectedKeys=setOfNotNull(w.doc?.path)
    }
    Column(Modifier.fillMaxSize().background(p.bg)) {
        Row(Modifier.height(41.dp).padding(horizontal=11.dp),verticalAlignment=Alignment.CenterVertically) {
            Txt(when(drawer){Drawer.Files->"Project";Drawer.Symbols->"Structure";else->drawer.name},Modifier.weight(1f),bold=true)
            if(drawer==Drawer.Files) {
                Tool(Glyph.Collapse,"Collapse all",dim=25){treeState.openNodes=emptySet()}
                Tool(Glyph.Plus,"New file",dim=25) { w.newFile() }
                var more by remember { mutableStateOf(false) }
                Box {
                    Tool(Glyph.More,"Project actions",dim=25) { more=true }
                    if(more) MenuList({more=false}) {
                        command("Open folder…","Ctrl+Shift+O"){more=false;w.pickDir()}
                        command("Refresh"){more=false;w.refresh++}
                    }
                }
            }
            Tool(Glyph.Minus,"Hide tool window",dim=25){w.toggle(drawer)}
        }
        HRule()
        when(drawer) {
            Drawer.Files -> {
                var rootOpen by remember(w.dir) { mutableStateOf(true) }
                Row(Modifier.fillMaxWidth().padding(horizontal=6.dp,vertical=4.dp)
                    .height(28.dp).clip(RoundedCornerShape(5.dp)).background(p.active)
                    .pick {rootOpen=!rootOpen}.padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                    IconLine(if(rootOpen) Glyph.Down else Glyph.Arrow,p.muted,12)
                    IconLine(Glyph.Root)
                    Txt(w.dir.name.ifBlank { w.dir.path },bold=true)
                }
                if(!rootOpen) return@Column
                Box {
                    BasicLazyTree(tree=tree,treeState=treeState,selectionMode=SelectionMode.Single,
                        modifier=Modifier.fillMaxSize().onPreviewKeyEvent {
                            if(it.key==Key.Enter && it.type==KeyEventType.KeyDown) {
                                val file=treeState.selectedKeys.firstOrNull() as? File ?: return@onPreviewKeyEvent false
                                if(file.isDirectory) treeState.toggleNode(file) else w.open(file)
                                true
                            } else false
                        },
                        onElementClick={ if(!it.data.folder) w.open(it.data.f) },
                        onElementDoubleClick={ if(!it.data.folder) w.open(it.data.f) },
                        onSelectionChange={},elementBackgroundFocused=androidx.compose.ui.graphics.Color.Transparent,
                        elementBackgroundSelectedFocused=p.selection,elementBackgroundSelected=p.active,
                        indentSize=16.dp,elementBackgroundCornerSize=CornerSize(5.dp),
                        elementPadding=PaddingValues(horizontal=6.dp),elementContentPadding=PaddingValues(start=18.dp,end=6.dp),
                        elementMinHeight=27.dp,chevronContentGap=4.dp,
                        chevronContent={ IconLine(if(it.isExpanded) Glyph.Down else Glyph.Arrow,p.muted,14) }) { node ->
                        val file=node.data.f
                        Row(Modifier.fillMaxWidth().padding(start=if(node.data.folder)0.dp else 18.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                            if(node.data.folder) IconLine(Glyph.Folder) else FileBadge(file.name)
                            Txt(file.name,c=if(w.doc?.path==file && !w.settings)p.accent else p.fg)
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(list),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
            Drawer.Bookmarks -> LazyColumn {
                if(w.tabs.none { it.bookmarks.isNotEmpty() }) item { Txt("F2  ·  Toggle bookmark",Modifier.padding(14.dp),p.muted) }
                for(d in w.tabs) items(d.bookmarks.sorted()) { row ->
                    Option(d.name+"   ·   "+(row+1)) { w.show(d);d.goto(row) }
                }
            }
            Drawer.Symbols -> w.doc?.let { d ->
                val symbols=remember(d,d.revision) {
                    Regex("""(?m)(?:^|\s)(fn|struct|namespace|enum|#macro)\b(?:\[[^]\n]*])?\s+(\w+)""")
                        .findAll(d.text).map { it.groupValues[1]+"  "+it.groupValues[2] to it.groups[2]!!.range.first }.toList()
                }
                LazyColumn { items(symbols) { (name,index) -> Option(name,(d.offsets.line(index)+1).toString()) { d.jump(index) } } }
            }
        }
    }
}

@Composable fun QuickOpen(w:Workspace) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(0) }
    val request=remember { FocusRequester() }
    val files by produceState(emptyList<File>(),w.dir) {
        val root=w.dir
        value=withContext(Dispatchers.IO) {
            root.walkTopDown().maxDepth(36).onEnter { it==root || it.showInTree() }
                .filter { it.isFile && it.showInTree() && it.extension !in listOf("exe","dll","pdb","png","jpg","pyc") }
                .take(25000).toList()
        }
    }
    val matches=remember(files,query) {
        files.filter { it.relativeTo(w.dir).path.contains(query,true) }
            .sortedBy { !it.name.startsWith(query,true) }.take(10)
    }
    LaunchedEffect(Unit) { request.requestFocus() }
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(.35f))
        .clickable(interactionSource=null,indication=null) {w.finder=false},contentAlignment=Alignment.TopCenter) {
        CardPanel(Modifier.padding(top=60.dp).width(575.dp)) {
            Field(query,"Go to file",Modifier.fillMaxWidth().focusRequester(request).onPreviewKeyEvent {
                if(it.type!=KeyEventType.KeyDown) false
                else when(it.key) {
                    Key.DirectionDown -> {selected=(selected+1).coerceAtMost(maxOf(0,matches.lastIndex));true}
                    Key.DirectionUp -> {selected=maxOf(0,selected-1);true}
                    Key.Enter -> {matches.getOrNull(selected)?.let { f -> w.open(f) };true}
                    Key.Escape -> {w.finder=false;true}
                    else -> false
                }
            }) {query=it;selected=0}
            Spacer(Modifier.height(5.dp))
            matches.forEachIndexed { i,f ->
                Row(Modifier.fillMaxWidth().height(35.dp).clip(RoundedCornerShape(5.dp)).pick(i==selected){w.open(f)}
                    .padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    FileBadge(f.name)
                    Txt(f.name,bold=true)
                    Txt(f.parentFile.relativeTo(w.dir).path,c=palette.muted,size=12)
                }
            }
        }
    }
}
