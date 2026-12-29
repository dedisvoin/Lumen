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
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.*

// Keep the drop surface local to the editor, excluding the project tree and tool windows.
class TabDrag(private val w:Workspace) {
    private var area:LayoutCoordinates?=null
    private var secondary:LayoutCoordinates?=null
    private data class Drag(val tab:EditorTab,val fromSecondary:Boolean,val position:Offset)
    private data class Drop(val edge:SplitEdge,val fraction:Float,val merge:Boolean=false)
    private var drag by mutableStateOf<Drag?>(null)

    val secondaryPane=Modifier.onGloballyPositioned { secondary=it }

    // Both the preview and mouse release use the same normalized distances.
    // Near the corners the closest edge wins, even on a wide editor.
    private fun destination(item:Drag):Drop? {
        val host=area?.takeIf { it.isAttached } ?: return null
        val size=host.size
        if(size.width==0 || size.height==0) return null
        val x=item.position.x/size.width
        val y=item.position.y/size.height
        if(x !in 0f..1f || y !in 0f..1f) return null
        val dx=minOf(x,1f-x)
        val dy=minOf(y,1f-y)
        val stacked=dy<dx
        fun edge(first:Boolean)=if(stacked) {
            if(first) SplitEdge.Top else SplitEdge.Bottom
        } else if(first) SplitEdge.Left else SplitEdge.Right

        val pane=secondary?.takeIf { it.isAttached && w.extra==Extra.Split }
        if(pane!=null && stacked==w.splitEdge.stacked) {
            val bounds=host.localBoundingBoxOf(pane)
            if(bounds.contains(item.position)==item.fromSecondary) return null
            val fraction=if(stacked) bounds.height/size.height else bounds.width/size.width
            return if(item.fromSecondary) Drop(edge(!w.splitEdge.first),1f-fraction,merge=true)
                   else Drop(w.splitEdge,fraction)
        }
        if(minOf(dx,dy)>.36f) return null
        val first=(if(stacked) y else x)<.5f
        val ratio=if(stacked) w.prefs.stackedRatio else w.prefs.splitRatio
        return Drop(edge(first),if(first) ratio else 1f-ratio)
    }

    @Composable fun source(d:EditorTab,fromSecondary:Boolean=false):Modifier {
        var tab by remember { mutableStateOf<LayoutCoordinates?>(null) }
        return Modifier.testTag("tab:"+d.name).onGloballyPositioned { tab=it }.pointerInput(d,fromSecondary) {
            // Let Jewel handle ordinary clicks, including the tab close button.
            val threshold=5.dp.toPx()
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                if(!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                var started=false
                try {
                    while(true) {
                        val event=awaitPointerEvent(PointerEventPass.Initial)
                        val change=event.changes.firstOrNull { it.id==down.id } ?: break
                        if(!started) {
                            if(!change.pressed) break
                            if((change.position-down.position).getDistance()<threshold) continue
                        } else if(drag==null) break
                        val origin=tab?.takeIf { it.isAttached } ?: break
                        val target=area?.takeIf { it.isAttached } ?: break
                        change.consume()
                        started=true
                        val item=Drag(d,fromSecondary,target.localPositionOf(origin,change.position))
                        drag=item
                        if(!change.pressed) {
                            val drop=destination(item)
                            if(drop!=null) w.dropTab(d,drop.edge,drop.merge)
                            break
                        }
                    }
                } finally {
                    if(started) drag=null
                }
            }
        }
    }

    @Composable fun Host(content:@Composable ()->Unit) {
        val focused=LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(focused) { if(!focused) drag=null }
        Box(Modifier.fillMaxSize().testTag("editor-area").clipToBounds().onGloballyPositioned { area=it }
            .onPreviewKeyEvent {
                if(it.key==Key.Escape && it.type==KeyEventType.KeyDown && drag!=null) {
                    drag=null
                    true
                } else false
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
        val drop=destination(item)
        if(drop!=null && w.canSplit) {
            val edge=drop.edge
            val position=when(edge) {
                SplitEdge.Left -> Alignment.CenterStart
                SplitEdge.Right -> Alignment.CenterEnd
                SplitEdge.Top -> Alignment.TopCenter
                SplitEdge.Bottom -> Alignment.BottomCenter
            }
            val preview=if(edge.stacked) Modifier.fillMaxWidth().fillMaxHeight(drop.fraction)
                        else Modifier.fillMaxHeight().fillMaxWidth(drop.fraction)
            Spacer(Modifier.align(position).then(preview).padding(3.dp).testTag("tab-drop-zone")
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
            if(item.tab===SettingsTab) IconLine(Glyph.Gear) else FileBadge(item.tab.name)
            Txt(item.tab.name,Modifier.widthIn(max=190.dp),p.accent)
        }
    }
}
