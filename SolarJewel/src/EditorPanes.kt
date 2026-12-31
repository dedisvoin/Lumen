package solar

import androidx.compose.runtime.*
import com.google.gson.JsonObject

sealed interface EditorPane

class TabGroup : EditorPane {
    val items=mutableStateListOf<EditorTab>()
    var selected by mutableStateOf<EditorTab?>(null)
        private set

    fun select(tab:EditorTab) {
        if(tab !in items) items.add(tab)
        selected=tab
    }

    fun remove(tab:EditorTab) {
        val index=items.indexOf(tab)
        if(index<0) return
        items.removeAt(index)
        if(selected===tab) selected=items.getOrNull(index) ?: items.lastOrNull()
    }
}

class PaneSplit(val stacked:Boolean,first:EditorPane,second:EditorPane,var ratio:Float) : EditorPane {
    var first by mutableStateOf(first)
    var second by mutableStateOf(second)
}

// Each tab belongs to one leaf. Removing a leaf promotes its sibling, keeping
// the sibling's nested dividers, selection and other open tabs intact.
class EditorPanes {
    var root by mutableStateOf<EditorPane>(TabGroup())
        private set
    var current by mutableStateOf(root as TabGroup)
        private set

    private fun find(node:EditorPane=root,match:(TabGroup)->Boolean):TabGroup? = when(node) {
        is TabGroup -> node.takeIf(match)
        is PaneSplit -> find(node.first,match) ?: find(node.second,match)
    }
    fun owner(tab:EditorTab)=find { tab in it.items }
    fun contains(group:TabGroup)=find { it===group }!=null
    fun focus(group:TabGroup) { if(contains(group)) current=group }

    fun layout(node:EditorPane=root):Map<String,Any?> = when(node) {
        is TabGroup -> mapOf("tabs" to node.items.filterIsInstance<Document>().mapNotNull { it.path?.path },
            "selected" to (node.selected as? Document)?.path?.path)
        is PaneSplit -> mapOf("stacked" to node.stacked,"ratio" to node.ratio,
            "first" to layout(node.first),"second" to layout(node.second))
    }

    fun restore(layout:JsonObject,open:List<Document>) {
        val remaining=open.associateBy { it.path?.path }.toMutableMap()
        fun read(node:JsonObject,depth:Int):EditorPane? {
            if(depth>32) return null
            if(node.has("first")) {
                val a=read(node.obj("first"),depth+1)
                val b=read(node.obj("second"),depth+1)
                if(a==null || b==null) return a ?: b
                val ratio=node.str("ratio").toFloatOrNull()?.takeIf { it in 0.05f..0.95f } ?: .5f
                return PaneSplit(node.flag("stacked"),a,b,ratio)
            }
            val group=TabGroup()
            for(path in node.array("tabs")) if(path.isJsonPrimitive) remaining.remove(path.asString)?.let(group::select)
            group.items.firstOrNull { (it as Document).path?.path==node.str("selected") }?.let(group::select)
            return group.takeIf { it.items.isNotEmpty() }
        }
        val restored=read(layout,0) ?: return
        root=restored
        current=checkNotNull(find(root) { true })
        current.items.addAll(remaining.values)
    }

    private fun parent(child:EditorPane,node:EditorPane=root):PaneSplit? {
        if(node !is PaneSplit) return null
        if(node.first===child || node.second===child) return node
        return parent(child,node.first) ?: parent(child,node.second)
    }

    private fun replace(old:EditorPane,new:EditorPane) {
        if(root===old) { root=new;return }
        val p=checkNotNull(parent(old))
        if(p.first===old) p.first=new else p.second=new
    }

    private fun prune(group:TabGroup):TabGroup? {
        val p=parent(group) ?: return null
        val sibling=if(p.first===group) p.second else p.first
        replace(p,sibling)
        val neighbor=checkNotNull(find(sibling) { true })
        if(current===group) current=neighbor
        return neighbor
    }

    fun remove(tab:EditorTab) {
        val group=owner(tab) ?: return
        group.remove(tab)
        if(group.items.isEmpty()) prune(group)
    }

    fun merge(group:TabGroup) {
        val target=prune(group) ?: return
        target.items.addAll(group.items)
        group.selected?.let(target::select)
        current=target
    }

    fun split(target:TabGroup,edge:SplitEdge,ratio:Float):TabGroup {
        val group=TabGroup()
        val first=if(edge.first) group else target
        val second=if(edge.first) target else group
        replace(target,PaneSplit(edge.stacked,first,second,ratio))
        current=group
        return group
    }

    fun place(tab:EditorTab,target:TabGroup,edge:SplitEdge?=null,ratio:Float=.5f) {
        if(!contains(target)) return
        val source=owner(tab)
        if(source===target && (edge==null || target.items.size==1)) {
            current=target
            target.select(tab)
            return
        }
        source?.remove(tab)
        if(source!=null && source.items.isEmpty()) prune(source)
        val destination=if(edge!=null && target.items.isNotEmpty()) split(target,edge,ratio) else target
        destination.select(tab)
        current=destination
    }
}
