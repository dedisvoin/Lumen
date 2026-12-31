@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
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
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.TextField
import org.jetbrains.jewel.ui.component.separator
import kotlinx.coroutines.*
import org.jetbrains.jewel.foundation.lazy.tree.*
import org.jetbrains.jewel.foundation.lazy.SelectionMode
import androidx.compose.foundation.shape.CornerSize
import java.io.File
import java.nio.file.Files

private val ignored=setOf(".git",".gradle",".idea","node_modules","__pycache__",".pytest_cache","build","build_input",".venv")
internal fun File.showInTree()=name !in ignored && !name.startsWith(".__sem_") && !Files.isSymbolicLink(toPath())
private class Entry(val f:File,val folder:Boolean)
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

@Composable fun ProjectPanel(w:Workspace,drawer:Drawer,drag:TabDrag) {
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
    Column(Modifier.fillMaxSize().background(p.toolWindow)) {
        Row(Modifier.panelHeader(),verticalAlignment=Alignment.CenterVertically) {
            Txt(when(drawer){Drawer.Files->"Project";Drawer.Symbols->"Structure";else->drawer.name},Modifier.weight(1f),bold=true)
            if(drawer==Drawer.Files) {
                HeaderTool(Glyph.Collapse,"Collapse all"){treeState.openNodes=emptySet()}
                HeaderTool(Glyph.Plus,"New file") { w.newFile() }
                var more by remember { mutableStateOf(false) }
                Box {
                    HeaderTool(Glyph.More,"Project actions") { more=true }
                    if(more) MenuList({more=false}) {
                        command("Open folder…","Ctrl+Shift+O"){more=false;w.pickDir()}
                        command("Refresh"){more=false;w.refresh++}
                    }
                }
            }
            HeaderTool(Glyph.Minus,"Hide tool window"){w.toggle(drawer)}
        }
        HRule()
        when(drawer) {
            Drawer.Files -> {
                ProjectTree(w,drag,list,tree,treeState)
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

private enum class ProjectAction(val title:String) {
    Rename("Rename"),Delete("Delete"),NewFile("New File"),NewFolder("New Folder")
}

@Composable
private fun ProjectTree(w:Workspace,drag:TabDrag,list:LazyListState,tree:Tree<Entry>,treeState:TreeState) {
    val p=palette
    var rootOpen by remember(w.dir) { mutableStateOf(true) }
    var rootHeight by remember { mutableIntStateOf(0) }
    var menu by remember(w.dir) { mutableStateOf<Pair<File,IntOffset>?>(null) }
    var prompt by remember(w.dir) { mutableStateOf<Pair<File,ProjectAction>?>(null) }
    // Hit-test the whole row, including its indent and the empty area after the name.
    Box(Modifier.fillMaxSize().onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) { event ->
        if(event.button!=PointerButton.Secondary) return@onPointerEvent
        val change=event.changes.first()
        val point=change.position.round()
        val y=point.y-rootHeight
        val item=if(!rootOpen || y<0) null else list.layoutInfo.visibleItemsInfo.firstOrNull {
            y>=it.offset && y<it.offset+it.size
        }
        val file=item?.key as? File ?: w.dir
        change.consume()
        treeState.selectedKeys=if(file==w.dir) emptySet() else setOf(file)
        menu=file to point
    }) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().onSizeChanged { rootHeight=it.height }.testTag("project-root").padding(horizontal=6.dp,vertical=4.dp)
                .height(28.dp).clip(Ui.controlShape).background(p.inactiveTab)
                .pick {rootOpen=!rootOpen}.padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                IconLine(if(rootOpen) Glyph.Down else Glyph.Arrow,p.muted,12)
                IconLine(Glyph.Root)
                Txt(w.dir.name.ifBlank { w.dir.path },bold=true)
            }
            if(rootOpen) {
                BasicLazyTree(tree=tree,treeState=treeState,selectionMode=SelectionMode.Single,
                    modifier=Modifier.fillMaxSize().onPreviewKeyEvent {
                        if(it.key==Key.Enter && it.type==KeyEventType.KeyDown) {
                            val file=treeState.selectedKeys.firstOrNull() as? File ?: return@onPreviewKeyEvent false
                            if(file.isDirectory) treeState.toggleNode(file) else w.open(file)
                            true
                        } else false
                    },
                    onElementClick={ if(menu==null && !it.data.folder) w.open(it.data.f) },
                    onElementDoubleClick={ if(menu==null && !it.data.folder) w.open(it.data.f) },
                    onSelectionChange={},elementBackgroundFocused=androidx.compose.ui.graphics.Color.Transparent,
                    elementBackgroundSelectedFocused=p.listHighlight,elementBackgroundSelected=p.listHighlight,
                    indentSize=16.dp,elementBackgroundCornerSize=CornerSize(5.dp),
                    elementPadding=PaddingValues(horizontal=6.dp),elementContentPadding=PaddingValues(start=18.dp,end=6.dp),
                    elementMinHeight=27.dp,chevronContentGap=4.dp,
                    chevronContent={ IconLine(if(it.isExpanded) Glyph.Down else Glyph.Arrow,p.muted,14) }) { node ->
                    val file=node.data.f
                    Row(Modifier.fillMaxWidth().then(if(node.data.folder) Modifier.testTag("project-folder:"+file.path) else drag.fileSource(file))
                        .padding(start=if(node.data.folder)0.dp else 18.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                        if(node.data.folder) IconLine(Glyph.Folder) else FileBadge(file.name)
                        Txt(file.name,c=if(w.doc?.path==file && !w.settings)p.accent else p.fg)
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(list),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
        menu?.let { (file,point) ->
            Box(Modifier.offset { point }.size(0.dp)) {
                MenuList({menu=null}) {
                    fun item(label:String,action:()->Unit) = command(label) {
                        menu=null
                        try { action() } catch(e:Exception) { w.status=e.message ?: "Action failed" }
                    }
                    val folder=file.isDirectory
                    val parent=if(folder) file else file.parentFile
                    if(file!=w.dir) {
                        if(folder) item(if(file in treeState.openNodes) "Collapse" else "Expand") { treeState.toggleNode(file) }
                        else {
                            item("Open") { w.open(file) }
                            item("Open in Right Split") { w.dropFile(file,w.panes.current,SplitEdge.Right) }
                        }
                        separator()
                    }
                    item("New File…") { prompt=parent to ProjectAction.NewFile }
                    item("New Folder…") { prompt=parent to ProjectAction.NewFolder }
                    separator()
                    item("Show in Explorer") {
                        w.scope.launch {
                            try { withContext(Dispatchers.IO) { revealProjectItem(file) } }
                            catch(e:Exception) { w.status="Cannot open Explorer · "+e.message }
                        }
                    }
                    fun copy(path:String) {
                        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(path),null)
                    }
                    item("Copy Path") { copy(file.absolutePath) }
                    if(file!=w.dir) {
                        item("Copy Relative Path") { copy(file.relativeTo(w.dir).path) }
                        separator()
                        item("Rename…") { prompt=file to ProjectAction.Rename }
                        item("Delete…") { prompt=file to ProjectAction.Delete }
                    } else item("Refresh") { w.refresh++ }
                }
            }
        }
        prompt?.let { (file,action) ->
            ProjectPrompt(w,file,action,{prompt=null}) { target ->
                val opened=treeState.openNodes.filterIsInstance<File>()
                treeState.openNodes=when(action) {
                    ProjectAction.Rename -> opened.map { if(it.under(file)) it.rebased(file,checkNotNull(target)) else it }.toSet()
                    ProjectAction.Delete -> opened.filterNot { it.under(file) }.toSet()
                    else -> {
                        rootOpen=true
                        if(file==w.dir) opened.toSet() else opened.toSet()+file
                    }
                }
                treeState.selectedKeys=setOfNotNull(target ?: w.doc?.path)
                prompt=null
            }
        }
    }
}

private object PromptPosition:PopupPositionProvider {
    override fun calculatePosition(anchorBounds:IntRect,windowSize:IntSize,layoutDirection:LayoutDirection,
                                   popupContentSize:IntSize)=Alignment.Center.align(popupContentSize,windowSize,layoutDirection)
}

@Composable
private fun ProjectPrompt(w:Workspace,file:File,action:ProjectAction,close:()->Unit,done:(File?)->Unit) {
    val deleting=action==ProjectAction.Delete
    val rename=action==ProjectAction.Rename
    val focus=remember { FocusRequester() }
    var input by remember {
        val name=if(rename) file.name else ""
        val end=if(file.isDirectory) name.length else name.lastIndexOf('.').takeIf { it>0 } ?: name.length
        mutableStateOf(TextFieldValue(name,TextRange(0,end)))
    }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun submit() {
        if(busy) return
        busy=true
        w.scope.launch {
            try {
                val result=when(action) {
                    ProjectAction.Delete -> { w.trashProjectItem(file);null }
                    ProjectAction.Rename -> w.renameProjectItem(file,input.text)
                    else -> w.createProjectItem(file,input.text,action==ProjectAction.NewFolder)
                }
                done(result)
            } catch(e:Exception) {
                busy=false
                error=when(e) {
                    is java.nio.file.FileAlreadyExistsException -> "A file or folder with that name already exists."
                    is java.nio.file.AccessDeniedException -> "Access denied. The item may be in use."
                    else -> e.message ?: "The operation failed."
                }
                if(!deleting) focus.requestFocus()
            }
        }
    }
    Popup(popupPositionProvider=PromptPosition,properties=PopupProperties(focusable=true),
        onDismissRequest={if(!busy) close()}) {
        CardPanel(Modifier.width(392.dp).onPreviewKeyEvent {
            if(it.type!=KeyEventType.KeyDown) false
            else when(it.key) {
                Key.Escape -> { if(!busy) close();true }
                Key.Enter -> if(!deleting) { submit();true } else false
                else -> false
            }
        }) {
            Column(Modifier.fillMaxWidth().padding(10.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Txt(action.title,bold=true,size=15)
                if(deleting) {
                    val contents=if(file.isDirectory) " and all its contents" else ""
                    Text("Move “"+file.name+"”"+contents+" to the Recycle Bin?",color=palette.fg)
                    if(w.tabs.any { it.dirty && it.path?.under(file)==true })
                        Text("Unsaved changes will stay open as drafts.",color=palette.muted)
                } else {
                    val parent=if(rename) file.parentFile else file
                    Txt(parent.relativeTo(w.dir).path.ifEmpty { w.dir.name },c=palette.muted)
                    TextField(value=input,onValueChange={input=it;error=""},
                        modifier=Modifier.fillMaxWidth().focusRequester(focus).testTag("project-name"))
                }
                if(error.isNotBlank()) Text(error,color=palette.red)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                    OutlinedButton(onClick=close,enabled=!busy,modifier=Modifier.testTag("project-cancel")) { Text("Cancel") }
                    DefaultButton(onClick=::submit,enabled=!busy && (deleting || input.text.isNotBlank()),
                        modifier=Modifier.testTag("project-submit")) {
                        Text(if(deleting) "Move to Recycle Bin" else if(rename) "Rename" else "Create")
                    }
                }
            }
        }
        LaunchedEffect(Unit) { if(!deleting) focus.requestFocus() }
    }
}

@Composable fun QuickOpen(w:Workspace) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(0) }
    val request=remember { FocusRequester() }
    val files by produceState(emptyList<File>(),w.dir,w.refresh) {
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
