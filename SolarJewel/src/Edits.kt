package solar

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

internal fun String.normalizedLines()=if('\r' in this) replace("\r\n","\n").replace('\r','\n') else this

private fun closingPair(ch:Char)=when(ch) {
    '(' -> ')'
    '[' -> ']'
    '{' -> '}'
    '"','\'' -> ch
    else -> null
}

private fun String.escapedAt(at:Int):Boolean {
    var i=at
    while(i>0 && this[i-1]=='\\') i--
    return (at-i)%2==1
}

// Use the local token index even while LSP results are pending.
private fun Document.literalAt(at:Int):Mark? {
    val index=syntax.get(text,offsets)
    val token=index.tokens.getOrNull(index.index(at)-1) ?: return null
    if(token.until<at) return null
    if(token.kind=="string") {
        if(token.until==at && at>token.from+1 && text[at-1]==text[token.from] && !text.escapedAt(at-1)) return null
        return token
    }
    if(!token.kind.startsWith("comment")) return null
    if(token.until==at && text.startsWith("/*",token.from) && at>=token.from+4 && text.startsWith("*/",at-2)) return null
    return token
}

internal fun Document.typePair(ch:Char):Boolean {
    val close=closingPair(ch)
    if(close==null && ch !in ")]}") return false
    val range=value.selection
    val at=range.min
    if(!range.collapsed) {
        if(close==null) return false
        val wrapped=ch+text.substring(at,range.max)+close
        edit(TextFieldValue(text.replaceRange(at,range.max,wrapped),TextRange(range.start+1,range.end+1)))
        return true
    }
    val next=text.getOrNull(at)
    val quote=ch==close
    if(quote && text.escapedAt(at)) return false
    val literal=literalAt(at)
    if(next==ch && (if(quote) literal?.kind=="string" && text[literal.from]==ch else close==null && literal==null)) {
        edit(value.copy(selection=TextRange(at+1)))
        return true
    }
    if(close==null || literal!=null || next!=null && (next.isLetterOrDigit() || next=='_')) return false
    if(ch=='\'' && (language=="lisp" || text.getOrNull(at-1)?.isLetterOrDigit()==true)) return false
    onEditorInput(TextFieldValue(text.replaceRange(at,at,"$ch$close"),TextRange(at+1)))
    return true
}

internal fun Document.eraseEmptyPair():Boolean {
    val at=value.selection.end
    if(!value.selection.collapsed || at==0 || at==text.length) return false
    val open=text[at-1]
    if(closingPair(open)!=text[at] || literalAt(at-1)!=null) return false
    if((open=='\'' || open=='"') && text.escapedAt(at-1)) return false
    replace("",at-1,at+1)
    return true
}

internal fun Document.insertIndentedLine(width:Int) {
    val at=value.selection.min
    val line=text.substring(offsets[offsets.line(at)],at)
    val indent=line.takeWhile { it==' ' || it=='\t' }
    val inside=line.trimEnd().endsWith("{")
    val newline="\n"+indent+if(inside) " ".repeat(width) else ""
    if(inside && value.selection.collapsed && text.getOrNull(at)=='}' && literalAt(at)==null) {
        edit(TextFieldValue(text.replaceRange(at,at,newline+"\n"+indent),TextRange(at+newline.length)))
    } else replace(newline)
}

private fun Document.editLines(transform:(List<String>)->List<String>) {
    val selection=value.selection
    val first=offsets[offsets.line(selection.min)]
    val endRow=offsets.line(maxOf(selection.min,selection.max-1))
    val last=offsets.getOrNull(endRow+1)?.minus(1) ?: text.length
    val replacement=transform(text.substring(first,last).lines()).joinToString("\n")
    val newEnd=first+replacement.length
    val range=when {
        selection.collapsed -> TextRange((selection.end+newEnd-last).coerceIn(first,newEnd))
        selection.reversed -> TextRange(newEnd,first)
        else -> TextRange(first,newEnd)
    }
    edit(TextFieldValue(text.replaceRange(first,last,replacement),range))
    reveal++
}

internal fun Document.indentLines(width:Int,remove:Boolean)=editLines { lines ->
    lines.map { line ->
        if(!remove) " ".repeat(width)+line
        else if(line.startsWith('\t')) line.drop(1)
        else line.drop(line.take(width).takeWhile { it==' ' }.length)
    }
}

internal fun Document.toggleComments()=editLines { lines ->
    val marker=when(language) { "python" -> "#"; "lisp" -> ";"; else -> "//" }
    val nonBlank=lines.filter { it.isNotBlank() }
    val remove=nonBlank.isNotEmpty() && nonBlank.all { it.trimStart().startsWith(marker) }
    lines.map { line ->
        val body=line.trimStart()
        val indent=line.take(line.length-body.length)
        when {
            body.isEmpty() && lines.size>1 -> line
            remove -> indent+body.removePrefix(marker).removePrefix(" ")
            else -> indent+marker+" "+body
        }
    }
}

internal fun TextFieldValue.normalizedLines():TextFieldValue {
    if('\r' !in text) return this
    fun offset(at:Int)=text.substring(0,at).normalizedLines().length
    fun range(r:TextRange)=TextRange(offset(r.start),offset(r.end))
    return TextFieldValue(text.normalizedLines(),range(selection),composition?.let(::range))
}

// A single contiguous edit, in UTF-16 offsets, shared by history, line indexing and LSP.
internal data class Change(val start:Int,val removed:String,val inserted:String) {
    val end get()=start+removed.length
    val delta get()=inserted.length-removed.length
    fun shift(pos:Int)=when {
        pos<start -> pos
        pos>=end -> pos+delta
        else -> start
    }
    fun update(lines:IntArray):IntArray {
        val first=lines.line(start)+1
        val after=lines.line(end)+1
        val count=inserted.count { it=='\n' }
        if(first==after && count==0 && (delta==0 || first==lines.size)) return lines
        val result=IntArray(lines.size+first-after+count)
        lines.copyInto(result,0,0,first)
        var at=first
        inserted.forEachIndexed { i,c -> if(c=='\n') result[at++]=start+i+1 }
        for(i in after until lines.size) result[at++]=lines[i]+delta
        return result
    }
    companion object {
        fun between(old:String,new:String,hint:Int?=null):Change {
            val common=minOf(old.length,new.length)
            var a=0
            var b=old.length
            var c=new.length
            // Prefer the actual caret position for repeated characters and blank lines.
            if(hint!=null && hint in 0..common && old.regionMatches(0,new,0,hint) &&
                old.regionMatches(b-common+hint,new,c-common+hint,common-hint)) {
                a=hint
                b-=common-hint
                c-=common-hint
            } else {
                while(a<common && old[a]==new[a]) a++
                while(b>a && c>a && old[b-1]==new[c-1]) { b--;c-- }
            }
            if(a>0 && old[a-1].isHighSurrogate()) a--
            if(b<old.length && old[b].isLowSurrogate()) { b++;c++ }
            return Change(a,old.substring(a,b),new.substring(a,c))
        }
    }
}

internal class EditHistory {
    private data class Step(val change:Change,val before:TextRange,val after:TextRange)
    private val undo=ArrayDeque<Step>()
    private val redo=ArrayDeque<Step>()
    private var lastTyped=0L
    private var chars=0
    fun separate() { lastTyped=0 }
    fun clear() { undo.clear();redo.clear();chars=0;separate() }
    fun record(change:Change,before:TextRange,after:TextRange,typing:Boolean) {
        val now=System.nanoTime()
        val previous=undo.lastOrNull()
        val single=typing && before.collapsed && after.collapsed && change.removed.isEmpty() &&
            change.inserted.length==1 && change.inserted!="\n" && after.end==before.end+1
        chars+=change.removed.length+change.inserted.length
        if(single && lastTyped!=0L && now-lastTyped<500_000_000L && previous!=null &&
            previous.after==before && previous.change.start+previous.change.inserted.length==change.start) {
            undo.removeLast()
            undo.addLast(Step(previous.change.copy(inserted=previous.change.inserted+change.inserted),previous.before,after))
        } else undo.addLast(Step(change,before,after))
        lastTyped=if(single) now else 0
        redo.clear()
        while(undo.size>1 && (undo.size>120 || chars>8_388_608)) {
            val old=undo.removeFirst().change
            chars-=old.removed.length+old.inserted.length
        }
    }
    fun move(text:String,back:Boolean):TextFieldValue? {
        val step=(if(back) undo else redo).removeLastOrNull() ?: return null
        (if(back) redo else undo).addLast(step)
        separate()
        val edit=step.change
        chars+=(if(back) -1 else 1)*(edit.removed.length+edit.inserted.length)
        val old=if(back) edit.inserted else edit.removed
        val new=if(back) edit.removed else edit.inserted
        return TextFieldValue(text.replaceRange(edit.start,edit.start+old.length,new),if(back) step.before else step.after)
    }
}

// Map both ends of a selection through each deletion, including on an autosave.
internal fun Document.withoutTrailingSpaces():TextFieldValue {
    var from=value.selection.start
    var to=value.selection.end
    var copied=0
    var output:StringBuilder?=null
    for(i in offsets.indices) {
        val end=offsets.getOrNull(i+1)?.minus(1) ?: text.length
        var start=end
        while(start>offsets[i] && (text[start-1]==' ' || text[start-1]=='\t')) start--
        if(end==start) continue
        if(output==null) output=StringBuilder(text.length)
        output.append(text,copied,start)
        copied=end
        from-=(value.selection.start-start).coerceIn(0,end-start)
        to-=(value.selection.end-start).coerceIn(0,end-start)
    }
    if(output==null) return value
    return TextFieldValue(output.append(text,copied,text.length).toString(),TextRange(from,to))
}
