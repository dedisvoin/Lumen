package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.*
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.SwingUtilities

// Use a single coordinate space for editor groups and terminal tabs in the tool window.
class TabDrag(private val w:Workspace) {
    private var area:LayoutCoordinates?=null
    private var terminalPanel:LayoutCoordinates?=null
    private var terminalButton:LayoutCoordinates?=null
    private val panes=mutableMapOf<TabGroup,LayoutCoordinates>()
    private data class Drag(val tab:EditorTab?,val file:File?,val position:Offset)
    private data class Drop(val group:TabGroup?,val edge:SplitEdge?,val bounds:Rect)
    private var drag by mutableStateOf<Drag?>(null)
    var menuGroup by mutableStateOf<TabGroup?>(null)
    private var terminalMenu by mutableStateOf<TerminalSession?>(null)
    val previewTerminals by derivedStateOf {
        drag!=null || menuGroup!=null || terminalMenu!=null || w.menu || w.finder
    }

    @Composable fun TerminalMenu(tab:TerminalSession) {
        if(terminalMenu!==tab) return
        DisposableEffect(tab) { onDispose { if(terminalMenu===tab) terminalMenu=null } }
        MenuList({ terminalMenu=null }) {
            if(w.panes.owner(tab)==null) command("Open as Editor Tab","Alt+Shift+Enter") {
                terminalMenu=null
                w.terminal.openInEditor(tab)
            } else command("Return to Tool Window") {
                terminalMenu=null
                w.terminal.dock(tab)
            }
            command("Close terminal","Ctrl+Shift+W") { terminalMenu=null;w.terminal.close(tab) }
        }
    }
    val returningTerminal by derivedStateOf {
        val tab=drag?.tab as? TerminalSession
        tab!=null && w.panes.owner(tab)!=null
    }

    fun terminalTarget()=Modifier.onGloballyPositioned { terminalPanel=it }
    fun railTarget()=Modifier.onGloballyPositioned { terminalButton=it }

    @Composable fun target(group:TabGroup):Modifier {
        DisposableEffect(group) { onDispose { panes.remove(group) } }
        return Modifier.onGloballyPositioned { panes[group]=it }
    }

    // Hit-test in leaf coordinates, so a nested pane has all four edges of its own.
    private fun Density.destination(item:Drag):Drop? {
        val host=area?.takeIf { it.isAttached } ?: return null
        if(item.tab is TerminalSession && w.panes.owner(item.tab)!=null) {
            for(coords in listOfNotNull(terminalPanel,terminalButton)) {
                if(!coords.isAttached) continue
                val rect=host.localBoundingBoxOf(coords)
                if(rect.contains(item.position)) return Drop(null,null,rect)
            }
        }
        for((group,coords) in panes) {
            if(!coords.isAttached) continue
            val rect=host.localBoundingBoxOf(coords)
            if(!rect.contains(item.position)) continue
            val local=item.position-rect.topLeft
            val x=local.x/rect.width
            val y=local.y/rect.height
            val dx=minOf(x,1f-x)
            val dy=minOf(y,1f-y)
            val tab=item.tab ?: w.tabs.find { it.path==item.file }
            val same=tab!=null && tab in group.items
            if(group.items.isEmpty() || minOf(dx,dy)>.27f || !same && local.y<Ui.headerHeight.toPx()) {
                return if(same) null else Drop(group,null,rect)
            }
            if(same && group.items.size==1) return null
            val edge=if(dy<dx) {
                if(y<.5f) SplitEdge.Top else SplitEdge.Bottom
            } else if(x<.5f) SplitEdge.Left else SplitEdge.Right
            val ratio=w.splitRatio(edge)
            val splitX=rect.left+rect.width*ratio
            val splitY=rect.top+rect.height*ratio
            val bounds=when(edge) {
                SplitEdge.Left -> rect.copy(right=splitX)
                SplitEdge.Right -> rect.copy(left=splitX)
                SplitEdge.Top -> rect.copy(bottom=splitY)
                SplitEdge.Bottom -> rect.copy(top=splitY)
            }
            return Drop(group,edge,bounds)
        }
        return null
    }

    // Once a drag starts, follow the real mouse stream across Compose and Swing.
    // Moving a Swing cutout can make Compose report a release without a button-up.
    private var listener:AWTEventListener?=null
    private fun cancel() {
        listener?.let { Toolkit.getDefaultToolkit().removeAWTEventListener(it) }
        listener=null
        drag=null
    }

    fun cancelDrag():Boolean {
        if(drag==null) return false
        cancel()
        return true
    }

    private fun Density.begin(item:Drag) {
        cancel()
        val window=w.parent as? javax.swing.JFrame ?: return
        drag=item
        val handler=AWTEventListener { raw ->
            val event=raw as? MouseEvent ?: return@AWTEventListener
            val released=event.id==MouseEvent.MOUSE_RELEASED && event.button==MouseEvent.BUTTON1
            if(!released && event.id!=MouseEvent.MOUSE_DRAGGED) return@AWTEventListener
            val host=area?.takeIf { it.isAttached }
            if(host==null || SwingUtilities.getWindowAncestor(event.component)!==window) { cancel();return@AWTEventListener }
            val at=SwingUtilities.convertPoint(event.component,event.point,window.contentPane)
            val scale=window.graphicsConfiguration.defaultTransform
            val pos=Offset((at.x*scale.scaleX).toFloat(),(at.y*scale.scaleY).toFloat())-host.positionInWindow()
            val next=item.copy(position=pos)
            if(!released) {
                drag=next
            } else {
                val drop=destination(next)
                cancel()
                if(drop!=null) {
                    if(drop.group==null) w.terminal.dock(item.tab as TerminalSession)
                    else if(item.tab!=null) w.dropTab(item.tab,drop.group,drop.edge)
                    else w.dropFile(checkNotNull(item.file),drop.group,drop.edge)
                }
            }
        }
        listener=handler
        Toolkit.getDefaultToolkit().addAWTEventListener(handler,AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable fun source(d:EditorTab):Modifier {
        val handle=dragHandle(d,null)
        if(d !is TerminalSession) return handle
        return handle.onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) { event ->
            if(event.button==PointerButton.Secondary) {
                event.changes.first().consume()
                terminalMenu=d
            }
        }
    }
    @Composable fun terminalTitle(d:TerminalSession)=dragHandle(d,null,"terminal-title")
    @Composable fun fileSource(file:File)=dragHandle(null,file)
    @Composable private fun dragHandle(d:EditorTab?,file:File?,
        tag:String=if(d!=null) "tab:"+d.name else "project-file:"+file!!.path):Modifier {
        var tab by remember { mutableStateOf<LayoutCoordinates?>(null) }
        return Modifier.testTag(tag).onGloballyPositioned { tab=it }.pointerInput(d,file) {
            val threshold=5.dp.toPx()
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                if(!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                var started=false
                while(true) {
                    val event=awaitPointerEvent(PointerEventPass.Initial)
                    val change=event.changes.firstOrNull { it.id==down.id } ?: break
                    if(!started) {
                        if(!change.pressed) break
                        if((change.position-down.position).getDistance()<threshold) continue
                        val origin=tab?.takeIf { it.isAttached } ?: break
                        val target=area?.takeIf { it.isAttached } ?: break
                        begin(Drag(d,file,target.localPositionOf(origin,change.position)))
                        started=true
                    }
                    change.consume()
                    if(!change.pressed) break
                }
            }
        }
    }

    @Composable fun Host(content:@Composable ()->Unit) {
        val focused=LocalWindowInfo.current.isWindowFocused
        DisposableEffect(Unit) { onDispose { cancel() } }
        LaunchedEffect(focused) { if(!focused) cancel() }
        Box(Modifier.fillMaxSize().clipToBounds().onGloballyPositioned { area=it }
            .onPreviewKeyEvent {
                it.key==Key.Escape && it.type==KeyEventType.KeyDown && cancelDrag()
            }) {
            content()
            Overlay()
        }
    }

    @Composable private fun BoxScope.Overlay() {
        val item=drag ?: return
        val size=area?.takeIf { it.isAttached }?.size ?: return
        val p=palette
        val shape=RoundedCornerShape(9.dp)
        val drop=with(LocalDensity.current) { destination(item) }
        if(drop!=null) {
            val rect=drop.bounds
            Spacer(Modifier.offset { rect.topLeft.round() }
                .size(with(LocalDensity.current) { rect.size.toDpSize() })
                .padding(3.dp).testTag("tab-drop-zone")
                .background(p.accent.copy(.14f),shape).border(1.dp,p.accent,shape))
        }
        Row(Modifier.layout { measurable,constraints ->
            val badge=measurable.measure(constraints)
            val cursor=item.position.round()
            val dx=10.dp.roundToPx()
            val dy=12.dp.roundToPx()
            fun beside(at:Int,gap:Int,length:Int,limit:Int):Int =
                if(at+gap+length<=limit) at+gap else (at-gap-length).coerceAtLeast(0)
            layout(badge.width,badge.height) {
                badge.place(beside(cursor.x,dx,badge.width,size.width),beside(cursor.y,dy,badge.height,size.height))
            }
        }
            .shadow(8.dp,shape).background(p.panel,shape).border(1.dp,p.line,shape)
            .padding(vertical=7.dp,horizontal=10.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            val name=item.tab?.name ?: checkNotNull(item.file).name
            when(item.tab) {
                SettingsTab -> IconLine(Glyph.Gear)
                is TerminalSession -> IconLine(Glyph.Terminal)
                else -> FileBadge(name)
            }
            Txt(name,Modifier.widthIn(max=190.dp),p.accent)
        }
    }
}
