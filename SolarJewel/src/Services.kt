package solar

import androidx.compose.runtime.*
import com.google.gson.*
import java.io.*
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.TimeUnit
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
    return text.takeIf { it.isNotBlank() }?.let { HoverTip(it,if(markdown) HoverKind.Markdown else HoverKind.Plain) }
}
data class Insert(val at:Int,val text:String,val parameter:Boolean=false)
// Snapshots use identity. Structural comparisons on the UI thread would force
// the entire lazy token list to be resolved on every keystroke.
class Analysis(val marks:List<Mark> = emptyList(),val issues:List<Problem> = emptyList(),val hints:List<Insert> = emptyList()) {
    fun copy(issues:List<Problem> = this.issues,hints:List<Insert> = this.hints)=Analysis(marks,issues,hints)
}
data class Suggestion(
    val name:String,val detail:String,val kind:Int=0,
    val insert:String=name,val suffix:String="",val match:Int=0,
    val documentation:HoverTip?=null,val resolveItem:JsonObject?=null,val importEdits:List<SourceEdit> = emptyList()
)

private fun JsonObject.completionDoc():HoverTip? {
    val doc=get("documentation") ?: return null
    return if(doc.isJsonPrimitive) doc.asString.takeIf { it.isNotBlank() }?.let { HoverTip(it) }
        else hoverTip(doc)
}

internal fun completionItems(items:JsonArray,prefix:String,resolve:Boolean=false,imports:Document?=null):List<Suggestion> {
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
        val doc=obj.completionDoc()
        result.add(Suggestion(title,detail,kind,insert,suffix,at,doc,
            if(resolve && doc==null) obj else null,
            imports?.readEdits(obj.array("additionalTextEdits")).orEmpty()))
    }
    // Preserve the server's ranking within each group, including overloads.
    return result.sortedBy { if(it.match==0) 0 else 1 }.take(80)
}
// A null file refers to the current buffer, which may not have a file on disk yet.
data class Location(val file:File?,val row:Int,val col:Int)

private val roles = listOf("keyword","number","string","comment","operator","type","function_name","variable",
    "variable","namespace","define_macro","modifier","type_parameter","self","macro_function")

// Edits are expressed in integers, relative to the previous stream, not to
// the result of earlier edits. The server may also send an entire replacement.
internal fun tokenData(previous:IntArray?,reply:JsonObject):IntArray? {
    if(reply.has("data")) {
        val data=reply.array("data")
        return if(data.size()%5==0) IntArray(data.size()) { data[it].asInt } else null
    }
    if(previous==null || !reply.has("edits")) return null
    val edits=reply.array("edits").map { it.asJsonObject }.sortedBy { it.num("start") }
    if(edits.isEmpty()) return previous
    var cursor=0
    var count=previous.size
    for(edit in edits) {
        val at=edit.num("start",-1)
        val removed=edit.num("deleteCount",-1)
        if(at !in cursor..previous.size || removed !in 0..previous.size-at) return null
        cursor=at+removed
        count+=edit.array("data").size()-removed
    }
    if(count<0 || count%5!=0) return null
    val data=IntArray(count)
    var dest=0
    cursor=0
    for(edit in edits) {
        val at=edit.num("start")
        previous.copyInto(data,dest,cursor,at)
        dest+=at-cursor
        cursor=at+edit.num("deleteCount")
        for(number in edit.array("data")) data[dest++]=number.asInt
    }
    return previous.copyInto(data,dest,cursor)
}

// Index relative positions on the LSP worker. Resolve roles and create Mark
// objects only for the slice the editor actually reads. Never retain a Client.
internal class SemanticMarks(
    private val raw:IntArray, lines:IntArray, length:Int, private val legend:List<String>,
    private val docMask:Int, private val warningMask:Int
) : AbstractList<Mark>() {
    private val positions=IntArray(raw.size/5)
    private var validIndices:IntArray?=null
    override val size:Int
    init {
        var line=0
        var column=0
        var count=0
        for(i in raw.indices step 5) {
            line+=raw[i]
            column=raw[i+1]+(if(raw[i]==0) column else 0)
            val from=if(line in lines.indices) lines[line]+column else -1
            if(from<0 || raw[i+2] !in 1..length-from) {
                if(validIndices==null) validIndices=IntArray(positions.size) { it*5 }
                continue
            }
            positions[count]=from
            validIndices?.set(count,i)
            count++
        }
        size=count
    }
    override fun get(index:Int):Mark {
        if(index !in 0 until size) throw IndexOutOfBoundsException(index)
        val i=validIndices?.get(index) ?: index*5
        val from=positions[index]
        val kind=legend.getOrNull(raw[i+3]) ?: "default"
        val style=when {
            kind!="comment" -> kind
            raw[i+4] and docMask!=0 -> "comment_doc"
            raw[i+4] and warningMask!=0 -> "comment_warning"
            else -> kind
        }
        return Mark(from,from+raw[i+2],style)
    }
}

private data class TokenStream(val id:String,val data:IntArray)
private fun position(line:Int,col:Int) = mapOf("line" to line,"character" to col)
internal fun lspChange(old:String,new:String):Map<String,Any> {
    val change=Change.between(old,new)
    val lines=starts(old)
    fun at(offset:Int)=lines.line(offset).let { position(it,offset-lines[it]) }
    return mapOf("text" to change.inserted,"range" to mapOf("start" to at(change.start),"end" to at(change.end)))
}
private fun String.cleaned() = replace(Regex("\u001B\\[[0-9;]*[a-zA-Z]"),"")

// Writes are serialized. Independent requests can await their own responses concurrently.
private class Client(exe:List<String>, val root:File, val language:String, val scope:CoroutineScope,options:ServerOptions) : AutoCloseable {
    private val config=options.configuration()
    private val initOptions=options.initialization()
    private val process=ProcessBuilder(exe).directory(root).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    private val input=process.inputStream.buffered()
    private val output=process.outputStream.buffered()
    private val seq=AtomicInteger()
    private var incremental=false
    private val documents=mutableMapOf<String,String>()
    private val streams=ConcurrentHashMap<String,TokenStream>()
    private var tokenDelta=false
    private val openDocs=ConcurrentHashMap<String,Pair<Document,Int>>()
    private val pending=ConcurrentHashMap<Int,CompletableDeferred<JsonElement>>()
    val problems=ConcurrentHashMap<String,List<Problem>>()
    var legend=emptyList<String>()
    var docMask=0
    var warningMask=0
    var inlays=false
    var resolveCompletion=false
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
        // A server that stopped reading can fill the pipe before request() reaches await().
        val watchdog=scope.launch(Dispatchers.IO) { delay(12000);close() }
        try {
            output.write(("Content-Length: "+bytes.size+"\r\n\r\n").toByteArray())
            output.write(bytes)
            output.flush()
        } finally { watchdog.cancel() }
    }
    suspend fun request(name:String,params:Any):JsonElement {
        currentCoroutineContext().ensureActive()
        val id=seq.incrementAndGet()
        val future=CompletableDeferred<JsonElement>()
        pending[id]=future
        try {
            send(name,params,id)
            return withTimeoutOrNull(12000) { future.await() }
                ?: throw java.io.IOException("No response to "+name)
        } catch(e:CancellationException) {
            if(!future.isCompleted) scope.launch(Dispatchers.IO) {
                runCatching { send("$/cancelRequest",mapOf("id" to id)) }
            }
            throw e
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
                        gson.toJson(p.array("items").map { item ->
                            val section=item.asJsonObject.str("section")
                            var entry:JsonElement=config
                            if(section.isNotBlank()) for(part in section.split('.')) {
                                entry=if(entry.isJsonObject) entry.asJsonObject.get(part) ?: JsonNull.INSTANCE else JsonNull.INSTANCE
                            }
                            entry
                        }) else "null"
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
    suspend fun start() {
        kotlin.concurrent.thread(name="Solar-"+language+"-LSP",isDaemon=true) {readMessages()}
        val capabilities=mapOf("workspace" to mapOf("configuration" to true),"textDocument" to mapOf(
            "completion" to mapOf("completionItem" to mapOf("snippetSupport" to false,"labelDetailsSupport" to true,
                "documentationFormat" to listOf("markdown","plaintext"),
                "resolveSupport" to mapOf("properties" to listOf("documentation")))),
            "hover" to mapOf("contentFormat" to listOf("markdown","plaintext")),
            "semanticTokens" to mapOf("requests" to mapOf("full" to mapOf("delta" to true)),"formats" to listOf("relative"),
                "tokenTypes" to listOf("variable","function","class","type","method","keyword","parameter","property","comment"),
                "tokenModifiers" to listOf("declaration","definition","static","documentation","warning"))))
        val init=request("initialize",mapOf("processId" to ProcessHandle.current().pid(),
            "capabilities" to capabilities,"initializationOptions" to initOptions,"rootUri" to root.toPath().toUri().toASCIIString()))
        val caps=init.asJsonObject.obj("capabilities")
        incremental=caps.num("textDocumentSync",caps.obj("textDocumentSync").num("change"))==2
        inlays=caps.has("inlayHintProvider")
        tokenDelta=caps.obj("semanticTokensProvider").obj("full").flag("delta")
        resolveCompletion=caps.obj("completionProvider").flag("resolveProvider")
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
        if(config.size()>0) send("workspace/didChangeConfiguration",mapOf("settings" to config))
    }
    suspend fun semanticTokens(uri:String):IntArray? {
        if(legend.isEmpty()) return IntArray(0)
        val param=mapOf("textDocument" to mapOf("uri" to uri))
        val previous=streams[uri]
        suspend fun load(delta:Boolean):IntArray? {
            val reply=if(delta) request("textDocument/semanticTokens/full/delta",
                param+("previousResultId" to checkNotNull(previous).id))
                else request("textDocument/semanticTokens/full",param)
            if(!reply.isJsonObject) return null
            val obj=reply.asJsonObject
            val data=tokenData(if(delta) previous?.data else null,obj) ?: return null
            val id=obj.str("resultId")
            if(tokenDelta && id.isNotEmpty()) streams[uri]=TokenStream(id,data) else streams.remove(uri)
            return data
        }
        return if(previous!=null) load(true) ?: load(false) else load(false)
    }
    fun saved(uri:String) {
        send("textDocument/didSave",mapOf("textDocument" to mapOf("uri" to uri)))
    }
    fun sync(d:Document,uri:String,s:String,revision:Int) {
        val key=normalized(uri)
        val previous=openDocs.put(key,d to revision)
        if(previous?.first===d && previous.second==revision && documents[uri]==s) return
        problems.remove(key)
        val doc=mapOf("uri" to uri,"version" to revision)
        val old=documents[uri]
        if(old!=null) send("textDocument/didChange",mapOf("textDocument" to doc,
            "contentChanges" to listOf(if(incremental) lspChange(old,s) else mapOf("text" to s))))
        else send("textDocument/didOpen",mapOf("textDocument" to doc+mapOf("languageId" to language,"text" to s)))
        documents[uri]=s
    }
    fun forget(uri:String) {
        streams.remove(uri)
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

class LanguageService(private val scope:CoroutineScope,private val prefs:Options,private val language:String,
                      private val command:List<String> = prefs.serverCommand(language)) {
    private val mutex=Mutex()
    @Volatile private var client:Client?=null
    private val epochs=AtomicInteger()
    var state by mutableStateOf("Idle")
    private fun uri(d:Document,root:File)=(d.path ?: root.resolve(".solar-"+d.name)).toPath().toUri().toASCIIString()
    private suspend fun <T> query(d:Document,root:File,action:suspend (Client,String,String)->T):T? {
        if(!prefs.lsp || language.isEmpty()) return null
        val text=d.text
        val rev=d.revision
        val key=uri(d,root)
        val epoch=epochs.get()
        var used:Client?=null
        return try {
            val c=mutex.withLock {
                if(epoch!=epochs.get() || rev!=d.revision || key!=uri(d,root)) return null
                withContext(Dispatchers.IO) {
                    val active=client?.takeIf { it.root==root } ?: Client(command,root,language,scope,prefs.server(language)).also {
                        try {
                            // Initialization belongs to the project, even when the first hover was cancelled.
                            withContext(NonCancellable) { it.start() }
                            if(epoch!=epochs.get()) throw CancellationException()
                        } catch(t:Throwable) {
                            it.close()
                            throw t
                        }
                        client?.close()
                        client=it
                    }
                    currentCoroutineContext().ensureActive()
                    used=active
                    active.sync(d,key,text,rev)
                    active
                }
            }
            if(d.revision!=rev || client!==c) return null
            val answer=withContext(Dispatchers.IO) { action(c,key,text) }
            if(client!==c || epoch!=epochs.get()) return null
            state="Ready"
            answer.takeIf { d.revision==rev && key==uri(d,root) }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            mutex.withLock {
                if(epoch==epochs.get() && client===used) {
                    client?.close()
                    client=null
                    state="Offline · "+e.message
                }
            }
            null
        }
    }
    suspend fun didSave(d:Document,root:File) {
        if(d.dirty) return
        query(d,root) {c,uri,_ -> c.saved(uri)}
        if(language=="lumen" && !d.dirty) analyze(d,root)
    }
    suspend fun rename(d:Document,root:File,name:String):Boolean {
        val pos=position(d.row,d.col)
        val result=query(d,root) { c,uri,_ ->
            val response=c.request("textDocument/rename",mapOf("textDocument" to mapOf("uri" to uri),
                "position" to pos,"newName" to name))
            if(!response.isJsonObject) return@query null
            val obj=response.asJsonObject
            val changes=obj.obj("changes")
            val documents=obj.array("documentChanges")
            when {
                changes.size()==1 && changes.has(uri) -> changes.array(uri)
                documents.size()==1 && documents[0].asJsonObject.obj("textDocument").str("uri")==uri ->
                    documents[0].asJsonObject.array("edits")
                else -> null
            }
        } ?: return false
        return d.applyEdits(d.readEdits(result),d.value.selection.end)
    }
    suspend fun analyze(d:Document,root:File) {
        val starts=d.offsets
        val result=query(d,root) { c,key,text ->
            val param=mapOf("textDocument" to mapOf("uri" to key))
            val raw=c.semanticTokens(key) ?: return@query null
            val mapping=if(language=="lumen") roles else c.legend
            val marks=SemanticMarks(raw,starts,text.length,mapping,c.docMask,c.warningMask)
            val hints=if(!prefs.server(language).hints || !c.inlays) emptyList() else c.request("textDocument/inlayHint",param+
                ("range" to mapOf("start" to position(0,0),"end" to position(starts.lastIndex,text.length-starts.last()))))
                .let { if(it.isJsonArray)it.asJsonArray else JsonArray() }.mapNotNull {
                    val h=it.asJsonObject
                    val pos=h.obj("position")
                    val at=(starts.getOrNull(pos.num("line")) ?: return@mapNotNull null)+pos.num("character")
                    val label=h.str("label").ifBlank { h.array("label").joinToString("") { it.asJsonObject.str("value") } }
                    if(at !in 0..text.length || label.isBlank()) null else Insert(at," "+label.trim()+" ",h.num("kind")==2)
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
        val supportsImports=language=="cpp" || language=="c" || language=="python"
        val choices=completionItems(items,d.prefix(),client?.resolveCompletion==true,d.takeIf { supportsImports })
        return if(supportsImports && !prefs.server(language).imports) choices.filter { it.importEdits.isEmpty() } else choices
    }
    suspend fun documentation(d:Document,root:File,item:Suggestion):HoverTip? {
        item.documentation?.let { return it }
        val raw=item.resolveItem ?: return null
        val start=d.prefixStart()
        val line=d.offsets.line(start)
        val startPos=position(line,start-d.offsets[line])
        var end=d.value.selection.max
        // Lumen resolves a temporary complete word. Include the suffix when typing mid-identifier.
        if(d.isLumen) while(end<d.text.length && (d.text[end].isLetterOrDigit() || d.text[end]=='_')) end++
        return withTimeoutOrNull(2500) {
            query(d,root) { c,uri,text ->
                if(!c.resolveCompletion) return@query null
                val request=if(language=="lumen") raw.deepCopy().apply {
                    // repStart is an LSP position, prefixLen is a length in the server's UTF-8 buffer.
                    add("data",gson.toJsonTree(mapOf("uri" to uri,"repStart" to startPos,
                        "prefixLen" to text.substring(start,end).toByteArray().size)))
                } else raw
                c.request("completionItem/resolve",request).takeIf { it.isJsonObject }
                    ?.asJsonObject?.completionDoc()
            }
        }
    }
    fun forget(d:Document) {
        val c=client ?: return
        val key=uri(d,c.root)
        scope.launch { mutex.withLock { withContext(Dispatchers.IO) { runCatching { c.forget(key) } } } }
    }
    fun close() { epochs.incrementAndGet(); client?.close(); client=null; state="Idle" }
}

class Console(private val w:Workspace) {
    private val scope get()=w.scope
    var text by mutableStateOf("")
    private var executing by mutableStateOf(false)
    var session by mutableStateOf<TerminalSession?>(null)
        private set
    val running get()=session?.running ?: executing
    @Volatile private var current:Process?=null
    private var generation=0
    fun start(cmd:List<String>,interactiveTitle:String?) {
        if(interactiveTitle==null || w.parent==null) {
            sequence(listOf(Step.Run(cmd)),w.dir) {}
            return
        }
        dispose()
        text=""
        session=TerminalSession(w,interactiveTitle) { cmd }.apply { focus() }
    }
    fun sequence(steps:List<Step>,dir:File,open:(File)->Unit) {
        dispose()
        val key=generation
        executing=true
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
            finally { if(generation==key) { executing=false;current=null } }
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
        session?.stop()
        current?.let { p ->
            p.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            p.destroyForcibly()
            text+="\nStopped"
        }
        current=null
        executing=false
    }
    fun dispose() {
        stop()
        session?.dispose()
        session=null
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
