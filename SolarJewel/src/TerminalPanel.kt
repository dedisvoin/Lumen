package solar

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.jediterm.terminal.ui.JediTermWidget
import org.jetbrains.jewel.ui.component.PopupMenu
import org.jetbrains.jewel.ui.component.Text
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities

// Keep the Jewel menu above the toolbar, outside the native Swing surface.
private object ShellMenuPosition:PopupPositionProvider {
    override fun calculatePosition(anchorBounds:IntRect,windowSize:IntSize,layoutDirection:LayoutDirection,
                                   popupContentSize:IntSize)=IntOffset(
        anchorBounds.left.coerceIn(0,maxOf(0,windowSize.width-popupContentSize.width)),
        maxOf(0,anchorBounds.top-popupContentSize.height))
}

@Composable
private fun RowScope.ShellTabs(tabs:TerminalTabs,tab:TerminalSession,drag:TabDrag) {
    val p=palette
    val shells=tabs.docked
    val scroll=rememberLazyListState()
    LaunchedEffect(tab) {
        val index=shells.indexOf(tab)
        if(index>=0 && scroll.layoutInfo.visibleItemsInfo.none {
            it.index==index && it.offset>=0 && it.offset+it.size<=scroll.layoutInfo.viewportEndOffset
        }) scroll.scrollToItem(index)
    }
    LazyRow(Modifier.weight(1f,fill=false),state=scroll,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
        items(shells,key={ it.title }) { item ->
            val selected=item===tab
            val focused=selected && tabs.focusTarget===item
            Row(drag.source(item).tabSurface(selected,focused).pick { tabs.select(item) }
                .padding(start=10.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(6.dp).background(when {
                    item.error!=null -> p.red
                    item.running -> p.green
                    else -> p.muted
                },CircleShape))
                Txt(item.title,c=if(focused)p.accent else p.fg)
                Tool(Glyph.Close,"Close "+item.title,dim=Ui.closeButton,color=p.muted,hoverColor=p.accent) { tabs.close(item) }
                drag.TerminalMenu(item)
            }
        }
    }
    Tool(Glyph.Plus,"New terminal  Ctrl+Shift+T") { tabs.open() }
    var menu by remember { mutableStateOf(false) }
    Box {
        Tool(Glyph.Down,"Choose shell",dim=22) { menu=true }
        if(menu) PopupMenu({menu=false;true},ShellMenuPosition) {
            ShellProfile.entries.forEach { profile ->
                command(profile.label) { menu=false;tabs.open(profile) }
            }
        }
    }
}

@Composable
fun TerminalToolWindow(w:Workspace,drag:TabDrag,run:TerminalSession?=null) {
    val p=palette
    val session=run ?: w.terminal.selected ?: return
    val view=session.widget
    Column((if(run==null) drag.terminalTarget() else Modifier).fillMaxSize().background(p.bg)) {
        Row(Modifier.panelHeader(8.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
            val handle=if(run==null) drag.terminalTitle(session) else Modifier
            Txt(if(run==null)"Terminal" else "Run",handle.padding(horizontal=6.dp),bold=true)
            Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                if(run==null) ShellTabs(w.terminal,session,drag)
                else Box(Modifier.widthIn(max=210.dp).tabSurface(true,w.terminal.focusTarget===run)
                    .padding(horizontal=10.dp),contentAlignment=Alignment.CenterStart) {
                    Txt(run.title,c=if(w.terminal.focusTarget===run) p.accent else p.fg)
                }
            }
            when {
                session.stopped -> Txt("Stopped",c=p.muted)
                session.error!=null -> Txt("Failed to start",c=p.red)
                session.exitCode!=null -> Txt("Exit code "+session.exitCode,c=if(session.exitCode==0)p.green else p.red)
                view==null -> Txt("Starting…",c=p.muted)
            }
            if(view!=null) {
                Tool(Glyph.Search,"Find in console  Ctrl+F") {
                    view.actions.firstOrNull { it.name=="Find" }?.actionPerformed(null)
                }
                Tool(Glyph.Clear,"Clear console  Ctrl+L") {
                    view.terminalPanel.clearBuffer()
                    session.focus()
                }
            }
            if(run==null) Tool(Glyph.Refresh,"Restart shell") { w.terminal.restart(session) }
            if(session.running) Tool(Glyph.Stop,if(run==null)"Stop shell" else "Stop  Shift+F5",color=p.red) {
                session.stop()
            }
            Tool(Glyph.Minus,"Hide tool window") { w.toggle(w.bottom ?: return@Tool) }
        }
        HRule()
        TerminalViewport(w,drag,session,run=run!=null)
    }
}

// Native Swing surfaces cover Compose drop zones and menus. While an overlay
// is open, display a single frame at device resolution and keep the PTY alive.
private fun JediTermWidget.frame():androidx.compose.ui.graphics.ImageBitmap? {
    if(!isShowing || width<=0 || height<=0) return null
    val scale=graphicsConfiguration.defaultTransform
    val image=BufferedImage((width*scale.scaleX).toInt(),(height*scale.scaleY).toInt(),BufferedImage.TYPE_INT_ARGB_PRE)
    val g=image.createGraphics()
    try {
        g.transform(scale)
        printAll(g)
    } finally { g.dispose() }
    return image.toComposeImageBitmap()
}

@Composable
fun TerminalViewport(w:Workspace,drag:TabDrag,session:TerminalSession,group:TabGroup?=null,run:Boolean=false) {
    val p=palette
    session.error?.let { Text(it,Modifier.padding(12.dp),color=p.red);return }
    val view=session.widget ?: return
    val family=w.prefs.font
    val size=w.prefs.terminalSize
    val inactive=if(group==null) !w.bottomFocused else w.bottomFocused || group!==w.panes.current
    val dim=if(inactive && w.prefs.spotlight && !w.prefs.keepTerminal)
        (if(p.dark) w.prefs.dimDark else w.prefs.dimLight) else 0
    val bounds=Modifier.fillMaxSize().background(p.bg).padding(start=9.dp,end=5.dp,top=5.dp,bottom=4.dp)
    key(view) {
        Box(Modifier.fillMaxSize()) {
            val preview=drag.previewTerminals
            if(preview) {
                val frame=remember { view.frame() }
                Box(bounds.clipToBounds()) {
                    if(frame!=null) Image(frame,null,Modifier.fillMaxSize(),alignment=Alignment.TopStart,contentScale=ContentScale.None)
                }
            }
            // Clip only the Swing host. The child keeps its measured size, PTY
            // dimensions and keyboard focus while Compose draws above it.
            val clip=Modifier.clipToBounds().layout { measurable,c ->
                val child=measurable.measure(c)
                layout(if(preview) 0 else child.width,child.height) { child.place(0,0) }
            }
            SwingPanel(modifier=clip.then(bounds),factory={ view },update={ session.applyAppearance(p,family,size,dim) })
            LaunchedEffect(view) {
                withFrameNanos { }
                session.applyFocus()
            }
            DisposableEffect(view) {
                val manager=KeyboardFocusManager.getCurrentKeyboardFocusManager()
                val focus=object:FocusAdapter() {
                    override fun focusGained(e:FocusEvent) {
                        val target=w.terminal.focusTarget
                        // AWT can temporarily focus a sibling as the previous host is removed.
                        if(target!=null && target!==session && e.cause==FocusEvent.Cause.UNKNOWN) return
                        w.terminal.focusTarget=session
                        if(group!=null && group.selected===session) w.focusGroup(group)
                        if(group==null) w.bottomFocused=true
                    }
                }
                view.terminalPanel.addFocusListener(focus)
                val shortcuts=KeyEventDispatcher { e ->
                    if(e.id!=KeyEvent.KEY_PRESSED || !SwingUtilities.isDescendingFrom(e.component,view))
                        return@KeyEventDispatcher false
                    when {
                        e.keyCode==KeyEvent.VK_ESCAPE && drag.cancelDrag() -> Unit
                        !run && group==null && e.isAltDown && e.isShiftDown && e.keyCode==KeyEvent.VK_ENTER ->
                            w.terminal.openInEditor(session)
                        w.prefs.keyLabel("view.new_terminal").equals(chord(e.keyCode,e.isControlDown,e.isAltDown,e.isShiftDown),true) -> w.toggle(Bottom.Terminal)
                        e.keyCode==KeyEvent.VK_F5 -> if(e.isShiftDown) w.output.stop() else w.run()
                        !run && e.isControlDown && e.isShiftDown && e.keyCode==KeyEvent.VK_T -> w.terminal.open(group=group)
                        !run && e.isControlDown && e.isShiftDown && e.keyCode==KeyEvent.VK_W -> w.terminal.close(session)
                        else -> return@KeyEventDispatcher false
                    }
                    true
                }
                manager.addKeyEventDispatcher(shortcuts)
                onDispose {
                    manager.removeKeyEventDispatcher(shortcuts)
                    view.terminalPanel.removeFocusListener(focus)
                }
            }
        }
    }
}
