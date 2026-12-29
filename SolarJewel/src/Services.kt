package solar

import androidx.compose.runtime.*
import com.google.gson.*
import java.io.*
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Mark(val from:Int, val until:Int, val kind:String)
data class Problem(val row:Int,val col:Int,val end:Int,val message:String,val warning:Boolean)

// LSP accepts MarkupContent, a legacy MarkedString, or a list of MarkedStrings.
internal fun hoverTip(contents:JsonElement?):HoverTip? {
    if(contents==null || contents.isJsonNull) return null
    val markdown=!contents.isJsonObject || contents.asJsonObject.str("kind")!="plaintext"
    fun part(value:JsonElement):String {
        if(value.isJsonPrimitive) return value.asString
        if(!value.isJsonObject) return ""
        val text=value.asJsonObject.str("value")
        val language=value.asJsonObject.str("language").takeWhile { it.isLetterOrDigit() || it in "_+-#" }
        if(language.isEmpty()) return text
        val fence="`".repeat(maxOf(3,1+(Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0)))
        return fence+language+"\n"+text+"\n"+fence
    }
    val text=if(contents.isJsonArray) contents.asJsonArray.joinToString("\n\n",transform=::part) else part(contents)
    return text.takeIf { it.isNotBlank() }?.let { HoverTip(it,markdown=markdown) }
}
data class Insert(val at:Int,val text:String)
data class Analysis(val marks:List<Mark> = emptyList(),val issues:List<Problem> = emptyList(),val hints:List<Insert> = emptyList())
data class Suggestion(
    val name:String,val detail:String,val kind:Int=0,
    val insert:String=name,val suffix:String="",val match:Int=0
)

internal fun completionItems(items:JsonArray,prefix:String):List<Suggestion> {
    val result=linkedSetOf<Suggestion>()
    for(item in items) {
        if(!item.isJsonObject) continue
        val obj=item.asJsonObject
        val label=obj.str("label").trim()
        if(label.isEmpty()) continue
        val kind=obj.num("kind")
        val info=obj.obj("labelDetails")
        val title=if(kind in 2..4 || kind==15) label.substringBefore('(').trimEnd() else label
        if(title.isEmpty()) continue
        val at=title.indexOf(prefix,ignoreCase=true)
        if(at<0 && !obj.str("filterText").contains(prefix,true)) continue
        val suffix=label.removePrefix(title).ifEmpty {info.str("detail")}
        val detail=obj.str("detail").ifBlank { info.str("description") }.lineSequence().first().trim()
        // The editor requests plain text. Never insert snippet placeholders or the display signature.
        val insert=if(obj.num("insertTextFormat")==2) title else
            obj.obj("textEdit").str("newText").ifEmpty {obj.str("insertText")}.ifEmpty {title}
        result.add(Suggestion(title,detail,kind,insert,suffix,at))
    }
    // Preserve the server's ranking within each group, including overloads.
    return result.sortedBy { if(it.match==0) 0 else 1 }.take(80)
}
// A null file refers to the current buffer, which may not have a file on disk yet.
data class Location(val file:File?,val row:Int,val col:Int)

private val roles = listOf("keyword","number","string","comment","operator","type","function_name","variable",
    "variable","namespace","define_macro","modifier","type_parameter","self","macro_function")
private fun position(line:Int,col:Int) = mapOf("line" to line,"character" to col)
private fun String.cleaned() = replace(Regex("\u001B\\[[0-9;]*[a-zA-Z]"),"")

// One serialized stream. A complete response is consumed even if a newer edit supersedes it.
private class Client(exe:List<String>, val root:File, val language:String, val scope:CoroutineScope) : AutoCloseable {
    private val process=ProcessBuilder(exe).directory(root).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    private val input=process.inputStream.buffered()
    private val output=process.outputStream.buffered()
    private var seq=0
    private val documents=mutableMapOf<String,String>()
    private val openDocs=ConcurrentHashMap<String,Pair<Document,Int>>()
    private val pending=ConcurrentHashMap<Int,CompletableFuture<JsonElement>>()
    val problems=ConcurrentHashMap<String,List<Problem>>()
    var legend=emptyList<String>()
    var docMask=0
    var warningMask=0
    var inlays=false
    private fun normalized(s:String) = runCatching { File(URI(s)).absolutePath.lowercase() }.getOrDefault(s)
    fun issues(key:String)=problems[normalized(key)].orEmpty()
    private fun header():String {
        val s=StringBuilder()
        while (s.length<4096) {
            when(val c=input.read()) {
                -1 -> throw EOFException(language+" LSP stopped")
                10 -> return s.toString().trim()
                else -> s.append(c.toChar())
            }
        }
        error("Invalid LSP header")
    }
    private fun receive():JsonObject {
        var length=0
        while(true) {
            val line=header()
            if(line.isEmpty()) break
            if(line.startsWith("Content-Length:",true)) length=line.substringAfter(':').trim().toInt()
        }
        require(length in 1..64_000_000)
        return JsonParser.parseString(input.readNBytes(length).toString(Charsets.UTF_8)).asJsonObject
    }
    private fun send(name:String,params:Any,id:Int?=null) {
        val msg=mutableMapOf<String,Any>("jsonrpc" to "2.0","method" to name,"params" to params)
        if(id!=null) msg["id"]=id
        write(gson.toJson(msg))
    }
    @Synchronized private fun write(json:String) {
        val bytes=json.toByteArray()
        output.write(("Content-Length: "+bytes.size+"\r\n\r\n").toByteArray())
        output.write(bytes)
        output.flush()
    }
    fun request(name:String,params:Any):JsonElement {
        val id=++seq
        val future=CompletableFuture<JsonElement>()
        pending[id]=future
        try {
            send(name,params,id)
            return future.get(12,TimeUnit.SECONDS)
        } finally {pending.remove(id)}
    }
    private fun readMessages() {
        try {
            while(true) {
                val msg=receive()
                if(!msg.has("method")) {
                    pending[msg.num("id",-1)]?.complete(msg.get("result") ?: JsonNull.INSTANCE)
                    continue
                }
                val p=msg.obj("params")
                if(msg.has("id")) {
                    val result=if(msg.str("method")=="workspace/configuration")
                        gson.toJson(List(p.array("items").size()) { JsonObject() }) else "null"
                    write("""{"jsonrpc":"2.0","id":${msg.get("id")},"result":$result}""")
                }
                if(msg.str("method")!="textDocument/publishDiagnostics") continue
                val key=normalized(p.str("uri"))
                val (doc,rev)=openDocs[key] ?: continue
                if(p.num("version",rev)!=rev) continue
                val issues=p.array("diagnostics").map {
                    val d=it.asJsonObject
                    val range=d.obj("range")
                    val a=range.obj("start")
                    Problem(a.num("line"),a.num("character"),range.obj("end").num("character"),
                        d.str("message").cleaned(),d.num("severity")!=1)
                }
                problems[key]=issues
                scope.launch {
                    if(doc.revision==rev && openDocs[key]?.first===doc)
                        doc.analysis=doc.analysis.copy(issues=issues)
                }
            }
        } catch(e:Exception) {
            pending.values.forEach { it.completeExceptionally(e) }
        }
    }
    fun start() {
        kotlin.concurrent.thread(name="Solar-"+language+"-LSP",isDaemon=true) {readMessages()}
        val capabilities=mapOf("textDocument" to mapOf(
            "completion" to mapOf("completionItem" to mapOf("snippetSupport" to false,"labelDetailsSupport" to true)),
            "hover" to mapOf("contentFormat" to listOf("markdown","plaintext")),
            "semanticTokens" to mapOf("requests" to mapOf("full" to true),"formats" to listOf("relative"),
                "tokenTypes" to listOf("variable","function","class","type","method","keyword","parameter","property","comment"),
                "tokenModifiers" to listOf("declaration","definition","static","documentation","warning"))))
        val init=request("initialize",mapOf("processId" to ProcessHandle.current().pid(),
            "capabilities" to capabilities,"rootUri" to root.toPath().toUri().toASCIIString()))
        val caps=init.asJsonObject.obj("capabilities")
        inlays=caps.has("inlayHintProvider")
        val tokens=caps.obj("semanticTokensProvider").obj("legend")
        val modifiers=tokens.array("tokenModifiers").map { it.asString }
        fun mask(name:String)=modifiers.indexOf(name).let { if(it in 0..30) 1 shl it else 0 }
        docMask=mask("documentation")
        warningMask=mask("warning")
        legend=tokens.array("tokenTypes").map {
            when(val k=it.asString) {
                "class","interface","struct","enum" -> "type"
                "function","method" -> "function_name"
                "parameter","property" -> "variable"
                "typeParameter" -> "type_parameter"
                "macro" -> "define_macro"
                else -> k
            }
        }
        send("initialized",JsonObject())
    }
    fun sync(d:Document,uri:String,s:String,revision:Int) {
        openDocs[normalized(uri)]=d to revision
        if (documents[uri]==s) return
        val doc=mapOf("uri" to uri,"version" to revision)
        if(uri in documents) send("textDocument/didChange",mapOf("textDocument" to doc,
            "contentChanges" to listOf(mapOf("text" to s))))
        else send("textDocument/didOpen",mapOf("textDocument" to doc+mapOf("languageId" to language,"text" to s)))
        documents[uri]=s
    }
    fun forget(uri:String) {
        if(documents.remove(uri)!=null) send("textDocument/didClose",mapOf("textDocument" to mapOf("uri" to uri)))
        problems.remove(normalized(uri))
        openDocs.remove(normalized(uri))
    }
    override fun close() {
        openDocs.clear()
        process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
        process.destroyForcibly()
    }
}

class LanguageService(private val scope:CoroutineScope,private val prefs:Options,private val language:String) {
    private val mutex=Mutex()
    @Volatile private var client:Client?=null
    private val epochs=AtomicInteger()
    var state by mutableStateOf("Idle")
    private fun uri(d:Document,root:File)=(d.path ?: root.resolve(".solar-"+d.name)).toPath().toUri().toASCIIString()
    private suspend fun <T> query(d:Document,root:File,action:(Client,String,String)->T):T? {
        if(!prefs.lsp || language.isEmpty()) return null
        val text=d.text
        val rev=d.revision
        val key=uri(d,root)
        val epoch=epochs.get()
        return try {
            val answer=mutex.withLock {
                if(epoch!=epochs.get() || rev!=d.revision) return null
                val timeout=scope.launch(Dispatchers.IO) { delay(12000); client?.close() }
                try {
                    withContext(Dispatchers.IO) {
                        val c=client?.takeIf { it.root==root } ?: Client(prefs.serverCommand(language),root,language,scope).also {
                            client?.close()
                            client=it
                            it.start()
                        }
                        c.sync(d,key,text,rev)
                        action(c,key,text)
                    }
                } finally { timeout.cancel() }
            }
            state="Ready"
            answer.takeIf { d.revision==rev && key==uri(d,root) && epoch==epochs.get() }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            client?.close()
            client=null
            state="Offline · "+e.message
            null
        }
    }
    suspend fun analyze(d:Document,root:File) {
        val result=query(d,root) { c,key,text ->
            val starts=starts(text)
            val param=mapOf("textDocument" to mapOf("uri" to key))
            val raw=if(c.legend.isEmpty()) JsonArray() else c.request("textDocument/semanticTokens/full",param)
                .takeIf { it.isJsonObject }?.asJsonObject?.array("data") ?: JsonArray()
            val mapping=if(language=="lumen") roles else c.legend
            val marks=mutableListOf<Mark>()
            var line=0
            var column=0
            for (i in 0 until raw.size()-4 step 5) {
                val delta=raw[i].asInt
                line+=delta
                column=raw[i+1].asInt+(if(delta==0) column else 0)
                val from=(starts.getOrNull(line) ?: continue)+column
                val end=from+raw[i+2].asInt
                if(from<0 || end !in from+1..text.length) continue
                val kind=mapping.getOrNull(raw[i+3].asInt) ?: "default"
                val modifiers=raw[i+4].asInt
                val style=when {
                    kind!="comment" -> kind
                    modifiers and c.docMask!=0 -> "comment_doc"
                    modifiers and c.warningMask!=0 -> "comment_warning"
                    else -> kind
                }
                marks.add(Mark(from,end,style))
            }
            val hints=if(!prefs.hints || !c.inlays) emptyList() else c.request("textDocument/inlayHint",param+
                ("range" to mapOf("start" to position(0,0),"end" to position(starts.lastIndex,text.length-starts.last()))))
                .let { if(it.isJsonArray)it.asJsonArray else JsonArray() }.mapNotNull {
                    val h=it.asJsonObject
                    val pos=h.obj("position")
                    val at=(starts.getOrNull(pos.num("line")) ?: return@mapNotNull null)+pos.num("character")
                    val label=h.str("label").ifBlank { h.array("label").joinToString("") { it.asJsonObject.str("value") } }
                    if(at !in 0..text.length || label.isBlank()) null else Insert(at," "+label.trim()+" ")
                }.sortedBy { it.at }
            Analysis(if(language=="lumen") marks else lexical(text)+marks,c.issues(key),hints)
        }
        if(result!=null) d.analysis=result.copy(issues=client?.issues(uri(d,root)) ?: result.issues)
    }
    private suspend fun at(d:Document,root:File,offset:Int,method:String):JsonElement? {
        val row=d.offsets.line(offset)
        val pos=position(row,offset-d.offsets[row])
        return query(d,root) { c,key,_ -> c.request("textDocument/"+method,
            mapOf("textDocument" to mapOf("uri" to key),"position" to pos)) }
    }
    suspend fun hover(d:Document,root:File,offset:Int):HoverTip? {
        val r=at(d,root,offset,"hover")?.takeIf { it.isJsonObject } ?: return null
        return hoverTip(r.asJsonObject.get("contents"))
    }
    suspend fun definition(d:Document,root:File,offset:Int=d.value.selection.end):Location? {
        d.includeAt(offset)?.let { path -> return Location(root.resolve(path),0,0) }
        val answer=at(d,root,offset,"definition") ?: return null
        val r=(if(answer.isJsonArray) answer.asJsonArray.firstOrNull() else answer)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val target=r.str("uri").ifEmpty { r.str("targetUri") }
        val a=r.obj(if(r.has("targetSelectionRange")) "targetSelectionRange" else "range").obj("start")
        return runCatching {
            val file=File(URI(target)).takeUnless { it==File(URI(uri(d,root))) }
            Location(file,a.num("line"),a.num("character"))
        }.getOrNull()
    }
    suspend fun suggestions(d:Document,root:File):List<Suggestion> {
        val r=at(d,root,d.value.selection.end,"completion") ?: return emptyList()
        val items=when {
            r.isJsonObject -> r.asJsonObject.array("items")
            r.isJsonArray -> r.asJsonArray
            else -> return emptyList()
        }
        return completionItems(items,d.prefix())
    }
    fun forget(d:Document) {
        val c=client ?: return
        val key=uri(d,c.root)
        scope.launch { mutex.withLock { withContext(Dispatchers.IO) { runCatching { c.forget(key) } } } }
    }
    fun close() { epochs.incrementAndGet(); client?.close(); client=null; state="Idle" }
}

class Console(private val scope:CoroutineScope) {
    var text by mutableStateOf("")
    var running by mutableStateOf(false)
    @Volatile private var current:Process?=null
    private var generation=0
    fun start(cmd:List<String>,dir:File) = sequence(listOf(Step.Run(cmd)),dir) {}
    fun sequence(steps:List<Step>,dir:File,open:(File)->Unit) {
        stop()
        val key=generation
        running=true
        text=""
        scope.launch {
            try {
                for(step in steps) {
                    if(generation!=key) break
                    when(step) {
                        is Step.Wait -> delay(step.ms)
                        is Step.Open -> open(step.file)
                        is Step.Run -> if(execute(step,dir,key)!=0) break
                    }
                }
            } catch(e:IOException) { if(generation==key) text+="\n"+e.message }
            finally { if(generation==key) { running=false;current=null } }
        }
    }
    private suspend fun execute(step:Step.Run,dir:File,key:Int):Int {
        text+="› "+step.cmd.joinToString(" ")+"\n"
        val p=withContext(Dispatchers.IO+NonCancellable) {
            ProcessBuilder(step.cmd).directory(dir).redirectErrorStream(true).apply {
                environment().putAll(step.env)
            }.start()
        }
        if(generation!=key) {p.destroyForcibly();return -1}
        current=p
        val reader=p.inputStream.reader(Charsets.UTF_8)
        val buffer=CharArray(8192)
        while(generation==key) {
            val n=withContext(Dispatchers.IO) { reader.read(buffer) }
            if(n<0 || generation!=key) break
            text=(text+String(buffer,0,n).cleaned().replace("\r","")).takeLast(160000)
        }
        val rc=withContext(Dispatchers.IO) { p.waitFor() }
        if(generation==key) {
            current=null
            text+="\nProcess finished with exit code "+rc+"\n"
        }
        return rc
    }
    fun input(s:String) {
        val p=current ?: return
        text+="\n› "+s+"\n"
        scope.launch(Dispatchers.IO) { runCatching { p.outputStream.apply { write((s+"\r\n").toByteArray());flush() } } }
    }
    fun stop() {
        generation++
        current?.let { p ->
            p.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            p.destroyForcibly()
            text+="\nStopped"
        }
        current=null
        running=false
    }
}

data class Cpp(val code:String,val spans:List<List<Int>>) {
    fun match(row:Int)=spans.filter { row in it[0]..it[1] }.minByOrNull { it[1]-it[0] }
}
suspend fun translate(compiler:String,root:File,text:String):Cpp = withContext(Dispatchers.IO) {
    val tmp=Files.createTempDirectory("solar-jewel-").toFile()
    try {
        val src=tmp.resolve("source.lm").apply { writeText(text) }
        val cpp=tmp.resolve("view.cpp")
        val log=tmp.resolve("build.log")
        val p=ProcessBuilder(compiler,"-cpp-preview","-f",src.path,"-o",cpp.path)
            .directory(root).redirectErrorStream(true).redirectOutput(log).start()
        try {
            if(!p.waitFor(12,TimeUnit.SECONDS)) error("C++ preview timed out")
            if(p.exitValue()!=0) error(log.readText().cleaned().take(1800))
            Cpp(cpp.readText().replace("\r",""),tmp.resolve("view.cpp.map").readLines().filter { it.isNotBlank() }
                .map { it.trim().split(Regex("\\s+")).map(String::toInt) }.filter { it.size==4 })
        } finally { if(p.isAlive) p.destroyForcibly() }
    } finally { tmp.deleteRecursively() }
}
