package solar

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.em

private val syntax = java.util.regex.Pattern.compile("""//[^\r\n]*|/\*|["']|#\w+|\b(?:0x[\da-fA-F]+|\d+(?:\.\d+)?)\b|[a-zA-Z_]\w*|[{}]""")
private val keywords="let fn ret if else while break continue for of echo out outln exit eval struct namespace enum new del append as typeof sizeof null false true class return void int double float const val var fun def public import from static private in try catch switch case using".split(" ").toSet()
private val types="bool char str i8 i16 i32 i64 u8 u16 u32 u64 f16 f32 f64 Array Tuple Func Type auto any String Boolean Int".split(" ").toSet()

// Java's regex engine can use a stack frame per character for repeated alternatives.
// Consume quoted text iteratively, including unfinished literals while typing.
private inline fun scanSyntax(text:String, token:(Int,Int)->Unit) {
    val matcher=syntax.matcher(text)
    var end=0
    while(end<text.length && matcher.find(end)) {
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

fun lexical(text:String,signature:Boolean=false) = buildList {
    var previous=""
    scanSyntax(text) { start,end ->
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
            '{','}' -> return@scanSyntax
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

private data class Patch(val start:Int,val end:Int,val label:String)
data class Underline(val start:Int,val end:Int,val issue:Problem)
class Display(text:String, p:Palette, lines:IntArray, analysis:Analysis, hints:Boolean,
              folds:Map<Int,Int>, collapsed:Set<Int>, search:String="", viewportColors:Boolean=false,
              marks:List<Mark> = analysis.marks.ifEmpty { lexical(text) }) : OffsetMapping {
    val inlineSpans=mutableListOf<IntRange>()
    val underlines=mutableListOf<Underline>()
    val annotated:AnnotatedString
    val fieldText:AnnotatedString
    private val toOriginal:IntArray?
    private val toDisplay:IntArray?
    val visibleRows:IntArray
    init {
        val patches=buildList {
            for ((a,b) in folds) if(a in collapsed) add(Patch(a+1,b," … "))
            if(hints) for (h in analysis.hints) add(Patch(h.at,h.at,h.text))
        }.sortedBy { it.start }
        val builder=AnnotatedString.Builder()
        if(patches.isEmpty()) {
            toOriginal=null
            toDisplay=null
            builder.append(text)
        } else {
            val old=IntArray(text.length+1)
            val visual=IntArray(text.length+patches.sumOf { it.label.length }+1)
            var cursor=0
            fun copy(stop:Int) {
                val at=builder.length
                for(i in cursor..stop) {
                    old[i]=at+i-cursor
                    visual[old[i]]=i
                }
                builder.append(text,cursor,stop)
                cursor=stop
            }
            for (edit in patches) {
                if(edit.start<cursor) continue
                copy(edit.start)
                val a=builder.length
                builder.append(edit.label)
                inlineSpans.add(a until builder.length)
                builder.addStyle(SpanStyle(color=androidx.compose.ui.graphics.lerp(p.muted,p.fg,.5f),fontSize=.85.em),a,builder.length)
                for(i in a until builder.length) visual[i]=edit.start
                for(i in edit.start until edit.end) old[i]=a
                cursor=edit.end
            }
            copy(text.length)
            toOriginal=visual
            toDisplay=old
        }
        fun paint(a:Int,b:Int,style:SpanStyle) {
            if (a<0 || b>text.length || a>=b) return
            val start=originalToTransformed(a)
            val end=originalToTransformed(b-1)+1
            if (end>start && end<=builder.length && transformedToOriginal(start)==a) builder.addStyle(style,start,end)
        }
        val colors=mutableMapOf<String,SpanStyle>()
        for(m in marks) paint(m.from,m.until,colors.getOrPut(m.kind) { SpanStyle(color=p.style(m.kind)) })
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
        annotated=builder.toAnnotatedString()
        // Only hint sizes affect the geometry. Keep hit testing, scrolling and selection
        // in the native field while avoiding thousands of color runs in its layout.
        fieldText=if(!viewportColors) annotated else {
            val hint=SpanStyle(fontSize=.85.em)
            AnnotatedString(annotated.text,spanStyles=inlineSpans.map { AnnotatedString.Range(hint,it.first,it.last+1) })
        }
        visibleRows=if(collapsed.isEmpty()) IntArray(lines.size){it}
            else starts(annotated.text).map { lines.line(transformedToOriginal(it)) }.toIntArray()
    }
    override fun originalToTransformed(offset:Int)=toDisplay?.get(offset) ?: offset
    override fun transformedToOriginal(offset:Int)=toOriginal?.get(offset) ?: offset
    fun issueAt(glyph:Int):Problem?=underlines.lastOrNull {
        glyph in it.start until it.end || glyph==it.end && it.issue.col==it.issue.end
    }?.issue
    val transformation=VisualTransformation { source ->
        if (source.length==(toDisplay?.size?.minus(1) ?: annotated.length)) TransformedText(fieldText,this)
        else TransformedText(source,OffsetMapping.Identity)
    }
}
