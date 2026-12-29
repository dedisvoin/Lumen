@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package solar

import org.jetbrains.jewel.ui.component.TabData
import org.jetbrains.jewel.ui.component.TabStrip
import org.jetbrains.jewel.ui.component.styling.*
import org.jetbrains.jewel.intui.standalone.styling.Editor
import org.jetbrains.jewel.intui.standalone.styling.defaults
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.*
import org.jetbrains.jewel.ui.component.separator
import kotlinx.coroutines.*
import org.jetbrains.jewel.ui.component.HorizontalSplitLayout
import org.jetbrains.jewel.ui.component.VerticalSplitLayout
import org.jetbrains.jewel.ui.component.rememberSplitLayoutState

fun Workspace.shortcuts(e:KeyEvent):Boolean {
    if(e.type!=KeyEventType.KeyDown) return false
    val ctrl=e.isCtrlPressed
    val shift=e.isShiftPressed
    when {
        e.key==Key.Escape && finder -> finder=false
        e.key==Key.Escape && taskPanel -> taskPanel=false
        e.isAltPressed && e.key==Key.T -> {taskPanel=true;settings=false}
        e.key==Key.Escape && search -> { search=false;doc?.focus++ }
        e.key==Key.Escape && settings -> closeActive()
        e.key==Key.F3 -> find(needle,shift)
        e.key==Key.F5 -> if(shift) output.stop() else run()
        e.key==Key.F6 -> run("-build")
        !ctrl -> return false
        e.key==Key.N -> newFile()
        e.key==Key.O -> if(shift) pickDir() else choose()?.let {open(it)}
        e.key==Key.S -> if(settings) {
            runCatching { prefs.save() }.onSuccess { closeActive() }.onFailure { status=it.message.orEmpty() }
        } else active?.let { save(it,shift) }
        e.key==Key.W -> closeActive()
        e.key==Key.Comma -> settingsTab()
        shift && e.key==Key.F -> { bottom=Bottom.Find;projectFocus++ }
        e.key==Key.P -> finder=true
        e.key==Key.F || e.key==Key.H -> {active?.let(::show);search=true;replace=e.key==Key.H}
        e.key==Key.B -> toggle(if(shift) Drawer.Bookmarks else Drawer.Files)
        e.key==Key.Q -> toggle(Drawer.Symbols)
        e.key==Key.M -> toggle(Bottom.Problems)
        e.key==Key.Grave -> toggle(Bottom.Terminal)
        e.key==Key.Tab && tabs.isNotEmpty() -> show(tabs[(tabs.indexOf(doc)+(if(shift)-1 else 1)).mod(tabs.size)])
        e.key==Key.Equals || e.key==Key.Plus -> prefs.zoomBy(1)
        e.key==Key.Minus -> prefs.zoomBy(-1)
        e.key==Key.Zero -> prefs.size=14
        else -> return false
    }
    return true
}

@Composable fun AppMenu(w:Workspace) {
    MenuList({w.menu=false}) {
        fun cmd(name:String,shortcut:String="",action:()->Unit) {
            command(name,shortcut) {w.menu=false;action()}
        }
        cmd("New file","Ctrl+N") { w.newFile() }
        cmd("Open file…","Ctrl+O") { w.choose()?.let {w.open(it)} }
        cmd("Open folder…","Ctrl+Shift+O") {w.pickDir()}
        cmd("Save","Ctrl+S") {w.active?.let {w.save(it)}}
        cmd("Save as…","Ctrl+Shift+S") {w.active?.let {w.save(it,true)}}
        separator()
        cmd("Find in files","Ctrl+Shift+F") {w.bottom=Bottom.Find;w.projectFocus++}
        cmd("Find and replace","Ctrl+H") {w.search=true;w.replace=true}
        cmd("Split editor") {w.preview(Extra.Split)}
        cmd("Open in second window") {w.active?.let {if(it !in w.floating) w.floating.add(it)}}
        cmd("CodeSnap") {w.preview(Extra.Snap)}
        cmd("C++ preview") {w.preview(Extra.Cpp)}
        separator()
        cmd("Check Lumen") {w.run("")}
        cmd("Build executable","F6") {w.run("-build")}
        cmd("Build and run","F5") {w.run()}
        cmd("Benchmark") {w.run("-bench")}
        cmd("Tasks…","Alt+T") {w.taskPanel=true;w.settings=false}
        separator()
        cmd("Settings","Ctrl+,") {w.settingsTab()}
    }
}

@Composable fun Tabs(w:Workspace,drag:TabDrag,secondary:Boolean=false) {
    val p=palette
    val style=remember(p) {
        // The rounded row draws its own hover, selection and outline.
        val clear=Color.Transparent
        val colors=TabColors(clear,clear,clear,clear,clear,p.fg,p.muted,p.fg,p.fg,p.accent,clear,clear,clear,clear,clear)
        val metrics=TabMetrics.defaults(underlineThickness=0.dp,tabHeight=40.dp,tabPadding=PaddingValues(horizontal=1.dp))
        if(p.dark) TabStyle.Editor.dark(colors=colors,metrics=metrics)
        else TabStyle.Editor.light(colors=colors,metrics=metrics)
    }
    fun tab(item:EditorTab):TabData {
        val d=item as? Document
        val current=secondary || (if(d==null) w.settingsInMain else w.doc==d && !w.settingsInMain && !w.taskPanel)
        fun close() {if(d==null) w.closeSettings() else w.closeTab(d)}
        return TabData.Editor(selected=current,closable=false,onClick={
            if(d==null) w.settingsTab()
            else if(secondary) { w.focused=d;d.focus++ }
            else w.show(d)
        },
            content={state ->
                val shape=RoundedCornerShape(6.dp)
                Row(drag.source(item,secondary).height(29.dp).clip(shape).background(when {
                    current -> p.tab
                    state.isHovered -> p.hover
                    else -> Color.Transparent
                }).then(if(current) Modifier.border(1.dp,p.accent.copy(.36f),shape) else Modifier)
                    .onPointerEvent(PointerEventType.Press) { if(it.buttons.isTertiaryPressed) close() }
                    .padding(start=9.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(d!=null) FileBadge(d.name) else IconLine(Glyph.Gear)
                    val highlighted=current && (if(d==null) w.settings else !w.settings && w.active===d)
                    Txt(item.name,Modifier.widthIn(max=if(secondary && !w.splitEdge.stacked) 128.dp else 195.dp),if(highlighted)p.accent else p.fg)
                    if(d?.dirty==true) Box(Modifier.size(5.dp).background(p.accent,CircleShape))
                    if(current || state.isHovered) Tool(Glyph.Close,"Close",dim=18,color=p.muted,hoverColor=p.accent) { close() }
                    else Spacer(Modifier.width(18.dp))
                }
            })
    }
    var actions by remember { mutableStateOf(false) }
    Row(Modifier.height(41.dp).fillMaxWidth().padding(horizontal=6.dp),verticalAlignment=Alignment.CenterVertically) {
        val tabs=buildList {
            if(secondary) w.secondaryTab?.let { add(tab(it)) }
            else {
                w.tabs.forEach { if(it!==w.secondary || w.settingsInMain || w.taskPanel) add(tab(it)) }
                if(w.settingsOpen && (!w.settingsInSide || w.taskPanel)) add(tab(SettingsTab))
            }
        }
        if(tabs.isNotEmpty()) TabStrip(tabs,style,Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
        if(secondary) {
            Tool(Glyph.Split,"Unsplit editor",dim=26) { w.closeSide() }
            return@Row
        }
        Tool(Glyph.Plus,"New file  Ctrl+N",dim=26) { w.newFile() }
        Box {
            Tool(Glyph.More,"Editor actions",dim=26){actions=true}
            if(actions) MenuList({actions=false}) {
                if(w.active!=null) {
                    command("Save","Ctrl+S"){ actions=false;w.active?.let { w.save(it) } }
                    command("Split editor"){actions=false;w.preview(Extra.Split)}
                    command("Open in second window"){actions=false;w.active?.let { if(it !in w.floating) w.floating.add(it) }}
                }
                command("Open file…","Ctrl+O"){actions=false;w.choose()?.let {w.open(it)}}
                command("Close tab","Ctrl+W"){actions=false;w.closeActive()}
            }
        }
    }
}
@Composable fun SearchBar(w:Workspace,d:Document,query:String,setQuery:(String)->Unit) {
    val focus=remember { FocusRequester() }
    var replacement by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {focus.requestFocus()}
    Row(Modifier.fillMaxWidth().padding(8.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        Field(query,"Find",Modifier.weight(1f).focusRequester(focus).onPreviewKeyEvent {
            if(it.type==KeyEventType.KeyDown && it.key==Key.Enter) {w.find(query,it.isShiftPressed);true} else false
        },setQuery)
        Tool(Glyph.Down,"Next match"){w.find(query)}
        if(w.replace) {
            Field(replacement,"Replace",Modifier.weight(1f)) {replacement=it}
            Txt("Replace all",Modifier.pick {
                if(query.isNotEmpty()) d.replace(d.text.replace(query,replacement,true),0,d.text.length)
            }.padding(7.dp))
        }
        Tool(Glyph.Refresh,"Toggle replace",w.replace){w.replace=!w.replace}
        Tool(Glyph.Close,"Close search"){w.search=false;d.focus++}
    }
}
@Composable fun Center(w:Workspace,drag:TabDrag) {
    val p=palette
    Column(Modifier.fillMaxSize().background(p.bg)) {
        Tabs(w,drag)
        HRule()
        val d=w.doc
        when {
            w.taskPanel -> Tasks(w)
            w.settingsInMain -> Preferences(w)
            d==null -> Column(Modifier.fillMaxSize(),verticalArrangement=Arrangement.Center,
                horizontalAlignment=Alignment.CenterHorizontally) {
                Column(Modifier.width(264.dp)) {
                    Option("New file","Ctrl+N"){w.newFile()}
                    Option("Open file…","Ctrl+O"){w.choose()?.let {w.open(it)}}
                    Option("Open folder…","Ctrl+Shift+O"){w.pickDir()}
                }
            }
            else -> {
                if(w.search) SearchBar(w,d,w.needle) {w.needle=it}
                Editor(w,d,if(w.search)w.needle else "")
            }
        }
    }
}

@Composable fun SurfacePanel(content:@Composable ()->Unit) {
    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(11.dp)).background(palette.bg)) {content()}
}

@Composable fun Studio(w:Workspace,bar:com.jetbrains.WindowDecorations.CustomTitleBar?,acrylic:Boolean) {
    val gap=DividerStyle(Color.Transparent,DividerMetrics(5.dp,0.dp))
    val p=palette
    val d=w.doc
    val split=rememberSplitLayoutState(w.prefs.splitRatio)
    val stacked=rememberSplitLayoutState(w.prefs.stackedRatio)
    LaunchedEffect(stacked) {
        snapshotFlow { stacked.dividerPosition }.collect { w.prefs.stackedRatio=it }
    }
    val drag=remember(w) { TabDrag(w) }
    val files=rememberSplitLayoutState(w.prefs.filesRatio)
    val tools=rememberSplitLayoutState(w.prefs.toolsRatio)
    LaunchedEffect(split,files,tools) {
        snapshotFlow { Triple(split.dividerPosition,files.dividerPosition,tools.dividerPosition) }.collect { (s,f,t) ->
            w.prefs.splitRatio=s
            w.prefs.filesRatio=f
            w.prefs.toolsRatio=t
        }
    }
    val edit:@Composable ()->Unit={
        val mode=w.extra
        drag.Host {
            val primary:@Composable ()->Unit={ SurfacePanel { Center(w,drag) } }
            if(mode!=null && !w.settingsInMain && !w.taskPanel && d!=null) {
                val secondary:@Composable ()->Unit={
                    Box(drag.secondaryPane) { SurfacePanel {SideEditor(w,d,mode,drag)} }
                }
                val edge=if(mode==Extra.Split) w.splitEdge else SplitEdge.Right
                val first=if(edge.first) secondary else primary
                val second=if(edge.first) primary else secondary
                if(edge.stacked) VerticalSplitLayout(first=first,second=second,state=stacked,
                    dividerStyle=gap,firstPaneMinWidth=120.dp,secondPaneMinWidth=120.dp)
                else HorizontalSplitLayout(first=first,second=second,state=split,dividerStyle=gap,
                    firstPaneMinWidth=if(edge.first) 210.dp else 235.dp,
                    secondPaneMinWidth=if(edge.first) 235.dp else 210.dp)
            } else primary()
        }
    }
    val body:@Composable ()->Unit={
        val mode=w.bottom
        if(mode!=null) VerticalSplitLayout(first=edit,second={SurfacePanel {BottomPanel(w,mode)}},state=tools,dividerStyle=gap,
            firstPaneMinWidth=180.dp,secondPaneMinWidth=110.dp)
        else edit()
    }
    LaunchedEffect(w.status) { if(w.status.isNotBlank()) {delay(5200);w.status=""} }
    LaunchedEffect(w.prefs.autosave) {
        while(w.prefs.autosave) {
            delay(20000)
            for(tab in w.tabs.toList()) if(tab.dirty && tab.path!=null) w.save(tab,auto=true)
        }
    }
    // One continuous wash underneath the rails, toolbar and all split gaps.
    Box(Modifier.fillMaxSize().drawBehind {
        drawRect(if(acrylic) p.title.copy(alpha=if(p.dark) .79f else .89f) else p.title)
        drawRect(Brush.radialGradient(
            colors=listOf(p.accent.copy(.15f),p.accent.copy(.06f),p.accent.copy(0f)),
            center=androidx.compose.ui.geometry.Offset(145.dp.toPx(),-12.dp.toPx()),
            radius=455.dp.toPx()))
    }) {
        Column {
            Toolbar(w,bar)
            Row(Modifier.weight(1f)) {
                Rail(w)
                Box(Modifier.weight(1f)) {
                    val drawer=w.drawer
                    if(drawer!=null) HorizontalSplitLayout(first={SurfacePanel {ProjectPanel(w,drawer)}},
                        second=body,state=files,dividerStyle=gap,firstPaneMinWidth=165.dp,secondPaneMinWidth=380.dp)
                    else body()
                }
                Rail(w,right=true)
            }
            Status(w)
        }
        if(w.finder) QuickOpen(w)
    }
}
