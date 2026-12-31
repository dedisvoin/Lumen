@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class,androidx.compose.foundation.ExperimentalFoundationApi::class)
package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import androidx.compose.ui.unit.*
import com.jetbrains.WindowDecorations.CustomTitleBar
import org.jetbrains.jewel.ui.component.ActionButton
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.component.Text

private class TitleBarRegions(private val bar:CustomTitleBar?) : MouseAdapter() {
    // Compose reports bounds in pixels, AWT mouse coordinates are in logical units.
    private val controls=mutableMapOf<Any,Rect>()

    @Composable fun Control(content:@Composable ()->Unit) {
        val key=remember { Any() }
        DisposableEffect(key) { onDispose { controls.remove(key) } }
        Box(Modifier.onGloballyPositioned { controls[key]=it.boundsInWindow() }) { content() }
    }

    private fun update(event:MouseEvent) {
        val transform=event.component.graphicsConfiguration?.defaultTransform ?: return
        val point=Offset(
            (event.x*transform.scaleX).toFloat(),(event.y*transform.scaleY).toFloat())
        bar?.forceHitTest(controls.values.any { it.contains(point) })
    }

    override fun mousePressed(e:MouseEvent) = update(e)
    override fun mouseReleased(e:MouseEvent) = update(e)
    override fun mouseMoved(e:MouseEvent) = update(e)
    override fun mouseDragged(e:MouseEvent) = update(e)
}

private val toolbarButtonSize=Ui.toolbarButton.dp

@Composable private fun ToolbarAction(glyph:Glyph,label:String,iconSize:Int=20,onClick:()->Unit) {
    // The tooltip overload applies the size to its wrapper, leaving a smaller button at the top left.
    Tooltip(tooltip={ Text(label) }) {
        ActionButton(onClick=onClick,focusable=false,style=toolButtonStyle(overBlur=true),
            modifier=Modifier.size(toolbarButtonSize).semantics { contentDescription=label },
            contentPadding=PaddingValues(0.dp)) {
            IconLine(glyph,size=iconSize)
        }
    }
}

@Composable fun Toolbar(w:Workspace,bar:CustomTitleBar?) {
    val regions=remember(bar) { TitleBarRegions(bar) }
    val window=bar?.containingWindow
    DisposableEffect(window,regions) {
        window?.addMouseListener(regions)
        window?.addMouseMotionListener(regions)
        onDispose {
            window?.removeMouseListener(regions)
            window?.removeMouseMotionListener(regions)
        }
    }
    val p=palette
    var project by remember { mutableStateOf(false) }
    var runs by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(Ui.titleHeight)) {
        val compact=maxWidth<940.dp
        val inset=if(bar==null) 6.dp else bar.rightInset.coerceAtLeast(138f).dp
        Row(Modifier.fillMaxSize().padding(start=6.dp,end=inset),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            regions.Control {
                ToolbarAction(Glyph.Menu,"Main menu") {w.menu=true}
                if(w.menu) AppMenu(w)
            }
            regions.Control {
                ActionButton(onClick={project=true},modifier=Modifier.height(toolbarButtonSize).testTag("project-selector"),focusable=false,
                    style=toolButtonStyle(overBlur=true),
                    contentPadding=PaddingValues(horizontal=8.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(21.dp).background(p.accent,RoundedCornerShape(4.dp)),contentAlignment=Alignment.Center) {
                            Txt(w.dir.name.take(2).uppercase(),c=p.onAccent,size=11,bold=true)
                        }
                        Txt(w.dir.name.ifBlank { w.dir.path },Modifier.widthIn(max=if(compact)88.dp else 170.dp))
                        IconLine(Glyph.Down,p.muted,13)
                    }
                }
                if(project) MenuList({project=false}) {
                    command("Open project…",w.prefs.keyFor("Ctrl+Shift+O")){project=false;w.pickDir()}
                    command("Open file…",w.prefs.keyFor("Ctrl+O")){project=false;w.choose()?.let { w.open(it) }}
                    command("Project tool window",w.prefs.keyFor("Ctrl+B")){project=false;w.toggle(Drawer.Files)}
                }
            }
            Spacer(Modifier.weight(1f))
            regions.Control {
                ActionButton(onClick={runs=true},modifier=Modifier.height(toolbarButtonSize).testTag("run-selector"),focusable=false,
                    style=toolButtonStyle(overBlur=true),
                    contentPadding=PaddingValues(horizontal=7.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        val target=w.active
                        if(target!=null) FileBadge(target.name)
                        Txt(target?.name ?: "Run configurations",Modifier.widthIn(max=if(compact)110.dp else 200.dp))
                        IconLine(Glyph.Down,p.muted,13)
                    }
                }
                if(runs) MenuList({runs=false}) {
                    if(w.active?.isLumen==true) {
                        command("Check Lumen"){runs=false;w.run("")}
                        command("Build executable","F6"){runs=false;w.run("-build")}
                        command("Benchmark"){runs=false;w.run("-bench")}
                    }
                    if(w.active!=null) command("Run current file","F5"){runs=false;w.run()}
                    command("Tasks…",w.prefs.keyLabel("run.task_run")){runs=false;w.taskPanel=true}
                }
            }
            regions.Control {
                if(w.output.running) ToolbarAction(Glyph.Stop,"Stop  Shift+F5"){w.output.stop()}
                else ToolbarAction(Glyph.Play,"Run  F5") {
                    if(w.active!=null) w.run() else {w.taskPanel=true}
                }
            }
            regions.Control { ToolbarAction(Glyph.More,"Run actions",iconSize=16){runs=true} }
            Spacer(Modifier.width(if(compact)8.dp else 36.dp))
            regions.Control { ToolbarAction(Glyph.Search,"Go to file  "+w.prefs.keyFor("Ctrl+P")){w.finder=true} }
            regions.Control { ToolbarAction(Glyph.Gear,"Settings  "+w.prefs.keyFor("Ctrl+,")){w.settingsTab()} }
        }
    }
}

@Composable fun Rail(w:Workspace,drag:TabDrag,right:Boolean=false) {
    Column(Modifier.width(42.dp).fillMaxHeight().padding(vertical=3.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        if(right) {
            fun side(mode:Extra) {
                if(w.extra==mode && !w.settings) w.closeSide()
                else w.preview(mode)
            }
            if(w.active?.isLumen==true) Tool(Glyph.Code,"C++ preview",w.extra==Extra.Cpp && !w.settings,Ui.toolbarButton){side(Extra.Cpp)}
            if(w.active!=null) Tool(Glyph.Camera,"CodeSnap",w.extra==Extra.Snap && !w.settings,Ui.toolbarButton){side(Extra.Snap)}
            if(w.panes.current.items.isNotEmpty()) Tool(Glyph.Split,"Split editor",dim=Ui.toolbarButton){w.split()}
            if(w.panes.root is PaneSplit) Tool(Glyph.Minus,"Unsplit editor",dim=Ui.toolbarButton){w.unsplit(w.panes.current)}
            return@Column
        }
        Tool(Glyph.Files,"Project  "+w.prefs.keyFor("Ctrl+B"),w.drawer==Drawer.Files,Ui.toolbarButton){w.toggle(Drawer.Files)}
        Tool(Glyph.Tree,"Structure  "+w.prefs.keyFor("Ctrl+Q"),w.drawer==Drawer.Symbols,Ui.toolbarButton){w.toggle(Drawer.Symbols)}
        Tool(Glyph.Bookmark,"Bookmarks  "+w.prefs.keyFor("Ctrl+Shift+B"),w.drawer==Drawer.Bookmarks,Ui.toolbarButton){w.toggle(Drawer.Bookmarks)}
        Spacer(Modifier.weight(1f))
        Tool(Glyph.Find,"Find in files  "+w.prefs.keyFor("Ctrl+Shift+F"),w.bottom==Bottom.Find,Ui.toolbarButton){w.toggle(Bottom.Find)}
        Tool(Glyph.Build,"Tasks  "+w.prefs.keyLabel("run.task_run"),w.taskPanel,Ui.toolbarButton){w.taskPanel=!w.taskPanel}
        Tool(Glyph.Run,"Run output",w.bottom==Bottom.Output,Ui.toolbarButton){w.toggle(Bottom.Output)}
        Box(drag.railTarget()) {
            Tool(Glyph.Terminal,"Terminal  "+w.prefs.keyFor("Ctrl+`").replace("`","backtick"),w.bottom==Bottom.Terminal || drag.returningTerminal,Ui.toolbarButton){w.toggle(Bottom.Terminal)}
        }
        Tool(Glyph.Alert,"Problems  "+w.prefs.keyFor("Ctrl+M"),w.bottom==Bottom.Problems,Ui.toolbarButton,
            color=if(w.active?.analysis?.issues?.isNotEmpty()==true)palette.red else Color.Unspecified) { w.toggle(Bottom.Problems) }
    }
}

@Composable fun Status(w:Workspace) {
    val p=palette
    val d=w.active
    Row(Modifier.fillMaxWidth().height(Ui.statusHeight).padding(horizontal=13.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
        Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            if(w.status.isNotBlank()) Txt(w.status,c=p.muted,size=12)
            else {
                Txt(w.dir.name,Modifier.clickable {w.toggle(Drawer.Files)},p.muted,12)
                if(w.settings) { IconLine(Glyph.Arrow,p.muted,12);Txt("Settings",size=12) }
                else if(d!=null) {
                    val path=d.path
                    if(path!=null && path.startsWith(w.dir)) {
                        for(part in path.relativeTo(w.dir).toPath().toList().dropLast(1).takeLast(3)) {
                            IconLine(Glyph.Arrow,p.muted,12)
                            Txt(part.toString(),c=p.muted,size=12)
                        }
                    }
                    IconLine(Glyph.Arrow,p.muted,12)
                    FileBadge(d.name)
                    Txt(d.name,c=p.muted,size=12)
                }
            }
        }
        if(d!=null && !w.settings) {
            if(d.language.isNotEmpty() && w.prefs.lsp) {
                val state=w.service(d).state
                Tooltip(tooltip={Text(d.language+" · "+state)}) {
                    Box(Modifier.size(6.dp).background(if(state=="Ready")p.green else p.warn,androidx.compose.foundation.shape.CircleShape))
                }
            }
            val count=d.value.selection.length
            Txt((d.row+1).toString()+":"+(d.col+1)+(if(count>0)" ("+count+" chars)" else ""),c=p.muted,size=12)
            Txt(if(d.eol=="\r\n")"CRLF" else "LF",c=p.muted,size=12)
            Txt("UTF-8",c=p.muted,size=12)
            Txt(w.prefs.tabSize.toString()+" spaces",Modifier.clickable {w.settingsTab()},p.muted,12)
            val writable=remember(d.path,w.refresh){d.path?.canWrite()!=false}
            IconLine(if(writable) Glyph.Unlock else Glyph.Lock,p.muted,14)
        }
    }
}
