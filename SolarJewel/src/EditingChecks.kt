package solar

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.io.File
import java.nio.file.Files
import javax.swing.JOptionPane
import kotlinx.coroutines.*

private fun verifyPairs() {
    for(pair in listOf("()","[]","{}","\"\"","''")) {
        val d=Document(null,"test.lm","")
        check(d.typePair(pair.first()) && d.text==pair && d.col==1)
        d.history(true)
        check(d.text.isEmpty())
        d.history(false)
        check(d.text==pair && d.col==1)
        check(d.eraseEmptyPair() && d.text.isEmpty())
        d.history(true)
        val revision=d.revision
        check(d.typePair(pair.last()) && d.col==2 && d.revision==revision)
    }
    val selected=Document(null,"test.lm","a\nb")
    selected.jump(3,0)
    check(selected.typePair('(') && selected.text=="(a\nb)" && selected.value.selection==TextRange(4,1))
    selected.history(true)
    check(selected.text=="a\nb" && selected.value.selection==TextRange(3,0))
    val quote=Document(null,"test.lm","")
    check(quote.typePair('"'))
    quote.replace("\\")
    check(!quote.typePair('"'))
    quote.replace("\"")
    check(quote.typePair('"') && quote.col==4)
    for(source in listOf("// note","/* comment","\"text","'a","\"\\\"")) {
        val d=Document(null,"test.lm",source)
        d.jump(source.length)
        check(!d.typePair('(') && !d.typePair('"')) { source }
    }
    val block=Document(null,"test.lm","  {}")
    block.jump(3)
    block.insertIndentedLine(2)
    check(block.text=="  {\n    \n  }" && block.col==4 && block.row==1)
    block.history(true)
    check(block.text=="  {}" && block.col==3)
    val paste=Document(null,"test.lm","")
    paste.onEditorInput(TextFieldValue("(",TextRange(1)))
    check(paste.text=="(")
    println("PASS  Bracket and quote pairs, reversed selection, escapes, undo, comments and paste")
}

private suspend fun verifyProjectFiles(root:File)=coroutineScope {
    root.mkdirs()
    val app=Workspace(root,root,this)
    try {
        val folder=app.createProjectItem(root,"src",true)
        val file=app.createProjectItem(folder,"sample.lm",false)
        val dirty=checkNotNull(app.doc)
        dirty.replace("outln 42;")
        dirty.bookmarks.add(0)
        val other=app.createProjectItem(folder,"other.lm",false)
        val clean=checkNotNull(app.doc)
        check(runCatching { app.renameProjectItem(file,other.name) }.isFailure)
        check(runCatching { app.renameProjectItem(file,"../outside.lm") }.isFailure)
        check(runCatching { app.renameProjectItem(root,"outside") }.isFailure)
        val renamed=app.renameProjectItem(file,"Sample.lm")
        check(renamed.name in folder.list().orEmpty() && dirty.name=="Sample.lm")
        val src=app.renameProjectItem(folder,"new src")
        check(dirty.path==src.resolve("Sample.lm") && clean.path==src.resolve(other.name))
        check(dirty.dirty && dirty.bookmarks.single()==0 && dirty.text=="outln 42;")
        check(runCatching { app.trashProjectItem(src) { false } }.isFailure)
        check(src.isDirectory && app.tabs.size==2)
        app.trashProjectItem(src) { Files.move(it.toPath(),root.resolve("mock bin").toPath());true }
        check(app.tabs.single()===dirty && dirty.path==null && dirty.dirty)
        check(dirty.text=="outln 42;" && dirty.name=="Sample.lm")
        check(!src.exists() && app.panes.owner(clean)==null)
        println("PASS  Project rename, overwrite protection, draft preservation and trash failure")
    } finally { app.dispose() }
}

internal suspend fun verifyEditing(root:File)=coroutineScope {
    verifyPairs()
    verifyProjectFiles(root.resolve("project operations"))
    root.mkdirs()
    val app=Workspace(root,root,this)
    val f=root.resolve("main.lm").apply { writeText("outln 1;") }
    app.open(f)
    val doc=checkNotNull(app.doc)
    f.writeText("outln 2;")
    app.open(f)
    check(doc.text=="outln 2;" && !doc.dirty)
    f.writeText("outln 3;")
    check(app.prepareRun(doc) && doc.text=="outln 3;")
    val watch=launch { app.watchFiles() }
    try {
        delay(300)
        writeAtomic(f,"outln 4;")
        withTimeout(5000) { while(doc.text!="outln 4;") delay(50) }
        doc.replace("// local\n",0,0)
        f.writeText("outln 5;")
        delay(500)
        check(doc.dirty && doc.text.endsWith("4;") && !app.save(doc,auto=true))
        check(f.readText()=="outln 5;")
    } finally { watch.cancelAndJoin() }
    val dep=root.resolve("dep.lm").apply {writeText("let x = 1;")}
    root.resolve("mid.lm").writeText("#include \"dep.lm\"")
    app.open(dep)
    val sub=checkNotNull(app.doc)
    sub.replace("let x = 2;",0,sub.text.length)
    val program=root.resolve("program.lm").apply {writeText("// #include \"main.lm\"\n#include \"mid.lm\"\noutln x;")}
    app.open(program)
    check(app.prepareRun(app.doc!!))
    check(!sub.dirty && dep.readText()=="let x = 2;" && doc.dirty)
    val main=app.doc!!
    app.visitDefinition(main,main.text.lastIndexOf('x'),Location(dep,0,4))
    check(app.doc===sub && app.navigateHistory(true) && app.doc===main && main.text[main.col+main.offsets[main.row]]=='x')
    check(app.navigateHistory(false) && app.doc===sub && sub.col==4)
    check(app.navigateHistory(true))
    println("PASS  External changes, atomic replacement, conflict protection and transitive include saves")
    app.split(edge=SplitEdge.Left)
    app.persist()
    val reopened=Workspace(root,root,this)
    reopened.restore()
    check(reopened.panes.layout()==app.panes.layout() && reopened.doc?.path==program)
    reopened.dispose()
    println("PASS  Restore split orientation, tab order and active document")

    val mixed=root.resolve("mixed.lm").apply { writeText("\uFEFFa\r\nb\nc") }
    app.open(mixed)
    val m=app.doc!!
    m.replace("foo\r\nbar\r\n")
    check(app.save(m,auto=true) && mixed.readText()=="\uFEFFfoo\r\nbar\r\na\r\nb\r\nc")
    app.newFile()
    app.doc!!.replace("draft")
    app.recovery.checkpoint()
    val file=root.resolve("recovery").listFiles()!!.single()
    check(file.renameTo(file.parentFile.resolve("2147483647-orphan.json")))
    val next=Workspace(root,root,this)
    next.recovery.recover { JOptionPane.YES_OPTION }
    check(next.tabs.size==2 && next.tabs.all { it.path==null && it.dirty } && next.doc!!.text=="draft")
    next.recovery.finish()
    next.dispose()
    app.dispose()
    println("PASS  Mixed line endings, CRLF paste and recovery into separate unsaved tabs")

    val d=Document(null,"test.lm","{\n  let a = 1;\n}\noutln a;")
    d.goto(3)
    d.bookmark()
    d.collapsed=setOf(0)
    d.replace("// header\n",0,0)
    check(d.collapsed==setOf(10) && d.bookmarks.single()==4)
    d.goto(4)
    check(d.collapsed==setOf(10))
    d.goto(2)
    check(d.collapsed.isEmpty())
    d.history(true)
    check(d.bookmarks.single()==3)
    val lines=Document(null,"lines.lm","one\ntwo\nthree")
    lines.jump(0,8)
    lines.indentLines(2,false)
    check(lines.text=="  one\n  two\nthree")
    lines.toggleComments()
    check(lines.text=="  // one\n  // two\nthree")
    lines.toggleComments()
    lines.indentLines(2,true)
    check(lines.text=="one\ntwo\nthree")
    val h=Document(null,"undo.lm","")
    h.replace("paste")
    for(ch in "abc") h.onEditorInput(TextFieldValue(h.text+ch,TextRange(h.text.length+1)))
    h.history(true)
    check(h.text=="paste")
    h.history(true)
    check(h.text.isEmpty())
    repeat(2) { h.history(false) }
    check(h.text=="pasteabc")
    println("PASS  Undo groups, line commands, bookmarks and selective unfolding")

    val sample=Document(null,"sample.lm","/** hi\n multi */\nfn main() : {\n let x = 10;\n}\n")
    val rng=kotlin.random.Random(42)
    val chunks=listOf("/*","*/","//?","{","\n","}","\"","'","\\","a","let ","42","")
    repeat(1200) { n ->
        sample.syntax.get(sample.text,sample.offsets)
        val a=rng.nextInt(sample.text.length+1)
        val b=(a+rng.nextInt(3)).coerceAtMost(sample.text.length)
        sample.replace(chunks.random(rng),a,b)
        val local=sample.syntax.get(sample.text,sample.offsets)
        check(sample.offsets.contentEquals(starts(sample.text)))
        check(local.marks==lexical(sample.text) && local.folds==braces(sample.text,sample.offsets)) { "Relex $n at $a..$b in "+sample.text }
    }
    val change=lspChange("a\n🙂x","a\n😃x")
    check(change["text"]=="😃" && (change["range"] as Map<*,*>)["start"]==mapOf("line" to 1,"character" to 0))
    println("PASS  1200 incremental edits match full syntax and fold scans, UTF-16 LSP changes")
    val java=ProcessHandle.current().info().command().orElseThrow()
    val server=LanguageService(this,app.prefs,"lumen",
        listOf(java,"-Dsolar.home="+home.path,"-cp",System.getProperty("java.class.path"),TestLanguageServer::class.java.name))
    try {
        val source=Document(null,"fixture.lm","let a = 1;")
        val slow=launch { server.analyze(source,root) }
        withTimeout(7000) { while(!root.resolve("waiting").exists()) delay(10) }
        check(withTimeout(3000) { server.hover(source,root,4) }?.text=="ready" && !slow.isCompleted)
        slow.cancelAndJoin()
        source.replace("2",8,9)
        withTimeout(3000) { while(!root.resolve("cancelled").exists()) delay(10) }
        check(server.hover(source,root,4)?.text=="incremental")
        println("PASS  Hover during analysis, request cancellation and incremental sync")
    } finally { server.close() }
}

// Hold the token reply until cancelled and answer hover requests out of order.
internal object TestLanguageServer {
    @JvmStatic fun main(args:Array<String>) {
        val input=System.`in`.buffered()
        fun line()=buildString {
            while(true) {
                val b=input.read()
                if(b<0) throw java.io.EOFException()
                if(b==10) break
                if(b!=13) append(b.toChar())
            }
        }
        var hover="ready"
        var slowId=-1
        while(true) {
            val n=line().substringAfter(": ").toInt()
            check(line().isEmpty())
            val message=com.google.gson.JsonParser.parseString(input.readNBytes(n).decodeToString()).asJsonObject
            val result=when(message.str("method")) {
                "initialize" -> mapOf("capabilities" to mapOf("textDocumentSync" to 2,
                    "semanticTokensProvider" to mapOf("legend" to mapOf("tokenTypes" to listOf("variable")))))
                "textDocument/semanticTokens/full" -> {
                    slowId=message.num("id")
                    File("waiting").createNewFile()
                    continue
                }
                "$/cancelRequest" -> {
                    check(message.obj("params").num("id")==slowId)
                    File("cancelled").createNewFile()
                    continue
                }
                "textDocument/didChange" -> {
                    val edit=message.obj("params").array("contentChanges").single().asJsonObject
                    check(edit.str("text")=="2" && edit.obj("range").obj("start").num("character")==8)
                    hover="incremental"
                    continue
                }
                "textDocument/hover" -> mapOf("contents" to hover)
                else -> continue
            }
            val response=com.google.gson.Gson().toJson(mapOf("jsonrpc" to "2.0","id" to message.num("id"),"result" to result)).toByteArray()
            System.out.write(("Content-Length: "+response.size+"\r\n\r\n").toByteArray())
            System.out.write(response)
            System.out.flush()
        }
    }
}
