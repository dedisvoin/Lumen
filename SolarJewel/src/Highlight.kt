package solar

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.*

private val syntax = java.util.regex.Pattern.compile("""//[^\r\n]*|/\*|["']|#\w+|\b(?:0x[\da-fA-F]+|\d+(?:\.\d+)?)\b|[a-zA-Z_]\w*|[{}]""")
private val keywords="let fn ret if else while break continue for of echo out outln exit eval struct namespace enum new del append as typeof sizeof null false true class return void int double float const val var fun def public import from static private in try catch switch case using".split(" ").toSet()
private val types="bool char str i8 i16 i32 i64 u8 u16 u32 u64 f16 f32 f64 Array Tuple Func Type auto any String Boolean Int".split(" ").toSet()

// Java's regex engine can use a stack frame per character for repeated alternatives.
// Consume quoted text iteratively, including unfinished literals while typing.
private inline fun scanSyntax(text:String,from:Int=0, stop:()->Int={text.length},token:(Int,Int)->Unit) {
    val matcher=syntax.matcher(text)
    var end=from
    while(end<stop() && matcher.find(end) && matcher.start()<stop()) {
        val start=matcher.start()
        end=matcher.end()
        when(val ch=text[start]) {
            '"','\'' -> while(end<text.length) {
                when(text[end++]) {
                    ch -> break
                    '\\' -> if(end<text.length) end++
                }
            }
            '/' -> if(text[start+1]=='*') {
                val close=text.indexOf("*/",end)
                end=if(close<0) text.length else close+2
            }
        }
        token(start,end)
    }
}

private fun wordKind(word:String) = when(word) {
    in types -> "type"
    in keywords -> "keyword"
    "strict","ref","final" -> "modifier"
    else -> null
}

private val declaration=Regex("""^(?:(?:const|strict|ref|final|static|private)\s+)*+(?:let|fn|struct|namespace|type|enum|generic param|#macro|#define)\b|^\w+::\w+$""")

fun isLumenSignature(text:String) = wordKind(text)!=null || declaration.containsMatchIn(text)

private fun signatureName(word:String,previous:String,beforeColon:Boolean) = when {
    previous=="fn" -> "function_name"
    previous=="namespace" -> "namespace"
    previous=="#macro" -> "macro_function"
    previous=="#define" -> "define_macro"
    previous=="let" || beforeColon -> "variable"
    word=="type" || word=="generic" || word=="param" -> "keyword"
    word=="self" -> "self"
    word.length==1 && word[0].isUpperCase() -> "type_parameter"
    word.first().isUpperCase() || previous=="struct" || previous=="enum" || previous=="type" -> "type"
    else -> "variable"
}

fun lexical(text:String,signature:Boolean=false) = tokens(text,signature,0,false,{text.length},{})

private fun tokens(text:String,signature:Boolean,from:Int,withBraces:Boolean,stop:()->Int,extend:(Int)->Unit) = buildList {
    var previous=""
    scanSyntax(text,from,stop) { start,end ->
        if(end>stop()) extend(end)
        val kind=when(text[start]) {
            '/' -> {
                var marker=start+2
                if(text[start+1]=='*') while(marker<end && text[marker] in " \t\r\n") marker++
                when(text.getOrNull(marker)) {
                    '?' -> "comment_doc"
                    '!' -> "comment_warning"
                    else -> "comment"
                }
            }
            '"','\'' -> "string"
            '#' -> {
                if(signature) previous=text.substring(start,end)
                "macro_function"
            }
            in '0'..'9' -> "number"
            '{','}' -> if(withBraces) "brace" else return@scanSyntax
            else -> {
                val word=text.substring(start,end)
                val role=wordKind(word) ?: when {
                    signature -> signatureName(word,previous,text.getOrNull(end)==':' && !text.startsWith("::",end))
                    text.getOrNull(end)=='(' -> "function_name"
                    else -> return@scanSyntax
                }
                if(signature) previous=word
                role
            }
        }
        add(Mark(start,end,kind))
    }
}

internal class SyntaxIndex {
    class Snapshot(val tokens:List<Mark>,val marks:List<Mark>,val folds:Map<Int,Int>) {
        fun index(at:Int)=tokens.startingAt(at)
    }
    private fun snapshot(tokens:List<Mark>,lines:IntArray,text:String):Snapshot {
        val marks=ArrayList<Mark>()
        val folds=sortedMapOf<Int,Int>()
        val stack=ArrayDeque<Int>()
        for(m in tokens) {
            if(m.kind!="brace") marks.add(m)
            else if(text[m.from]=='{') stack.addLast(m.from)
            else {
                val start=stack.removeLastOrNull() ?: continue
                if(lines.line(start)!=lines.line(m.from)) folds[start]=m.from
            }
        }
        return Snapshot(tokens,marks,folds)
    }
    private var cached:Snapshot?=null
    fun get(text:String,lines:IntArray):Snapshot = cached ?:
        snapshot(tokens(text,false,0,true,{text.length},{}),lines,text).also { cached=it }

    fun update(text:String,oldLines:IntArray,lines:IntArray,edit:Change) {
        val old=cached ?: return
        val delta=edit.delta
        // Start on a line boundary, backing up to the opener of any multiline token.
        var from=oldLines[(oldLines.line(edit.start)-1).coerceAtLeast(0)]
        val before=old.tokens.getOrNull(old.index(from)-1)
        if(before!=null && before.until>from) from=before.from
        // Reuse a suffix only if the two scanners agree that it starts outside a literal or comment.
        fun boundary(pos:Int):Int {
            var row=oldLines.line(pos-delta)+1
            while(row<oldLines.size) {
                val next=oldLines[row]
                val span=old.tokens.getOrNull(old.index(next)-1)
                if(span==null || span.until<=next) return next+delta
                row=oldLines.line(span.until)+1
            }
            return text.length
        }
        var until=boundary(edit.end+delta)
        val changed=tokens(text,false,from,true,{until},{ until=boundary(it) })
        val first=old.index(from)
        val after=old.index(until-delta)
        val merged=old.tokens.splice(first,after,changed,delta)
        // Quotes and comments can hide or uncover braces without editing a brace.
        // Compare the re-lexed window before reusing the existing pair structure.
        fun sameBraces():Boolean {
            if(edit.inserted.any { it in "{}\n" } || edit.removed.any { it in "{}\n" }) return false
            var i=first
            for(mark in changed) if(mark.kind=="brace") {
                while(i<after && old.tokens[i].kind!="brace") i++
                if(i==after || edit.shift(old.tokens[i++].from)!=mark.from) return false
            }
            return (i until after).none { old.tokens[it].kind=="brace" }
        }
        if(!sameBraces()) {
            cached=snapshot(merged,lines,text)
            return
        }
        val marks=old.marks.splice(old.marks.startingAt(from),old.marks.startingAt(until-delta),
            changed.filterNot { it.kind=="brace" },delta)
        val folds=if(delta==0) old.folds else old.folds.entries.associate { edit.shift(it.key) to edit.shift(it.value) }
        cached=Snapshot(merged,marks,folds)
    }
}

fun braces(text:String,lines:IntArray):Map<Int,Int> {
    val opens=ArrayDeque<Int>()
    val pairs=mutableMapOf<Int,Int>()
    scanSyntax(text) { start,_ ->
        when(text[start]) {
            '{' -> opens.addLast(start)
            '}' -> {
                val a=opens.removeLastOrNull() ?: return@scanSyntax
                if(lines.line(a)!=lines.line(start)) pairs[a]=start
            }
        }
    }
    return pairs.toSortedMap()
}

fun colored(text:String,p:Palette,marks:List<Mark> = lexical(text)):AnnotatedString = buildAnnotatedString {
    append(text)
    for (m in marks) if (m.from>=0 && m.until<=length && m.from<m.until)
        addStyle(SpanStyle(color=p.style(m.kind),fontStyle=if(m.kind.startsWith("comment")) FontStyle.Italic else null),m.from,m.until)
}

// A burst of typing normally touches only a few tokens. Reuse the prefix and
// translate the suffix on access until a fresh semantic result replaces it.
private class EditedMarks(val pieces:List<Piece>) : AbstractList<Mark>() {
    data class Piece(val start:Int,val end:Int,val source:List<Mark>,val offset:Int,val delta:Int)
    override val size=pieces.lastOrNull()?.end ?: 0
    override fun get(index:Int):Mark {
        if(index !in indices) throw IndexOutOfBoundsException(index)
        val pos=pieces.binarySearchBy(index) { it.start }
        val piece=pieces[if(pos<0) -pos-2 else pos]
        val m=piece.source[piece.offset+index-piece.start]
        return if(piece.delta==0) m else Mark(m.from+piece.delta,m.until+piece.delta,m.kind)
    }
}

// Flatten references, not tokens. Repeated typing on one line keeps a prefix,
// the current line window and a suffix, without retaining past snapshots.
private fun List<Mark>.splice(first:Int,after:Int,replacement:List<Mark>,delta:Int):List<Mark> {
    if(first==size && replacement.isEmpty()) return this
    if(first==0 && after==size) return replacement
    val pieces=ArrayList<EditedMarks.Piece>()
    fun append(source:List<Mark>,offset:Int,count:Int,shift:Int) {
        if(count<=0) return
        val at=pieces.lastOrNull()?.end ?: 0
        pieces.add(EditedMarks.Piece(at,at+count,source,offset,shift))
    }
    fun keep(start:Int,end:Int,shift:Int) {
        if(start>=end) return
        if(this !is EditedMarks) return append(this,start,end-start,shift)
        for(p in this.pieces) {
            val left=maxOf(p.start,start)
            val right=minOf(p.end,end)
            append(p.source,p.offset+left-p.start,right-left,p.delta+shift)
        }
    }
    keep(0,first,0)
    append(replacement,0,replacement.size,0)
    keep(after,size,delta)
    val result=EditedMarks(pieces)
    return if(pieces.size>128) result.toList() else result
}

private fun List<Mark>.firstAfter(offset:Int):Int {
    val i=binarySearchBy(offset) { it.until }
    return if(i<0) -i-1 else i+1
}

private fun List<Mark>.startingAt(offset:Int):Int {
    val i=binarySearchBy(offset) { it.from }
    return if(i<0) -i-1 else i
}

private fun List<Mark>.edited(change:Change,local:List<Mark>):List<Mark> {
    if(isEmpty()) return this
    val start=change.start
    val stop=start+change.inserted.length
    // Include the surviving halves of a token when deleting its first/last character.
    val touched=firstAfter(start)
    val past=startingAt(change.end)
    val left=if(touched<past) minOf(start,this[touched].from) else start
    val right=if(touched<past) maxOf(stop,this[past-1].until+change.delta) else stop
    val a=local.firstAfter(left)
    val b=local.startingAt(right)
    val replacement=if(a<b) local.subList(a,b).toList() else emptyList()
    val first=firstAfter(minOf(start,replacement.firstOrNull()?.from ?: start))
    val after=startingAt(maxOf(stop,replacement.lastOrNull()?.until ?: stop)-change.delta)
    return splice(first,after,replacement,change.delta)
}

internal fun Analysis.afterEdit(change:Change,oldLines:IntArray,newLines:IntArray,local:List<Mark>):Analysis {
    val from=oldLines.line(change.start)
    val through=oldLines.line(change.end)
    val lineDelta=newLines.size-oldLines.size
    val kept=issues.mapNotNull { issue ->
        when {
            issue.row<from -> issue
            issue.row<=through -> null
            lineDelta==0 -> issue
            else -> issue.copy(row=issue.row+lineDelta)
        }
    }
    val shifted=hints.mapNotNull { hint ->
        // Type labels follow the token on the left. Parameter names precede
        // the argument on the right, including when a new line is inserted.
        val anchor=if(hint.parameter) hint.at else hint.at-1
        when {
            anchor<change.start -> hint
            hint.parameter && anchor==change.start && change.inserted.isNotBlank() &&
                change.inserted.none { it in ",;)" } ->
                hint.copy(at=change.start+change.inserted.indexOfFirst { !it.isWhitespace() })
            anchor<change.end -> null
            change.delta==0 -> hint
            else -> hint.copy(at=hint.at+change.delta)
        }
    }
    return Analysis(marks.edited(change,local),kept,shifted)
}

private data class Patch(val start:Int,val end:Int,val label:String)
// Text layout depends on edits, folds and hint positions, not on token colors
// or diagnostics. Keep one position mapping per patch instead of two per UTF-16 unit.
class TextProjection(text:String,lines:IntArray,hints:List<Insert>,folds:Map<Int,Int>,collapsed:Set<Int>) : OffsetMapping {
    private val sourceLength=text.length
    private val patches=ArrayList<Patch>()
    val inlineSpans=ArrayList<IntRange>()
    val fieldText:AnnotatedString
    val visibleRows:IntArray
    init {
        val changes=buildList {
            for(a in collapsed) folds[a]?.let { add(Patch(a+1,it," … ")) }
            for(h in hints) add(Patch(h.at,h.at,h.text))
        }.sortedBy { it.start }
        fieldText=if(changes.isEmpty()) AnnotatedString(text) else buildAnnotatedString {
            var cursor=0
            for(edit in changes) {
                if(edit.start<cursor || edit.end>text.length || edit.label.isEmpty()) continue
                append(text,cursor,edit.start)
                val pos=length
                append(edit.label)
                patches.add(edit)
                inlineSpans.add(pos until length)
                cursor=edit.end
            }
            append(text,cursor,text.length)
        }
        visibleRows=if(collapsed.isEmpty()) IntArray(lines.size){it}
            else starts(fieldText.text).map { lines.line(transformedToOriginal(it)) }.toIntArray()
    }
    override fun originalToTransformed(offset:Int):Int {
        var low=0
        var high=patches.size
        while(low<high) {
            val mid=(low+high) ushr 1
            if(patches[mid].start<=offset) low=mid+1 else high=mid
        }
        if(low==0) return offset
        val edit=patches[low-1]
        val span=inlineSpans[low-1]
        return if(offset<edit.end) span.first else span.last+1+(offset-edit.end)
    }
    override fun transformedToOriginal(offset:Int):Int {
        val index=inlineSpans.binarySearchBy(offset) { it.first }
        val i=if(index<0) -index-2 else index
        if(i<0) return offset
        val span=inlineSpans[i]
        val edit=patches[i]
        return if(offset<=span.last) edit.start else edit.end+(offset-span.last-1)
    }
    val transformation=VisualTransformation { source ->
        if(source.length==sourceLength) TransformedText(fieldText,this)
        else TransformedText(source,OffsetMapping.Identity)
    }
}

data class Underline(val start:Int,val end:Int,val issue:Problem)
class Display(text:String, private val p:Palette, lines:IntArray, analysis:Analysis, hints:Boolean,
              folds:Map<Int,Int>, collapsed:Set<Int>, search:String="", viewportColors:Boolean=false,
              marks:List<Mark> = analysis.marks.ifEmpty { lexical(text) },private val underline:Boolean=false,
              private val projection:TextProjection=TextProjection(text,lines,if(hints) analysis.hints else emptyList(),folds,collapsed),
              orderedMarks:Boolean=analysis.marks.isEmpty()) : OffsetMapping by projection {
    val inlineSpans=projection.inlineSpans
    val underlines=mutableListOf<Underline>()
    val lenses:Map<Int,List<Problem>>
    val annotated:AnnotatedString
    val fieldText:AnnotatedString
    val visibleRows=projection.visibleRows
    // Ordered token streams can be sliced in logarithmic time.
    private val local=if(viewportColors && orderedMarks) marks else null
    private fun tokenStyle(kind:String)=SpanStyle(color=p.style(kind),
        textDecoration=if(underline && kind=="macro_function") androidx.compose.ui.text.style.TextDecoration.Underline else null)
    // Paint each inline label and its background in the same shaped text run.
    // The full field and the colored viewport can have different glyph bounds.
    // Inherit the code font size so a hint character occupies exactly one code cell.
    private val hintStyle=SpanStyle(color=androidx.compose.ui.graphics.lerp(p.muted,p.fg,.5f),background=p.inlineHint)
    private fun AnnotatedString.Builder.paintHints(start:Int,end:Int) {
        val index=inlineSpans.binarySearchBy(start) { it.last }
        var i=if(index<0) -index-1 else index
        while(i<inlineSpans.size) {
            val span=inlineSpans[i++]
            if(span.first>=end) break
            addStyle(hintStyle,maxOf(start,span.first)-start,minOf(end,span.last+1)-start)
        }
    }
    // Caret blinking redraws the same viewport without changing any colors.
    private var cachedStart=-1
    private var cachedBlock:AnnotatedString?=null
    fun section(start:Int,end:Int):AnnotatedString {
        val list=local ?: return annotated.subSequence(start,end)
        cachedBlock?.let { if(cachedStart==start && it.length==end-start) return it }
        val block=annotated.subSequence(start,end)
        if(start==end) return block
        val from=transformedToOriginal(start)
        val until=transformedToOriginal(end)
        val index=list.binarySearchBy(from) { it.from }
        return buildAnnotatedString {
            append(block)
            if(annotated===projection.fieldText) paintHints(start,end)
            var i=if(index<0) (-index-2).coerceAtLeast(0) else index
            while(i<list.size) {
                val mark=list[i++]
                if(mark.from>=until) break
                val a=originalToTransformed(mark.from)
                if(transformedToOriginal(a)!=mark.from) continue
                val left=maxOf(start,a)
                val right=minOf(end,originalToTransformed(mark.until-1)+1)
                if(right>left) addStyle(tokenStyle(mark.kind),left-start,right-start)
            }
        }.also {
            cachedStart=start
            cachedBlock=it
        }
    }
    init {
        val builder=if(local!=null && search.isBlank()) null else AnnotatedString.Builder(projection.fieldText)
        builder?.paintHints(0,projection.fieldText.length)
        fun paint(a:Int,b:Int,style:SpanStyle) {
            if (builder==null || a<0 || b>text.length || a>=b) return
            val start=originalToTransformed(a)
            val end=originalToTransformed(b-1)+1
            if (end>start && end<=builder.length && transformedToOriginal(start)==a) builder.addStyle(style,start,end)
        }
        val colors=mutableMapOf<String,SpanStyle>()
        if(local==null) for(m in marks) paint(m.from,m.until,colors.getOrPut(m.kind) { tokenStyle(m.kind) })
        // Draw errors last so they stay visible when ranges overlap.
        for(issue in analysis.issues.sortedByDescending { it.warning }) {
            val row=lines.getOrNull(issue.row) ?: continue
            val limit=lines.getOrNull(issue.row+1)?.minus(1) ?: text.length
            var start=row+issue.col.coerceIn(0,limit-row)
            var end=row+issue.end.coerceIn(start-row,limit-row)
            // An insertion point (e.g. a missing semicolon) has no ink of its own.
            if(start==end) {
                if(start>row) start=text.offsetByCodePoints(start,-1)
                else if(end<limit) end=text.offsetByCodePoints(end,1)
            }
            var from=originalToTransformed(start)
            val until=if(start==end) from else originalToTransformed(end-1)+1
            if(transformedToOriginal(from)!=start) continue
            if(start==end) {
                underlines.add(Underline(from,from,issue))
                continue
            }
            // Exclude inlay hints and folded placeholders from the painted range.
            val index=inlineSpans.binarySearchBy(from) { it.last }
            var i=if(index<0) -index-1 else index
            while(i<inlineSpans.size && inlineSpans[i].first<until) {
                val span=inlineSpans[i++]
                if(from<span.first) underlines.add(Underline(from,span.first,issue))
                from=span.last+1
            }
            if(from<until) underlines.add(Underline(from,until,issue))
        }
        if(search.isNotBlank()) {
            var i=text.indexOf(search,ignoreCase=true)
            while(i>=0) {
                paint(i,i+search.length,SpanStyle(background=p.accent.copy(alpha=.28f)))
                i=text.indexOf(search,i+search.length,true)
            }
        }
        annotated=builder?.toAnnotatedString() ?: projection.fieldText
        lenses=underlines.asSequence().distinctBy { it.issue }
            .sortedBy { it.issue.warning }
            .groupBy({ annotated.text.lastIndexOf('\n',it.start-1)+1 },{ it.issue })
        fieldText=if(viewportColors) projection.fieldText else annotated
    }
    fun issueAt(glyph:Int):Problem?=underlines.lastOrNull {
        glyph in it.start until it.end || glyph==it.end && it.issue.col==it.issue.end
    }?.issue
    val transformation=if(viewportColors) projection.transformation else VisualTransformation { source ->
        if(source.length==text.length) TransformedText(fieldText,this)
        else TransformedText(source,OffsetMapping.Identity)
    }
}
