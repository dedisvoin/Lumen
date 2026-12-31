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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.*
import org.jetbrains.jewel.ui.component.separator
import kotlinx.coroutines.*
import org.jetbrains.jewel.ui.component.HorizontalSplitLayout
import org.jetbrains.jewel.ui.component.VerticalSplitLayout
import org.jetbrains.jewel.ui.component.rememberSplitLayoutState

fun Workspace.shortcuts(e:KeyEvent):Boolean {
    if(e.type!=KeyEventType.KeyDown) return false
    if(dispatchKey(e)) return true
    val ctrl=e.isCtrlPressed
    val shift=e.isShiftPressed
    when {
        e.key==Key.Escape && finder -> finder=false
        e.key==Key.Escape && taskPanel -> taskPanel=false
        e.isAltPressed && !ctrl && !settings && !search && !finder && !taskPanel &&
            (e.key==Key.DirectionLeft || e.key==Key.DirectionRight) -> return navigateHistory(e.key==Key.DirectionLeft)
        e.key==Key.Escape && search -> { search=false;doc?.focus++ }
        e.key==Key.Escape && settings -> {
            val state=settingsState ?: return false
            if(state.filter.isNotEmpty()) state.filter="" else closeSettings(cancel=true)
        }
        settings && e.isAltPressed && !ctrl && (e.key==Key.DirectionLeft || e.key==Key.DirectionRight) ->
            settingsState?.travel(e.key==Key.DirectionLeft)
        e.key==Key.F5 -> if(shift) output.stop() else run()
        e.key==Key.F6 -> run("-build")
        !ctrl -> return false
        shift && e.key==Key.O -> pickDir()
        shift && e.key==Key.S -> active?.let { save(it,true) }
        e.key==Key.P -> finder=true
        e.key==Key.H -> {active?.let(::show);search=true;replace=true}
        e.key==Key.Equals || e.key==Key.Plus -> prefs.zoomBy(1)
        e.key==Key.Minus -> prefs.zoomBy(-1)
        else -> return false
    }
    return true
}

@Composable fun AppMenu(w:Workspace) {
    MenuList({w.menu=false}) {
        fun cmd(name:String,shortcut:String="",action:()->Unit) {
            command(name,w.prefs.keyFor(shortcut)) {w.menu=false;action()}
        }
        cmd("New file","Ctrl+N") { w.newFile() }
        cmd("Open file…","Ctrl+O") { w.choose()?.let {w.open(it)} }
        cmd("Open folder…","Ctrl+Shift+O") {w.pickDir()}
        cmd("Save","Ctrl+S") {w.active?.let {w.save(it)}}
        cmd("Save as…","Ctrl+Shift+S") {w.active?.let {w.save(it,true)}}
        separator()
        cmd("Find in files","Ctrl+Shift+F") {w.bottom=Bottom.Find;w.projectFocus++}
        cmd("Find and replace","Ctrl+H") {w.search=true;w.replace=true}
        cmd("Split editor") { w.split() }
        cmd("Open in second window") {w.active?.let {if(it !in w.floating) w.floating.add(it)}}
        cmd("CodeSnap") {w.preview(Extra.Snap)}
        cmd("C++ preview") {w.preview(Extra.Cpp)}
        separator()
        cmd("Check Lumen") {w.run("")}
        cmd("Build executable","F6") {w.run("-build")}
        cmd("Build and run","F5") {w.run()}
        cmd("Benchmark") {w.run("-bench")}
        cmd("Tasks…","Alt+Shift+T") {w.taskPanel=true}
        separator()
        cmd("Settings","Ctrl+,") {w.settingsTab()}
    }
}

@Composable fun Tabs(w:Workspace,drag:TabDrag,group:TabGroup) {
    val p=palette
    val style=remember(p) {
        // The rounded row draws its own hover, selection and outline.
        val clear=Color.Transparent
        val colors=TabColors(clear,clear,clear,clear,clear,p.fg,p.muted,p.fg,p.fg,p.accent,clear,clear,clear,clear,clear)
        val metrics=TabMetrics.defaults(underlineThickness=0.dp,tabHeight=Ui.headerHeight,tabPadding=PaddingValues(horizontal=1.dp))
        if(p.dark) TabStyle.Editor.dark(colors=colors,metrics=metrics)
        else TabStyle.Editor.light(colors=colors,metrics=metrics)
    }
    fun tab(item:EditorTab):TabData {
        val d=item as? Document
        val current=group.selected===item && !(group===w.panes.current && w.taskPanel)
        fun close() {
            when(item) {
                is TerminalSession -> w.terminal.close(item)
                is Document -> w.closeTab(item)
                SettingsTab -> w.closeSettings()
            }
        }
        return TabData.Editor(selected=current,closable=false,onClick={
            when(item) {
                is Document -> w.show(item)
                is TerminalSession -> w.terminal.select(item)
                SettingsTab -> w.settingsTab()
            }
        },
            content={state ->
                val highlighted=current && group===w.panes.current && (w.terminal.focusTarget==null || w.terminal.focusTarget===item)
                Row(drag.source(item).tabSurface(current,highlighted,state.isHovered)
                    .onPointerEvent(PointerEventType.Press) { if(it.buttons.isTertiaryPressed) close() }
                    .padding(start=9.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    when(item) {
                        is Document -> FileBadge(item.name)
                        is TerminalSession -> IconLine(Glyph.Terminal,if(item.running)p.green else p.muted)
                        SettingsTab -> IconLine(Glyph.Gear)
                    }
                    Txt(item.name,Modifier.widthIn(max=if(w.panes.root is PaneSplit) 135.dp else 195.dp),if(highlighted)p.accent else p.fg)
                    if(d?.dirty==true) Box(Modifier.size(5.dp).background(p.accent,CircleShape))
                    if(current || state.isHovered) Tool(Glyph.Close,"Close",dim=Ui.closeButton,color=p.muted,hoverColor=p.accent) { close() }
                    else Spacer(Modifier.width(Ui.closeButton.dp))
                    if(item is TerminalSession) drag.TerminalMenu(item)
                }
            })
    }
    DisposableEffect(group) {
        onDispose { if(drag.menuGroup===group) drag.menuGroup=null }
    }
    Row(Modifier.panelHeader(Ui.gap),verticalAlignment=Alignment.CenterVertically) {
        val tabs=group.items.map { tab(it) }
        if(tabs.isNotEmpty()) TabStrip(tabs,style,Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
        val terminal=group.selected as? TerminalSession
        if(terminal!=null) {
            HeaderTool(Glyph.Down,"Move to Terminal panel") { w.terminal.dock(terminal) }
        }
        HeaderTool(Glyph.Plus,"New file  "+w.prefs.keyLabel("file.new")) { w.newFile(group) }
        Box {
            HeaderTool(Glyph.More,"Editor actions"){drag.menuGroup=group}
            if(drag.menuGroup===group) MenuList({drag.menuGroup=null}) {
                fun cmd(name:String,shortcut:String="",action:()->Unit) {
                    command(name,w.prefs.keyFor(shortcut)) { drag.menuGroup=null;action() }
                }
                val d=group.selected as? Document
                if(terminal!=null) {
                    cmd("Move to Terminal panel") { w.terminal.dock(terminal) }
                    if(terminal.running) cmd("Stop shell") { terminal.stop() }
                    cmd("Restart shell") { w.terminal.restart(terminal) }
                    cmd("New terminal","Ctrl+Shift+T") { w.terminal.open(group=group) }
                    separator()
                }
                if(d!=null) {
                    cmd("Save","Ctrl+S") { w.save(d) }
                    cmd("Open in second window") { if(d !in w.floating) w.floating.add(d) }
                }
                cmd("Open file…","Ctrl+O") { w.choose()?.let {w.focusGroup(group);w.open(it) }}
                if(group.items.isNotEmpty()) {
                    separator()
                    cmd("Split left") { w.split(group,SplitEdge.Left) }
                    cmd("Split right") { w.split(group,SplitEdge.Right) }
                    cmd("Split up") { w.split(group,SplitEdge.Top) }
                    cmd("Split down") { w.split(group,SplitEdge.Bottom) }
                }
                if(w.panes.root is PaneSplit) cmd("Unsplit editor") { w.unsplit(group) }
                separator()
                cmd("Close tab",if(terminal==null)"Ctrl+W" else "Ctrl+Shift+W") { w.focusGroup(group);w.closeActive() }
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
@Composable private fun Modifier.spotlight(w:Workspace,inactive:Boolean):Modifier {
    val opts=w.prefs
    if(!opts.spotlight) return this
    val p=palette
    val target=if(!inactive) 0f else (if(p.dark) opts.dimDark else opts.dimLight)/255f
    val alpha by androidx.compose.animation.core.animateFloatAsState(target)
    return drawWithContent { drawContent();if(alpha>0) drawRect(p.bg.copy(alpha)) }
}

@Composable fun Center(w:Workspace,drag:TabDrag,group:TabGroup) {
    val p=palette
    val dim=(group!==w.panes.current || w.bottomFocused) &&
        !(w.prefs.keepTerminal && group.selected is TerminalSession)
    Column(Modifier.fillMaxSize().background(p.bg).spotlight(w,dim)) {
        Tabs(w,drag,group)
        HRule()
        val current=group===w.panes.current
        val d=group.selected as? Document
        val terminal=group.selected as? TerminalSession
        when {
            current && w.taskPanel -> Tasks(w)
            group.selected===SettingsTab -> Preferences(w)
            terminal!=null -> TerminalViewport(w,drag,terminal,group=group)
            d==null -> Column(Modifier.fillMaxSize().onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) {
                w.focusGroup(group)
            },verticalArrangement=Arrangement.Center,
                horizontalAlignment=Alignment.CenterHorizontally) {
                Column(Modifier.width(264.dp)) {
                    Option("New file",w.prefs.keyFor("Ctrl+N")){w.newFile(group)}
                    Option("Open file…",w.prefs.keyFor("Ctrl+O")){w.choose()?.let {w.focusGroup(group);w.open(it)}}
                    Option("Open folder…","Ctrl+Shift+O"){w.pickDir()}
                }
            }
            else -> {
                if(current && w.search) SearchBar(w,d,w.needle) {w.needle=it}
                Editor(w,d,if(current && w.search)w.needle else "")
            }
        }
    }
}

@Composable fun SurfacePanel(content:@Composable ()->Unit) {
    Box(Modifier.fillMaxSize().clip(Ui.surfaceShape).background(palette.toolWindow)) {content()}
}

@Composable private fun PaneContent(w:Workspace,drag:TabDrag,node:EditorPane,gap:DividerStyle) {
    key(node) {
        when(node) {
            is TabGroup -> Box(drag.target(node).fillMaxSize()) {
                SurfacePanel { Center(w,drag,node) }
            }
            is PaneSplit -> {
                val split=rememberSplitLayoutState(node.ratio)
                LaunchedEffect(split) {
                    snapshotFlow { split.dividerPosition }.collect {
                        node.ratio=it
                        if(node===w.panes.root) {
                            if(node.stacked) w.prefs.stackedRatio=it else w.prefs.splitRatio=it
                        }
                    }
                }
                val first:@Composable ()->Unit={ PaneContent(w,drag,node.first,gap) }
                val second:@Composable ()->Unit={ PaneContent(w,drag,node.second,gap) }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    if(node.stacked) {
                        val min=minOf(120.dp,maxHeight*.4f)
                        VerticalSplitLayout(first=first,second=second,state=split,dividerStyle=gap,
                            firstPaneMinWidth=min,secondPaneMinWidth=min)
                    } else {
                        val min=minOf(190.dp,maxWidth*.4f)
                        HorizontalSplitLayout(first=first,second=second,state=split,dividerStyle=gap,
                            firstPaneMinWidth=min,secondPaneMinWidth=min)
                    }
                }
            }
        }
    }
}

@Composable fun Studio(w:Workspace,bar:com.jetbrains.WindowDecorations.CustomTitleBar?,acrylic:Boolean) {
    val gap=DividerStyle(Color.Transparent,DividerMetrics(Ui.gap,0.dp))
    val p=palette
    val d=w.doc
    val split=rememberSplitLayoutState(w.prefs.splitRatio)
    val drag=remember(w) { TabDrag(w) }
    val files=rememberSplitLayoutState(w.prefs.filesRatio)
    val tools=rememberSplitLayoutState(w.prefs.toolsRatio)
    LaunchedEffect(files,tools) {
        snapshotFlow { files.dividerPosition to tools.dividerPosition }.collect { (f,t) ->
            w.prefs.filesRatio=f
            w.prefs.toolsRatio=t
        }
    }
    val edit:@Composable ()->Unit={
        val mode=w.extra
        Box(Modifier.fillMaxSize().testTag("editor-area")) {
            val primary:@Composable ()->Unit={ PaneContent(w,drag,w.panes.root,gap) }
            if(mode!=null && !w.settings && !w.taskPanel && d!=null) {
                HorizontalSplitLayout(first=primary,second={ SurfacePanel {SideEditor(w,d,mode)} },
                    state=split,dividerStyle=gap,firstPaneMinWidth=220.dp,secondPaneMinWidth=180.dp)
            } else primary()
        }
    }
    LaunchedEffect(w.bottom) { if(w.bottom==null) w.bottomFocused=false }
    val body:@Composable ()->Unit={
        val mode=w.bottom
        if(mode!=null) VerticalSplitLayout(first=edit,second={
            val skip=when(mode) {
                Bottom.Problems -> w.prefs.keepProblems
                Bottom.Terminal,Bottom.Output -> w.prefs.keepTerminal
                else -> false
            }
            SurfacePanel {
                Box(Modifier.fillMaxSize().onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) {
                    w.bottomFocused=true
                }.spotlight(w,!skip && !w.bottomFocused)) { BottomPanel(w,mode,drag) }
            }
        },state=tools,dividerStyle=gap,
            firstPaneMinWidth=180.dp,secondPaneMinWidth=110.dp)
        else edit()
    }
    LaunchedEffect(w.status) { if(w.status.isNotBlank()) {delay(5200);w.status=""} }
    LaunchedEffect(w.autosaveEnabled,w.autosaveInterval) {
        while(w.autosaveEnabled) {
            delay(w.autosaveInterval*1000L)
            w.autosaveFiles()
        }
    }
    // One continuous wash underneath the rails, toolbar and all split gaps.
    Box(Modifier.fillMaxSize().drawBehind {
        // Let more desktop colour through the system blur while keeping the panels opaque.
        drawRect(if(acrylic) p.title.copy(alpha=if(p.dark) .58f else .73f) else p.title)
        val glow=if(acrylic) .24f else .15f
        drawRect(Brush.radialGradient(
            colors=listOf(p.accent.copy(glow),p.accent.copy(glow*.4f),p.accent.copy(0f)),
            center=androidx.compose.ui.geometry.Offset(145.dp.toPx(),-12.dp.toPx()),
            radius=455.dp.toPx()))
    }) {
        Column {
            Toolbar(w,bar)
            Box(Modifier.weight(1f)) {
                drag.Host {
                    Row(Modifier.fillMaxSize()) {
                        CompositionLocalProvider(LocalOnBackdrop provides true) { Rail(w,drag) }
                        Box(Modifier.weight(1f)) {
                            val drawer=w.drawer
                            if(drawer!=null) HorizontalSplitLayout(first={SurfacePanel {ProjectPanel(w,drawer,drag)}},
                                second=body,state=files,dividerStyle=gap,firstPaneMinWidth=165.dp,secondPaneMinWidth=380.dp)
                            else body()
                        }
                        CompositionLocalProvider(LocalOnBackdrop provides true) { Rail(w,drag,right=true) }
                    }
                }
            }
            Status(w)
        }
        if(w.finder) QuickOpen(w)
    }
}
