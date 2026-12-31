package solar

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.concurrent.TimeUnit
import javax.swing.JOptionPane
import kotlinx.coroutines.*

data class SourceEdit(val start:Int,val end:Int,val replacement:String)

internal fun Document.readEdits(array:JsonArray):List<SourceEdit> {
    fun offset(pos:JsonObject):Int? {
        val line=pos.num("line",-1)
        val start=offsets.getOrNull(line) ?: return null
        val end=offsets.getOrNull(line+1)?.minus(1) ?: text.length
        return pos.num("character",-1).takeIf { it in 0..end-start }?.plus(start)
    }
    return array.map {
        if(!it.isJsonObject || !it.asJsonObject.has("newText")) return emptyList()
        val range=it.asJsonObject.obj("range")
        SourceEdit(offset(range.obj("start")) ?: return emptyList(),offset(range.obj("end")) ?: return emptyList(),
            it.asJsonObject.str("newText").normalizedLines())
    }
}

// Apply imports together with the completion so one Undo removes both edits.
internal fun Document.applyEdits(edits:List<SourceEdit>,anchor:Int):Boolean {
    if(edits.isEmpty()) return false
    val sorted=edits.sortedBy { it.start }
    var cursor=0
    var caret=anchor
    val result=StringBuilder()
    for(e in sorted) {
        if(e.start !in cursor..text.length || e.end !in e.start..text.length) return false
        result.append(text,cursor,e.start).append(e.replacement)
        if(anchor>=e.start) caret+=e.replacement.length-(minOf(anchor,e.end)-e.start)
        cursor=e.end
    }
    result.append(text,cursor,text.length)
    edit(TextFieldValue(result.toString(),TextRange(caret)))
    reveal++
    return true
}

internal fun Workspace.renameSymbol(d:Document) {
    if(!prefs.lsp || d.language.isBlank()) { status="Rename requires a language server";return }
    val start=d.prefixStart()
    var end=d.value.selection.max
    while(end<d.text.length && (d.text[end].isLetterOrDigit() || d.text[end]=='_')) end++
    if(start>=end) return
    val old=d.text.substring(start,end)
    val revision=d.revision
    val name=JOptionPane.showInputDialog(parent,"Rename in this file",old)?.trim() ?: return
    if(name.isBlank() || name==old || d.revision!=revision) return
    scope.launch {
        if(!service(d).rename(d,dir,name)) status="No single-file rename returned by the language server"
    }
}

// Parse forms with reader evaluation disabled. Opening a file must never run its code.
private const val reader="""(let ((*read-eval* nil) (eof (gensym)))
    (handler-case (loop until (eq (read *standard-input* nil eof) eof))
      (error (e) (princ e))))"""

internal suspend fun Workspace.checkLisp(d:Document,manual:Boolean) {
    val rev=d.revision
    val source=d.text
    val exe=prefs.server("lisp").runtime.ifBlank {
        home.resolve("Solar/lsp/bin/lisp/sbcl.exe").takeIf { it.isFile }?.path ?: "sbcl"
    }
    val result=withContext(Dispatchers.IO) {
        try {
            val process=ProcessBuilder(exe,"--noinform","--no-sysinit","--no-userinit","--non-interactive",
                "--disable-debugger","--eval",reader).redirectErrorStream(true).apply {
                val dir=java.io.File(exe).parentFile
                if(dir!=null && dir.resolve("sbcl.core").isFile) environment()["SBCL_HOME"]=dir.absolutePath
            }.start()
            try {
                val input=launch {runCatching { process.outputStream.bufferedWriter().use {it.write(source)} }}
                val output=async {runCatching { process.inputStream.bufferedReader().use {it.readText()} }.getOrDefault("")}
                if(!process.waitFor(5,TimeUnit.SECONDS)) {process.destroyForcibly();return@withContext null}
                input.join()
                output.await().trim().take(500)
            } finally {process.destroyForcibly()}
        } catch(_:java.io.IOException) {null}
    }
    if(d.revision!=rev || d !in tabs) return
    d.lispIssue=result?.takeIf {it.isNotBlank()}?.let { Problem(0,0,1,"SBCL · "+it,false) }
    if(manual) status=when(result) { null -> "SBCL unavailable or timed out";"" -> "SBCL · Forms parsed";else -> result }
}
