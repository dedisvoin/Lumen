@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class,androidx.compose.foundation.ExperimentalFoundationApi::class)
package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import androidx.compose.ui.unit.*
import com.jetbrains.WindowDecorations.CustomTitleBar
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
    BoxWithConstraints(Modifier.fillMaxWidth().height(44.dp)) {
        val compact=maxWidth<940.dp
        val inset=if(bar==null) 6.dp else bar.rightInset.coerceAtLeast(138f).dp
        Row(Modifier.fillMaxSize().padding(start=6.dp,end=inset),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            regions.Control {
                Tool(Glyph.Menu,"Main menu",dim=32) {w.menu=true}
                if(w.menu) AppMenu(w)
            }
            regions.Control {
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(6.dp)).pick { project=true }.padding(horizontal=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(21.dp).background(p.accent,RoundedCornerShape(4.dp)),contentAlignment=Alignment.Center) {
                        Txt(w.dir.name.take(2).uppercase(),c=p.onAccent,size=11,bold=true)
                    }
                    Txt(w.dir.name.ifBlank { w.dir.path },Modifier.widthIn(max=if(compact)88.dp else 170.dp))
                    IconLine(Glyph.Down,p.muted,13)
                }
                if(project) MenuList({project=false}) {
                    command("Open project…","Ctrl+Shift+O"){project=false;w.pickDir()}
                    command("Open file…","Ctrl+O"){project=false;w.choose()?.let { w.open(it) }}
                    command("Project tool window","Ctrl+B"){project=false;w.toggle(Drawer.Files)}
                }
            }
            Spacer(Modifier.weight(1f))
            regions.Control {
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(6.dp)).pick { runs=true }.padding(horizontal=7.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    val target=w.active
                    if(target!=null) FileBadge(target.name)
                    Txt(target?.name ?: "Run configurations",Modifier.widthIn(max=if(compact)110.dp else 200.dp))
                    IconLine(Glyph.Down,p.muted,13)
                }
                if(runs) MenuList({runs=false}) {
                    if(w.active?.isLumen==true) {
                        command("Check Lumen"){runs=false;w.run("")}
                        command("Build executable","F6"){runs=false;w.run("-build")}
                        command("Benchmark"){runs=false;w.run("-bench")}
                    }
                    if(w.active!=null) command("Run current file","F5"){runs=false;w.run()}
                    command("Tasks…","Alt+T"){runs=false;w.taskPanel=true;w.settings=false}
                }
            }
            regions.Control {
                if(w.output.running) Tool(Glyph.Stop,"Stop  Shift+F5",dim=32){w.output.stop()}
                else Tool(Glyph.Play,"Run  F5",dim=32) {
                    if(w.active!=null) w.run() else {w.taskPanel=true;w.settings=false}
                }
            }
            regions.Control { Tool(Glyph.More,"Run actions",dim=30){runs=true} }
            Spacer(Modifier.width(if(compact)8.dp else 36.dp))
            regions.Control { Tool(Glyph.Search,"Go to file  Ctrl+P",dim=32){w.finder=true} }
            regions.Control { Tool(Glyph.Gear,"Settings  Ctrl+,",dim=32){w.settingsTab()} }
        }
    }
}

@Composable fun Rail(w:Workspace,right:Boolean=false) {
    Column(Modifier.width(42.dp).fillMaxHeight().padding(vertical=3.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        if(right) {
            fun side(mode:Extra) {
                if(w.extra==mode && !w.settingsInMain) w.closeSide()
                else w.preview(mode)
            }
            if(w.active?.isLumen==true) Tool(Glyph.Code,"C++ preview",w.extra==Extra.Cpp && !w.settings,32){side(Extra.Cpp)}
            if(w.active!=null) Tool(Glyph.Camera,"CodeSnap",w.extra==Extra.Snap && !w.settings,32){side(Extra.Snap)}
            if(w.canSplit) Tool(Glyph.Split,"Split editor",w.extra==Extra.Split && !w.settingsInMain,32){side(Extra.Split)}
            return@Column
        }
        Tool(Glyph.Files,"Project  Ctrl+B",w.drawer==Drawer.Files,32){w.toggle(Drawer.Files)}
        Tool(Glyph.Tree,"Structure  Ctrl+Q",w.drawer==Drawer.Symbols,32){w.toggle(Drawer.Symbols)}
        Tool(Glyph.Bookmark,"Bookmarks  Ctrl+Shift+B",w.drawer==Drawer.Bookmarks,32){w.toggle(Drawer.Bookmarks)}
        Spacer(Modifier.weight(1f))
        Tool(Glyph.Find,"Find in files  Ctrl+Shift+F",w.bottom==Bottom.Find,32){w.toggle(Bottom.Find)}
        Tool(Glyph.Build,"Tasks  Alt+T",w.taskPanel,32){w.taskPanel=!w.taskPanel;w.settings=false}
        Tool(Glyph.Run,"Run output",w.bottom==Bottom.Output,32){w.toggle(Bottom.Output)}
        Tool(Glyph.Terminal,"Terminal  Ctrl+backtick",w.bottom==Bottom.Terminal,32){w.toggle(Bottom.Terminal)}
        Tool(Glyph.Alert,"Problems  Ctrl+M",w.bottom==Bottom.Problems,32,
            color=if(w.active?.analysis?.issues?.isNotEmpty()==true)palette.red else Color.Unspecified) { w.toggle(Bottom.Problems) }
    }
}

@Composable fun Status(w:Workspace) {
    val p=palette
    val d=w.active
    Row(Modifier.fillMaxWidth().height(26.dp).padding(horizontal=13.dp),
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
