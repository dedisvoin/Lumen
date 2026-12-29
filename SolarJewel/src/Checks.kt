package solar

import java.nio.file.Files
import java.io.File
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import kotlinx.coroutines.*

private fun verifyHighlighting() {
    check(isLumenSignature("const strict let x: *i64") && isLumenSignature("typeof"))
    check(!isLumenSignature("Example") && !isLumenSignature("Return value"))
    val generic=lexical("fn identity[T](value: T) -> T",signature=true)
    check(generic.map { it.kind }==listOf("keyword","function_name","type_parameter","variable",
        "type_parameter","type_parameter")) { generic }
    val spec=Document.read(home.resolve("SPEC.md"))
    val folds=braces(spec.text,spec.offsets)
    val display=Display(spec.text,jetBrainsDark,spec.offsets,Analysis(),true,folds,emptySet())
    check(display.annotated.text==spec.text && display.visibleRows.size==spec.offsets.size)
    for (quote in listOf('"','\'')) {
        val literal=quote+"x".repeat(100_000)+"\\$quote}".repeat(20_000)+"\n{"+quote
        val text="{\n$literal /* } */ // {\n}"
        check(braces(text,starts(text))==mapOf(0 to text.lastIndex))
        check(lexical(text).first()==Mark(2,2+literal.length,"string"))
        val unfinished=literal.dropLast(1)+"\\"
        check(lexical(unfinished)==listOf(Mark(0,unfinished.length,"string")))
        check(braces(unfinished,starts(unfinished)).isEmpty())
    }
    println("PASS  SPEC.md, long strings, escaped quotes, incomplete literals and folding")
    fun render(text:String,analysis:Analysis)=
        Display(text,jetBrainsDark,starts(text),analysis,true,emptyMap(),emptySet())
    val missing=Problem(0,7,7,"Expected ';'",false)
    for(suffix in listOf("","\n","  // comment","\n\noutln typeof(a);")) {
        val source="outln a"+suffix
        val view=render(source,Analysis(issues=listOf(missing)))
        check(view.annotated==render(source,Analysis()).annotated)
        check(view.underlines==listOf(Underline(6,7,missing)) && view.issueAt(6)==missing)
    }
    val error=Problem(0,0,3,"error",false)
    val warning=error.copy(warning=true)
    val marked=Analysis(issues=listOf(error,warning),hints=listOf(Insert(1,"hint")))
    val view=render("let",marked)
    check(view.annotated==render("let",marked.copy(issues=emptyList())).annotated)
    check(view.issueAt(0)==error && view.issueAt(2)==null && view.issueAt(5)==error)
    check(render("",Analysis(issues=listOf(error))).underlines.single().start==0)
    println("PASS  Diagnostic underlines preserve syntax colors and handle EOF, line breaks and hints")
}

private suspend fun verifyIncludes(root:File) {
    val sub=root.resolve("lib dir/sub-folder").apply { mkdirs() }
    sub.resolve("file.name.lm").writeText("")
    sub.resolve("file2.cpp").writeText("")
    sub.resolve(".hidden").writeText("")
    val d=Document(null,"test.lm","")
    fun type(s:String) = d.onEditorInput(TextFieldValue(s,androidx.compose.ui.text.TextRange(s.length)))
    type("  #cppinclude \"lib dir\\sub-folder/fi")
    check(d.suggestAt==d.text.length && d.prefix()=="fi")
    val files=checkNotNull(d.includePrefix()).entries(root)
    check(files.map { it.name }==listOf("file2.cpp","file.name.lm"))
    d.complete(files.first(),true)
    check(d.text=="  #cppinclude \"lib dir\\sub-folder/file2.cpp\"" && d.includePrefix()==null)
    check(d.includeAt(d.text.indexOf("file2"))=="lib dir/sub-folder/file2.cpp")
    check(d.includeAt(3)==null)
    type("#include \"lib dir/sub-folder/file.nxxx\" // note")
    d.jump(d.text.indexOf("xxx"))
    check(d.prefix()=="file.n")
    d.complete(files.last(),true)
    check(d.text=="#include \"lib dir/sub-folder/file.name.lm\" // note")
    type("#include \"lib dir/sub-folder/")
    check(checkNotNull(d.includePrefix()).entries(root).map { it.name }==listOf("file.name.lm","file2.cpp"))
    type("#include \"lib dir/sub-folder/.")
    check(checkNotNull(d.includePrefix()).entries(root).single().name==".hidden")
    type("#include \"missing/")
    check(checkNotNull(d.includePrefix()).entries(root).isEmpty())
    type("// #include \"st")
    check(d.includePrefix()==null)
    type("#include \"lib dir/file.lm\"")
    check(d.includePrefix()==null)
    println("PASS  Local include paths, #cppinclude, spaces, separators, extensions and existing quotes")
}

fun verify() = runBlocking {
    verifyHighlighting()
    val plain=com.google.gson.JsonParser.parseString("""{"kind":"plaintext","value":"**raw**"}""")
    check(hoverTip(plain)==HoverTip("**raw**"))
    val marked=com.google.gson.JsonParser.parseString("""[{"language":"cpp","value":"int x;"},"**info**"]""")
    check(hoverTip(marked)==HoverTip("```cpp\nint x;\n```\n\n**info**",markdown=true))
    println("PASS  LSP plaintext and legacy Markdown hover formats")
    val root=Files.createTempDirectory("solar-check-").toFile()
    val app=Workspace(root,root,this)
    try {
        check(app.prefs.colors===jetBrainsDark && app.prefs.font=="JetBrains Mono")
        for(p in app.prefs.themes) {
            check(setOf(p.style("comment"),p.style("comment_doc"),p.style("comment_warning")).size==3) { p.name }
        }
        val golden=app.prefs.themes.first { it.name=="Golden Hour" }
        check(!golden.dark && golden.bg==androidx.compose.ui.graphics.Color(0xfff5ede6))
        app.prefs.colors=golden
        app.prefs.toolsRatio=.65f
        app.prefs.stackedRatio=.42f
        app.prefs.lsp=true
        app.prefs.hints=true
        val code="#macro ptr_to(T) { *T }\nstrict let a: #ptr_to(i64) = new 10;\nfn sum(a:i64,b:i64)->i64 : ret a+b;\noutln sum(3,4);\n"
        val f=root.resolve("macro sample.lm")
        f.writeText("\uFEFF"+code.replace("\n","\r\n"))
        app.open(f)
        val d=checkNotNull(app.doc)
        check(d.bom && d.text==code && d.eol=="\r\n")
        d.jump(0)
        d.replace("// test\n")
        check(d.dirty)
        d.history(true)
        check(!d.dirty)
        d.history(false)
        check(app.save(d) && f.readText()=="\uFEFF// test\r\n"+code.replace("\n","\r\n"))
        d.bookmark()
        app.persist()
        val copy=Workspace(root,root,this)
        copy.restore()
        check(copy.prefs.toolsRatio==.65f && copy.prefs.colors.name==golden.name)
        check(copy.prefs.stackedRatio==.42f && copy.prefs.splitRatio==.56f)
        println("PASS  New UI color scheme and saved tool window size")
        check(copy.doc?.bookmarks?.toList()==d.bookmarks.toList() && copy.doc?.text==d.text) { app.session.readText()+" · "+copy.status }
        copy.dispose()
        println("PASS  UTF-8 BOM, CRLF, history, atomic save, session and bookmarks")
        val hits=searchProject(root,"PTR_TO",mapOf(f to code))
        check(hits.filter { it.file==f }.map { it.row }==listOf(0,1))
        check(searchProject(root,"ptr_to",mapOf(f to "changed")).none { it.file==f })
        println("PASS  Project search, case folding and unsaved buffers")
        d.edit(TextFieldValue(code))
        app.service(d).analyze(d,root)
        check(d.analysis.marks.any { it.kind=="macro_function" }) { app.service(d).state }
        check(d.analysis.issues.none { !it.warning }) { d.analysis.issues }
        check(d.analysis.hints.isNotEmpty())
        val folds=braces(code,d.offsets)
        val display=Display(code,app.prefs.colors,d.offsets,d.analysis,true,folds,emptySet())
        val visual=display.annotated.text
        check(visual.length>code.length)
        for(i in 0..code.length) {
            val mapped=display.originalToTransformed(i)
            check(i==display.transformedToOriginal(mapped))
            if(i<code.length) check(visual[mapped]==code[i])
        }
        val snippet=snapshot(code,"demo.lm","Consolas",app.prefs.colors)
        check(javax.imageio.ImageIO.read(snippet.inputStream()).width>700)
        check(d.text==code)
        val folded="fn xyz() : {\n   echo 1;\n}\necho 2;"
        val pairs=braces(folded,starts(folded))
        val collapsed=Display(folded,app.prefs.colors,starts(folded),Analysis(),true,pairs,pairs.keys)
        check(collapsed.visibleRows.toList()==listOf(0,3))
        check(collapsed.annotated.text.endsWith("echo 2;"))
        println("PASS  Inlay offset mapping, folding and CodeSnap PNG")
        val at=code.indexOf("#ptr_to")+4
        d.jump(at)
        check(app.service(d).hover(d,root,at)?.text?.contains("#macro ptr_to")==true)
        val macro=app.service(d).suggestions(d,root).first { it.name=="#ptr_to" }
        check(macro.kind==1001 && macro.detail.contains("ptr_to"))
        val suggestions=completionItems(com.google.gson.JsonParser.parseString("""
            [{"label":"va_start","kind":15},{"label":"static","kind":14},
             {"label":"start(i64)","kind":3,"detail":"void","textEdit":{"newText":"start"}},
             {"label":"start(str)","kind":3,"detail":"void","insertText":"start"}]
        """).asJsonArray,"sta")
        check(suggestions.map {it.name}==listOf("static","start","start","va_start"))
        check(suggestions.last().match==3 && suggestions[1].suffix=="(i64)")
        val mid=Document(null,"test.lm","obj.staTail();")
        mid.jump(7)
        mid.complete(suggestions[1])
        check(mid.text=="obj.startTail();")
        mid.history(true)
        mid.complete(suggestions[1],true)
        check(mid.text=="obj.start();")
        val incremental=Document(null,"test.lm","")
        fun type(s:String) = incremental.onEditorInput(TextFieldValue(s,androidx.compose.ui.text.TextRange(s.length)))
        type("s")
        type("st")
        check(incremental.suggestAt==2)
        incremental.proposals=suggestions
        type("sta")
        check(incremental.proposals.size==4)
        type("stat")
        check(incremental.proposals.single().name=="static")
        type("stat ")
        check(incremental.suggestAt==-1 && incremental.proposals.isEmpty())
        println("PASS  Completion kinds, overloads, substring matches, Enter and Tab")
        verifyIncludes(root.resolve("include-tests"))
        check(app.service(d).definition(d,root)?.row==0)
        val unsaved=Document(null,"Untitled 1.lm","let n = 10;\noutln n;")
        val target=app.service(unsaved).definition(unsaved,root,unsaved.text.lastIndexOf('n'))
        check(target==Location(null,0,4)) { "Untitled definition: $target" }
        d.edit(TextFieldValue("echo #oops(4);"))
        app.service(d).analyze(d,root)
        check(d.analysis.issues.isNotEmpty())
        println("PASS  Real Lumen LSP tokens, hints, hover, completion, F12 and diagnostics")
        val cpp=translate(app.prefs.compiler,root,code)
        check(cpp.code.isNotBlank() && cpp.match(3)!=null)
        val run=root.resolve("run.lm").apply { writeText("outln 42;") }
        app.open(run)
        app.run()
        withTimeout(60000) { while(app.output.running) delay(50) }
        check("42" in app.output.text && "exit code 0" in app.output.text) { app.output.text }
        println("PASS  C++ source map and compile/run")
        val plan=steps(Task("Echo","echo @AT_FILE\nSLEEP: 0.02\nOPEN: run.lm"),f,root)
        var opened:File?=null
        app.output.sequence(plan,root) {opened=it}
        withTimeout(8000) {while(app.output.running) delay(50)}
        check(f.name in app.output.text && opened==run) { app.output.text }
        app.preview(Extra.Split)
        app.focused=d
        check(app.active===d)
        app.settingsTab()
        app.dropTab(SettingsTab,SplitEdge.Bottom)
        check(app.settingsInSide && app.secondary==null && d in app.tabs && app.doc?.path==run)
        app.dropTab(d,SplitEdge.Right)
        check(app.secondary===d && app.settingsOpen && !app.settingsInSide)
        app.dropTab(SettingsTab,SplitEdge.Left)
        app.closeActive()
        check(!app.settingsOpen && app.extra==null && app.doc?.path==run && d in app.tabs)
        println("PASS  Swap a split file with Settings and close the focused settings pane")
        println("PASS  Task execution, path with spaces, delayed open and split editor")
        if(System.getenv("SOLAR_CHECK_SERVERS")=="1") {
            val cases=listOf("calc.cpp" to "int twice(int x) {return 2*x;}\nint main(){return twice(3);}\n",
                             "calc.py" to "def twice(x: int) -> int:\n    return 2*x\nprint(twice(3))\n")
            for((name,src) in cases) {
                val file=root.resolve(name).apply { writeText(src) }
                val sample=Document.read(file)
                val service=app.service(sample)
                service.analyze(sample,root)
                check(service.state=="Ready") {service.state}
                val tip=service.hover(sample,root,src.lastIndexOf("twice")+2)
                check(tip!=null && "twice" in tip.text) {name+" hover: "+tip+" state: "+service.state}
                sample.edit(TextFieldValue(if(name.endsWith("cpp")) "int main() { return missing; }" else "print(missing)"))
                service.analyze(sample,root)
                withTimeout(12000) {while(sample.analysis.issues.isEmpty()) delay(100)}
                println("PASS  "+name+" live hover and diagnostics")
            }
        }
    } finally { app.dispose();root.deleteRecursively() }
}


// The Compose graphics layer excludes both DWM and the JBR caption buttons.
// Inspect just the caption area of the active smoke window at native resolution.
suspend fun verifyCaption(window:androidx.compose.ui.awt.ComposeWindow,
                          bar:com.jetbrains.WindowDecorations.CustomTitleBar) {
    val robot=java.awt.Robot(window.graphicsConfiguration.device)
    suspend fun sample(name:String) {
        delay(550)
        check(window.isActive && window.isShowing)
        val pane=window.contentPane
        val origin=pane.locationOnScreen
        val width=bar.rightInset.toInt()
        val rect=java.awt.Rectangle(origin.x+pane.width-width,origin.y,width,bar.height.toInt())
        val image=robot.createMultiResolutionScreenCapture(rect).resolutionVariants.last() as java.awt.image.BufferedImage
        if(System.getenv("SOLAR_CAPTURE")=="1")
            javax.imageio.ImageIO.write(image,"png",home.resolve("build_input/jewel-caption-"+name+".png"))
        // The minimize glyph should have a single horizontal stroke, centered
        // vertically. A second, dimmer stroke above it indicates DWM bleed.
        val x=image.width/6
        fun brightness(y:Int)=java.awt.Color(image.getRGB(x,y)).green
        val h=image.height
        val background=brightness(h/5)
        // The native top resize border used to leave a pale strip over Acrylic.
        // Compare two empty points above the glyph, skipping the outermost edge.
        check(kotlin.math.abs(brightness(h/10)-brightness(h/4))<18) {
            "Uneven title bar background in "+name
        }
        val strokes=(h/5 until h*4/5).filter { brightness(it)>background+20 }
        check(strokes.isNotEmpty() && strokes.all { it in h*2/5..h*3/5 }) {
            "Unexpected minimize strokes in "+name+" caption: "+strokes
        }
    }
    val state=window.extendedState
    try {
        sample("normal")
        if(System.getProperty("os.name").startsWith("Windows 11") && System.getenv("SOLAR_BLUR")!="0") {
            // Ask Windows to recalculate the frame without changing the window size.
            val flags=WinUser.SWP_FRAMECHANGED or WinUser.SWP_NOCOPYBITS or WinUser.SWP_NOSIZE or
                WinUser.SWP_NOMOVE or WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE
            val hwnd=HWND(Native.getWindowPointer(window))
            val style=User32.INSTANCE.GetWindowLong(hwnd,WinUser.GWL_STYLE)
            check(style and WinUser.WS_CAPTION==WinUser.WS_CAPTION) { "Native window caption style lost" }
            check(User32.INSTANCE.SetWindowPos(hwnd,null,0,0,0,0,flags))
            sample("repainted")
        }
        window.extendedState=java.awt.Frame.MAXIMIZED_BOTH
        sample("maximized")
    } finally {
        window.extendedState=state
        delay(400)
    }
    sample("restored")
    println("PASS  Single caption in normal, maximized and restored windows")
}

// Opt in only on an interactive Windows desktop. Exercise native window dragging,
// which cannot be verified by dispatching synthetic Compose pointer events.
suspend fun verifyTitleBar(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,
                           bar:com.jetbrains.WindowDecorations.CustomTitleBar) {
    val mouse=java.awt.Robot(window.graphicsConfiguration.device)
    val old=java.awt.MouseInfo.getPointerInfo().location
    val left=java.awt.event.InputEvent.BUTTON1_DOWN_MASK
    val before=window.location
    val pane=window.contentPane
    suspend fun pressAt(x:Int,dx:Int) {
        val origin=pane.locationOnScreen
        val start=java.awt.Point(origin.x+x,origin.y+22)
        mouse.mouseMove(start.x,start.y)
        delay(180)
        check(window.isActive && java.awt.MouseInfo.getPointerInfo().location.distance(start)<3) {
            "Smoke window must be active and unobstructed"
        }
        mouse.mousePress(left)
        try {
            delay(100)
            if(dx!=0) for(i in 1..10) {
                mouse.mouseMove(start.x+dx*i/10,start.y+3*i)
                delay(35)
            }
        } finally { mouse.mouseRelease(left) }
        delay(320)
    }
    try {
        pressAt(pane.width/2,50)
        val moved=window.location
        check(moved.distance(before)>20) { "Title bar drag failed: "+before+" -> "+moved }
        println("PASS  Native title bar drag "+before+" -> "+moved)
        pressAt(pane.width-bar.rightInset.coerceAtLeast(138f).toInt()-16,0)
        check(w.settings && moved.distance(window.location)<3) { "Settings button did not receive click" }
        w.closeActive()
        println("PASS  Settings button in title bar")
        pressAt(22,0)
        check(w.menu && moved.distance(window.location)<3) { "Main menu did not receive click" }
        w.menu=false
        delay(200)
        println("PASS  Main menu in title bar")
    } finally { mouse.mouseMove(old.x,old.y) }
}


// Optional visual test on a Windows desktop. A private striped window sits
// underneath Solar. Sample only fixed pixels inside the active test frame.
class BackdropTest {
    private val pattern=object:javax.swing.JPanel() {
        override fun paintComponent(g:java.awt.Graphics) {
            for(x in 0 until width step 4) {
                g.color=if(x%8==0) java.awt.Color.BLACK else background
                g.fillRect(x,0,4,height)
            }
        }
    }
    private val under=javax.swing.JWindow().apply {
        focusableWindowState=false
        contentPane=pattern
    }
    fun showBehind(window:java.awt.Window) {
        under.bounds=window.bounds
        pattern.background=java.awt.Color.RED
        under.isVisible=true
    }
    fun dispose()=under.dispose()

    suspend fun verify(window:androidx.compose.ui.awt.ComposeWindow) {
        val robot=java.awt.Robot(window.graphicsConfiguration.device)
        val size=window.size
        suspend fun sample(color:java.awt.Color):List<java.awt.Color> {
            pattern.background=color
            delay(550)
            check(window.isActive && window.isShowing)
            val origin=window.contentPane.locationOnScreen
            fun pixel(x:Int,y:Int)=robot.getPixelColor(origin.x+x,origin.y+y)
            val y=window.contentPane.height/2
            val rail=pixel(16,y)
            val next=pixel(20,y)
            val panel=pixel(100,y)
            check(kotlin.math.abs(rail.red-next.red)<8 && kotlin.math.abs(rail.blue-next.blue)<8)
            check(panel.red<80 && panel.blue<80) { "Project panel lost contrast" }
            // Sample the empty area above the minimize glyph, inside the native controls.
            val caption=pixel(window.contentPane.width-115,9)
            return listOf(rail,caption)
        }
        try {
            for(offset in listOf(0,65)) {
                window.setSize(size.width-offset,size.height-offset)
                val red=sample(java.awt.Color.RED)
                val blue=sample(java.awt.Color.BLUE)
                for((index,area) in listOf("rail","caption").withIndex()) {
                    check(red[index].red>blue[index].red+8 && blue[index].blue>red[index].blue+8) {
                        "Acrylic is obscured under the "+area
                    }
                }
            }
            println("PASS  Live blur and resize")
        } finally {
            window.size=size
            delay(300)
        }
    }
}


// Use Compose's actual geometry and send events only to this test window.
@OptIn(androidx.compose.runtime.tooling.ComposeToolingApi::class)
private fun androidx.compose.ui.awt.ComposeWindow.findControl(label:String):SemanticsNode? {
    fun find(node:SemanticsNode):SemanticsNode? {
        val config=node.config
        if(config.getOrNull(SemanticsProperties.TestTag)==label ||
            config.getOrNull(SemanticsProperties.EditableText)?.text==label ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text==label }==true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label)==true) return node
        return node.children.firstNotNullOfOrNull(::find)
    }
    return semanticsOwners.firstNotNullOfOrNull { find(it.unmergedRootSemanticsNode) }
}

suspend fun verifyLineNumbers(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,dir:File) {
    val opts=w.prefs
    val size=opts.size
    val spacing=opts.spacing
    val wrap=opts.wrap
    try {
        opts.size=15
        opts.spacing=6
        for(wrapped in listOf(false,true)) {
            opts.wrap=wrapped
            val file=dir.resolve(if(wrapped) "wrapped.lm" else "lines.lm")
            file.writeText(buildString {
                append("fn test() -> void : {\n")
                repeat(100) { i ->
                    append("    // ")
                    if(wrapped && i%4==0) append("word ".repeat(42))
                    append("line\n")
                }
                append("}")
            })
            w.open(file,60,8)
            val doc=checkNotNull(w.doc)
            withTimeout(6000) { while(doc.analysis.marks.isEmpty()) delay(60) }
            delay(300)
            fun top()=window.findControl("61")?.boundsInWindow?.top
            val initial=checkNotNull(top())
            val samples=mutableSetOf<Float?>()
            repeat(6) {
                doc.replace("x")
                repeat(4) {
                    androidx.compose.runtime.withFrameNanos { }
                    samples.add(top())
                }
            }
            withTimeout(6000) { while(doc.analysis.marks.isEmpty()) delay(60) }
            samples.add(top())
            check(samples==setOf(initial)) { "Line 61 moved during typing (wrap=$wrapped): $initial -> $samples" }
        }
        println("PASS  Stable line numbers while editing scrolled and wrapped code")
    } finally {
        opts.size=size
        opts.spacing=spacing
        opts.wrap=wrap
    }
}

suspend fun verifyCommentColors(w:Workspace,dir:File,capture:suspend (String)->Unit) {
    val source="// this base comment\n//? this is doc comment\n\n/*?\nThis is\nmulti line\ndoc comment\n*/\n\n//! this is warning comment\n/*! warning block */"
    val expected=listOf("comment","comment_doc","comment_doc","comment_warning","comment_warning")
    val local=lexical(source)
    check(local.map { it.kind }==expected)
    w.open(dir.resolve("comments.lm").apply { writeText(source) })
    val doc=checkNotNull(w.doc)
    withTimeout(6000) { while(doc.analysis.marks.isEmpty()) delay(60) }
    val server=doc.analysis.marks
    for(i in source.indices) if(source[i]!='\n') {
        check(server.single { i in it.from until it.until }.kind==local.single { i in it.from until it.until }.kind) {
            "Comment color mismatch at "+i
        }
    }
    delay(250)
    capture("comments")
    println("PASS  Local and LSP comment styles, including delimiters and multiline docs")
}

suspend fun verifySpec(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace) {
    val file=home.resolve("SPEC.md")
    w.open(file)
    val doc=checkNotNull(w.doc)
    check(doc.path==file.canonicalFile && doc.text.isNotEmpty())
    withTimeout(10000) { while(window.findControl(doc.text)==null) delay(100) }
    println("PASS  SPEC.md text in Jewel editor")
}

@OptIn(androidx.compose.runtime.tooling.ComposeToolingApi::class)
suspend fun verifyEditorMenu(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,d:Document) {
    fun checkSeparator(previous:String,above:String,below:String) {
        fun y(label:String)=checkNotNull(window.findControl(label)) { label }.boundsInWindow.center.y
        val extra=y(below)-y(above)-(y(above)-y(previous))
        check(extra>window.graphicsConfiguration.defaultTransform.scaleY) { "Missing menu spacing after "+above }
    }
    val before=window.semanticsOwners.size
    val firstLine=d.text.indexOf('\n')
    d.jump(0,firstLine)
    delay(150)
    val editor=checkNotNull(window.findControl(d.text))
    window.clickAt(editor.boundsInWindow.topLeft+androidx.compose.ui.geometry.Offset(40f,10f),MouseEvent.BUTTON3)
    check(window.findControl("Open CodeSnap")!=null) { "Missing Solar context menu" }
    checkSeparator("Paste","Select all","Toggle bookmark")
    check(window.semanticsOwners.size==before+1) { "Right click opened "+(window.semanticsOwners.size-before)+" layers" }
    check(d.value.selection.min==0 && d.value.selection.max==firstLine)
    window.clickControl("Select all")
    check(d.value.selection.length==d.text.length && window.semanticsOwners.size==before)
    window.clickControl("Main menu")
    delay(180)
    checkSeparator("Save","Save as…","Find in files")
    check(window.findControl("Ctrl+S")!=null) { "Missing shortcut in Jewel menu" }
    if(System.getenv("SOLAR_CAPTURE_MENUS")=="1" && window.isActive) {
        val origin=window.contentPane.locationOnScreen
        val rect=java.awt.Rectangle(origin.x,origin.y,330,minOf(640,window.contentPane.height))
        val shot=java.awt.Robot(window.graphicsConfiguration.device).createMultiResolutionScreenCapture(rect)
        javax.imageio.ImageIO.write(shot.resolutionVariants.last() as java.awt.image.BufferedImage,
            "png",home.resolve("build_input/jewel-menu.png"))
    }
    window.clickControl("Find and replace")
    check(!w.menu && w.search)
    w.search=false
    w.replace=false
    delay(300)
    println("PASS  Spacing around separators in main and context menus")
    println("PASS  Single code context menu, selection preserved and Select all")
}

private suspend fun androidx.compose.ui.awt.ComposeWindow.clickControl(label:String) {
    clickAt(checkNotNull(findControl(label)) { "Missing control: "+label }.boundsInWindow.center,MouseEvent.BUTTON1)
}

private suspend fun androidx.compose.ui.awt.ComposeWindow.clickAt(center:androidx.compose.ui.geometry.Offset,button:Int,
    end:androidx.compose.ui.geometry.Offset?=null, ctrl:Boolean=false, dragStep:suspend ()->Unit={delay(22)},
    beforeRelease:suspend ()->Unit={}) {
    val scale=graphicsConfiguration.defaultTransform
    val point=java.awt.Point((center.x/scale.scaleX).toInt(),(center.y/scale.scaleY).toInt())
    val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(contentPane,point.x,point.y))
    var at=javax.swing.SwingUtilities.convertPoint(contentPane,point,target)
    fun send(id:Int,mask:Int,button:Int) {
        // Avoid re-entering Compose's frame dispatcher from a test coroutine.
        val modifiers=if(ctrl) mask or java.awt.event.InputEvent.CTRL_DOWN_MASK else mask
        val event=MouseEvent(target,id,System.currentTimeMillis(),modifiers,at.x,at.y,
            if(button==0) 0 else 1,id==MouseEvent.MOUSE_RELEASED && button==MouseEvent.BUTTON3,button)
        java.awt.EventQueue.invokeLater { target.dispatchEvent(event) }
    }
    send(MouseEvent.MOUSE_MOVED,0,MouseEvent.NOBUTTON)
    send(MouseEvent.MOUSE_PRESSED,MouseEvent.getMaskForButton(button),button)
    delay(45)
    try {
        if(end!=null) {
            for(i in 1..10) {
                val pos=center+(end-center)*(i/10f)
                val next=java.awt.Point((pos.x/scale.scaleX).toInt(),(pos.y/scale.scaleY).toInt())
                at=javax.swing.SwingUtilities.convertPoint(contentPane,next,target)
                send(MouseEvent.MOUSE_DRAGGED,MouseEvent.getMaskForButton(button),MouseEvent.NOBUTTON)
                dragStep()
            }
            delay(150)
            beforeRelease()
        }
    } finally { send(MouseEvent.MOUSE_RELEASED,0,button) }
    delay(130)
}

suspend fun verifyNavigation(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,dir:File) {
    val source="#include \"std/Types.lm\"\nfn twice(value: i64) -> i64 : ret value + value;\nlet n = 2;\noutln twice(n);"
    w.open(dir.resolve("navigation test.lm").apply { writeText(source) })
    val d=checkNotNull(w.doc)
    try {
        withTimeout(6000) { while(d.analysis.marks.isEmpty()) delay(60) }
        delay(180)
        val view=Display(source,w.prefs.colors,d.offsets,d.analysis,w.prefs.hints,emptyMap(),emptySet())
        val field=checkNotNull(window.findControl(view.annotated.text) ?: window.findControl(source))
        val results=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        check(field.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        val layout=results.first()
        fun point(text:String,index:Int=0):androidx.compose.ui.geometry.Offset {
            val at=layout.layoutInput.text.text.lastIndexOf(text)
            check(at>=0) { layout.layoutInput.text.text }
            val box=layout.getBoundingBox(at+index)
            return field.boundsInWindow.topLeft+androidx.compose.ui.geometry.Offset(box.right-box.width*.2f,box.center.y)
        }
        window.clickAt(point("twice"),MouseEvent.BUTTON1)
        check(d.row==3 && d.value.selection.collapsed)
        window.clickAt(point("twice"),MouseEvent.BUTTON1,point("twice",4))
        check(!d.value.selection.collapsed)
        suspend fun jump(text:String,index:Int,expected:Int) {
            window.clickAt(point(text,index),MouseEvent.BUTTON1,ctrl=true)
            check(withTimeoutOrNull(4000) {
                while(d.value.selection!=androidx.compose.ui.text.TextRange(expected)) delay(50)
                true
            }==true) { "Ctrl+click $text: " + d.value.selection + ", " + w.status }
        }
        jump("twice",4,source.indexOf("twice"))
        jump("n)",0,source.indexOf("n ="))
        window.clickAt(point("Types.lm",5),MouseEvent.BUTTON1,ctrl=true)
        withTimeout(4000) { while(w.doc===d) delay(50) }
        val included=checkNotNull(w.doc)
        check(included.path==w.dir.resolve("std/Types.lm").canonicalFile)
        w.closeTab(included)
        println("PASS  Ctrl+click on function, variable after inlay and include path, ordinary click and drag")
    } finally { w.closeTab(d) }
}

suspend fun verifyThemes(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,capture:suspend (String)->Unit) {
    val original=w.prefs.colors
    val doc=w.doc
    suspend fun hoverClose() {
        val center=checkNotNull(window.findControl("Close")).boundsInWindow.center
        val scale=window.graphicsConfiguration.defaultTransform
        val pane=window.contentPane
        val point=java.awt.Point((center.x/scale.scaleX).toInt(),(center.y/scale.scaleY).toInt())
        val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(pane,point.x,point.y))
        val at=javax.swing.SwingUtilities.convertPoint(pane,point,target)
        java.awt.EventQueue.invokeLater {
            target.dispatchEvent(MouseEvent(target,MouseEvent.MOUSE_MOVED,System.currentTimeMillis(),0,at.x,at.y,0,false))
        }
        delay(180)
    }
    w.prefs.colors=w.prefs.themes.first { it.name=="Lumen Daylight" }
    delay(350)
    hoverClose()
    capture("daylight")
    w.settingsTab()
    delay(350)
    capture("daylight-settings")
    window.clickControl("Moss & Honey")
    delay(350)
    check(w.settings && w.prefs.colors.name=="Moss & Honey")
    capture("moss-settings")
    window.clickControl("Close")
    delay(350)
    check(!w.settingsOpen && w.doc===doc)
    hoverClose()
    capture("moss")
    w.prefs.colors=original
    println("PASS  Live light and dark themes in Settings and editor")
}

suspend fun verifyProjectDivider(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace) {
    w.prefs.wrap=false
    w.prefs.lsp=true
    w.open(home.resolve("all_in_one.lm"))
    val d=checkNotNull(w.doc)
    val selection=d.value.selection
    withTimeout(15000) { while(d.analysis.marks.isEmpty()) delay(60) }
    delay(500)
    val rendered=Display(d.text,w.prefs.colors,d.offsets,d.analysis,w.prefs.hints,emptyMap(),emptySet()).annotated.text
    fun layout():androidx.compose.ui.text.TextLayoutResult {
        val results=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        check(checkNotNull(window.findControl(rendered)).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        return results.first()
    }
    fun area()=checkNotNull(window.findControl("editor-area")).boundsInWindow
    val scale=window.graphicsConfiguration.defaultTransform.scaleX.toFloat()
    suspend fun drag(dx:Float) {
        val initial=area()
        val start=androidx.compose.ui.geometry.Offset(initial.left-2.5f*scale,initial.center.y)
        val times=mutableListOf<Long>()
        val before=layout()
        window.clickAt(start,MouseEvent.BUTTON1,start+androidx.compose.ui.geometry.Offset(dx*scale,0f),dragStep={
            times+=kotlin.system.measureTimeMillis { repeat(2) { androidx.compose.runtime.withFrameNanos {} } }
            if(times.size==10) check(layout().multiParagraph===before.multiParagraph) {
                "Dragging the project divider rebuilt the document"
            }
        })
        val after=layout()
        println("Divider wrap="+w.prefs.wrap+" to two frames (ms): "+times+" reused="+(before.multiParagraph===after.multiParagraph))
        check((area().left-initial.left)/dx>0.5f*scale) { "Project divider did not move" }
        if(w.prefs.wrap) {
            val delta=before.layoutInput.constraints.maxWidth-after.layoutInput.constraints.maxWidth
            check(kotlin.math.abs(delta-(area().left-initial.left))<=1f) { "Wrapped layout did not fit the new pane" }
        } else check(before.multiParagraph===after.multiParagraph)
        check(!d.dirty && d.value.selection==selection)
    }
    drag(100f)
    drag(-100f)
    w.prefs.wrap=true
    delay(600)
    drag(100f)
    drag(-100f)
    println("PASS  Project divider with Lumen analysis")
}

suspend fun verifyLargeFolding(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,capture:suspend (String)->Unit) {
    w.prefs.lsp=System.getenv("SOLAR_TEST_FOLD")=="clangd"
    w.prefs.wrap=false
    w.prefs.size=14
    w.open(home.resolve("lumen-lsp.cpp"))
    val d=checkNotNull(w.doc)
    val folds=braces(d.text,d.offsets)
    val brace=folds.keys.first { d.offsets.line(it)>=46 }
    val row=d.offsets.line(brace)
    d.goto(row)
    if(w.prefs.lsp) withTimeout(20000) { while(d.analysis.marks.isEmpty()) delay(100) }
    delay(850)
    val selection=d.value.selection
    val times=mutableListOf<Long>()
    println("Folding "+d.offsets.size+" lines, "+d.analysis.marks.size+" marks, "+d.analysis.hints.size+" hints")
    repeat(8) {
        val next=if(it%2==0) setOf(brace) else emptySet()
        times+=kotlin.system.measureTimeMillis {
            d.collapsed=next
            repeat(2) { androidx.compose.runtime.withFrameNanos {} }
        }
        delay(120)
        val display=Display(d.text,w.prefs.colors,d.offsets,d.analysis,w.prefs.hints,folds,next)
        val field=checkNotNull(window.findControl(display.annotated.text))
        val results=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        check(field.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        val result=results.first()
        check(result.lineCount==display.visibleRows.size)
        check(result.layoutInput.text.spanStyles.size==display.inlineSpans.size)
        if(it==0) capture("folded")
        check(!d.dirty && d.value.selection==selection)
    }
    println("Fold/unfold to two frames (ms): "+times)
    // Click a fold below an off-screen caret and ensure the viewport stays put.
    d.jump(0)
    delay(350)
    val scale=window.graphicsConfiguration.defaultTransform
    val area=checkNotNull(window.findControl("editor-area")).boundsInWindow
    val point=java.awt.Point((area.center.x/scale.scaleX).toInt(),(area.center.y/scale.scaleY).toInt())
    val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(window.contentPane,point.x,point.y))
    val at=javax.swing.SwingUtilities.convertPoint(window.contentPane,point,target)
    withTimeout(6000) {
        while((window.findControl("fold:"+row)?.boundsInWindow?.top ?: area.bottom)>area.center.y) {
            target.dispatchEvent(MouseWheelEvent(target,MouseEvent.MOUSE_WHEEL,System.currentTimeMillis(),
                0,at.x,at.y,0,false,MouseWheelEvent.WHEEL_UNIT_SCROLL,3,2))
            delay(150)
        }
    }
    delay(300)
    fun arrow()=checkNotNull(window.findControl("fold:"+row)).boundsInWindow
    val initial=arrow()
    check(initial.height>0f)
    repeat(2) {
        window.clickAt(arrow().center,MouseEvent.BUTTON1)
        delay(300)
        check((brace in d.collapsed)==(it==0) && d.value.selection.start==0)
        check(arrow().top==initial.top) { "Fold moved from "+initial+" to "+arrow() }
    }
    // At EOF the scroll range shrinks when the last function is folded.
    // Keep the caret on line one, including through a subsequent inlay update.
    val bottomBrace=folds.keys.last()
    val bottomRow=d.offsets.line(bottomBrace)
    fun bottomArrow()=window.findControl("fold:"+bottomRow)?.boundsInWindow
    target.dispatchEvent(MouseWheelEvent(target,MouseEvent.MOUSE_WHEEL,System.currentTimeMillis(),
        0,at.x,at.y,0,false,MouseWheelEvent.WHEEL_UNIT_SCROLL,3,20000))
    withTimeout(6000) { while(bottomArrow()==null) delay(100) }
    delay(450)
    val savedAnalysis=d.analysis
    repeat(2) { pass ->
        window.clickAt(checkNotNull(bottomArrow()).center,MouseEvent.BUTTON1)
        delay(400)
        check((bottomBrace in d.collapsed)==(pass==0) && d.value.selection.start==0)
        check(bottomArrow()!=null) { "Lost line "+(bottomRow+1)+" after folding at EOF" }
        println("EOF fold, line "+(bottomRow+1)+" is visible")
        d.analysis=if(pass==0) savedAnalysis.copy(hints=savedAnalysis.hints+Insert(d.offsets[1],"hint: ")) else savedAnalysis
        delay(500)
        check(bottomArrow()!=null) { "Lost line "+(bottomRow+1)+" after inlay update" }
    }
    println("PASS  Folding at EOF with an off-screen caret and delayed inlays")
    w.prefs.wrap=true
    d.jump(d.offsets[row],d.offsets[row]+6)
    delay(800)
    check(d.value.selection.length==6)
    window.clickAt(arrow().center,MouseEvent.BUTTON1)
    delay(450)
    capture("folded-wrap")
    check(brace in d.collapsed && d.value.selection.length==6 && !d.dirty) {
        "Expected "+brace+" in "+d.collapsed+", selection "+d.value.selection+", dirty="+d.dirty
    }
    println("PASS  Large C++ folding, gutter clicks, scroll position, wrapping and selection")
}

suspend fun verifyLargeZoom(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,capture:suspend (String)->Unit) {
    w.prefs.lsp=System.getenv("SOLAR_TEST_ZOOM")=="clangd"
    w.prefs.size=14
    w.prefs.wrap=false
    w.open(home.resolve("lumen-lsp.cpp"),4,12)
    val d=checkNotNull(w.doc)
    val selection=d.value.selection
    if(w.prefs.lsp) {
        withTimeout(20000) { while(d.analysis.marks.isEmpty()) delay(100) }
        println("C++ analysis: "+d.analysis.marks.size+" marks, "+d.analysis.hints.size+" hints")
    }
    val rendered=if(d.analysis.hints.isEmpty()) d.text else
        Display(d.text,w.prefs.colors,d.offsets,d.analysis,w.prefs.hints,emptyMap(),emptySet()).annotated.text
    withTimeout(20000) { while(window.findControl(rendered)==null) delay(50) }
    delay(500)
    val field=checkNotNull(window.findControl(rendered))
    val scale=window.graphicsConfiguration.defaultTransform
    val point=java.awt.Point((field.boundsInWindow.center.x/scale.scaleX).toInt(),
        (field.boundsInWindow.center.y/scale.scaleY).toInt())
    val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(window.contentPane,point.x,point.y))
    val at=javax.swing.SwingUtilities.convertPoint(window.contentPane,point,target)
    fun layout():androidx.compose.ui.text.TextLayoutResult {
        val results=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        check(checkNotNull(window.findControl(rendered)).config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        return results.first()
    }
    val initial=layout()
    val times=mutableListOf<Long>()
    for(rotation in listOf(-1,-1,-1,-1,-1,1,1,1,1,1)) {
        val old=w.prefs.size
        times+=kotlin.system.measureTimeMillis {
            target.dispatchEvent(MouseWheelEvent(target,MouseEvent.MOUSE_WHEEL,System.currentTimeMillis(),
                MouseEvent.CTRL_DOWN_MASK,at.x,at.y,0,false,MouseWheelEvent.WHEEL_UNIT_SCROLL,3,rotation))
            withTimeout(10000) { while(w.prefs.size==old) delay(1) }
            repeat(2) { androidx.compose.runtime.withFrameNanos {} }
        }
        check(w.prefs.size==old-rotation)
    }
    println("Ctrl+wheel to two frames (ms): $times")
    check(initial.multiParagraph===layout().multiParagraph) { "Wheel rebuilt the entire C++ layout" }
    check(w.prefs.size==14 && !d.dirty && d.value.selection==selection)
    w.prefs.zoomBy(7)
    delay(350)
    capture("large-zoom")
    val pos=d.offsets[5]+6
    val glyph=initial.getBoundingBox(pos)
    val origin=checkNotNull(window.findControl(rendered)).boundsInWindow.topLeft
    window.clickAt(origin+androidx.compose.ui.geometry.Offset(glyph.left+glyph.width*.2f,glyph.center.y)*1.5f,MouseEvent.BUTTON1)
    check(d.value.selection.start==pos) { "Zoomed click at $pos gave "+d.value.selection }
    fun scroll()=target.dispatchEvent(MouseWheelEvent(target,MouseEvent.MOUSE_WHEEL,System.currentTimeMillis(),
        0,at.x,at.y,0,false,MouseWheelEvent.WHEEL_UNIT_SCROLL,3,7))
    repeat(4) { scroll(); delay(80) }
    delay(350)
    // The diagnostics badge can contain the same number as a line in the gutter.
    fun scrolled()=(1..5).count { window.findControl(it.toString())!=null }<=1
    check(scrolled()) { "Expected to scroll past the first line" }
    w.prefs.zoomBy(-7)
    delay(350)
    check(scrolled()) { "Zoom jumped back to caret" }
    w.prefs.wrap=true
    delay(1200)
    repeat(4) { scroll(); delay(80) }
    delay(350)
    check(scrolled())
    val wrapped=layout()
    w.prefs.zoomBy(2)
    repeat(2) { androidx.compose.runtime.withFrameNanos {} }
    check(layout().multiParagraph===wrapped.multiParagraph) { "Wrapped text reflowed during wheel input" }
    delay(1200)
    check(layout().layoutInput.style.fontSize.value==16f && !d.dirty && scrolled())
    println("PASS  Large C++ zoom, layout reuse, caret mapping, scroll position and delayed wrap")
}

suspend fun verifyZoom(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,capture:suspend (String)->Unit) {
    val original=w.prefs.size
    withTimeout(6000) { while(window.findControl("cpp-preview")==null) delay(80) }
    val preview=checkNotNull(window.findControl("cpp-preview")).boundsInWindow
    val area=checkNotNull(window.findControl("editor-area")).boundsInWindow
    val scale=window.graphicsConfiguration.defaultTransform
    suspend fun wheel(x:Float,rotation:Int,ctrl:Boolean=true) {
        val point=java.awt.Point((x/scale.scaleX).toInt(),(preview.center.y/scale.scaleY).toInt())
        val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(window.contentPane,point.x,point.y))
        val at=javax.swing.SwingUtilities.convertPoint(window.contentPane,point,target)
        val mask=if(ctrl) MouseEvent.CTRL_DOWN_MASK else 0
        java.awt.EventQueue.invokeLater {
            target.dispatchEvent(MouseWheelEvent(target,MouseEvent.MOUSE_WHEEL,System.currentTimeMillis(),mask,
                at.x,at.y,0,false,MouseWheelEvent.WHEEL_UNIT_SCROLL,3,rotation))
        }
        delay(180)
    }
    fun numberHeight():Float {
        fun number(node:SemanticsNode):SemanticsNode? {
            if(node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.toIntOrNull()!=null }==true &&
                node.boundsInWindow.height>0) return node
            return node.children.firstNotNullOfOrNull(::number)
        }
        return checkNotNull(number(checkNotNull(window.findControl("cpp-preview")))).boundsInWindow.height
    }
    try {
        val height=numberHeight()
        wheel(preview.center.x,-1)
        check(w.prefs.size==original+1) { "Ctrl+wheel in C++ preview: "+w.prefs.size }
        wheel((area.left+preview.left)/2,1)
        check(w.prefs.size==original) { "Ctrl+wheel in editor: "+w.prefs.size }
        w.prefs.size=35
        delay(200)
        wheel(preview.left+25,-1)
        check(w.prefs.size==36 && numberHeight()>height*1.6f)
        capture("cpp-zoom")
        wheel(preview.center.x,-1)
        check(w.prefs.size==36)
        wheel(preview.center.x,1,ctrl=false)
        check(w.prefs.size==36) { "Plain wheel changed zoom" }
        println("PASS  Ctrl+wheel in editor and C++ preview, line number scaling and zoom limit")
    } finally { w.prefs.size=original }
}

suspend fun verifyDiagnosticTip(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,dir:File,capture:suspend (String)->Unit) {
    val file=dir.resolve("hover.lm").apply { writeText("const let a = 1;\n\na = 2;") }
    w.open(file)
    val doc=checkNotNull(w.doc)
    try {
        withTimeout(6000) { while(doc.analysis.issues.none { !it.warning }) delay(80) }
        val error=doc.analysis.issues.first { !it.warning }
        check(error.row==2 && "Cannot reassign" in error.message) { error }
        delay(150)
        capture("const-error")
        val field=checkNotNull(window.findControl(doc.text)).boundsInWindow
        val scale=window.graphicsConfiguration.defaultTransform
        suspend fun hover(x:Int) {
            val point=java.awt.Point((field.left/scale.scaleX).toInt()+x,
                (field.top/scale.scaleY+2.5*(w.prefs.size+4+w.prefs.spacing)).toInt())
            val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(window.contentPane,point.x,point.y))
            val at=javax.swing.SwingUtilities.convertPoint(window.contentPane,point,target)
            java.awt.EventQueue.invokeLater {
                target.dispatchEvent(MouseEvent(target,MouseEvent.MOUSE_MOVED,System.currentTimeMillis(),0,at.x,at.y,0,false))
            }
            delay(650)
        }
        hover(6)
        check(doc.tip==HoverTip(error.message,true) && window.findControl(error.message)!=null) { "Error hover: "+doc.tip }
        hover(150)
        check(doc.tip==null) { "Error tooltip leaked into empty space" }
        doc.analysis=doc.analysis.copy(issues=listOf(error.copy(warning=true)))
        hover(3)
        check(doc.tip==HoverTip(error.message,false)) { "Warning hover: "+doc.tip }
        hover(150)
        println("PASS  Error tooltip on const reassignment, warning styling and empty space")
        fun captureDocs(name:String) {
            if(System.getenv("SOLAR_CAPTURE_DOCS")!="1" || !window.isActive) return
            val origin=window.contentPane.locationOnScreen
            val bounds=checkNotNull(window.findControl("hover-docs")).boundsInWindow
            val rect=java.awt.Rectangle(origin.x+(bounds.left/scale.scaleX).toInt(),
                origin.y+(bounds.top/scale.scaleY).toInt(),(bounds.width/scale.scaleX).toInt(),(bounds.height/scale.scaleY).toInt())
            val shot=java.awt.Robot(window.graphicsConfiguration.device).createMultiResolutionScreenCapture(rect)
            javax.imageio.ImageIO.write(shot.resolutionVariants.last() as java.awt.image.BufferedImage,
                "png",home.resolve("build_input/jewel-hover-$name.png"))
        }
        doc.edit(TextFieldValue("let a = 10;\n\noutln a;"))
        try {
            withTimeout(6000) { while(doc.analysis.marks.isEmpty()) delay(80) }
            hover(54)
            val signature="let a: i64"
            withTimeout(6000) { while(window.findControl(signature)==null) delay(50) }
            val spans=checkNotNull(window.findControl(signature)).config[SemanticsProperties.Text].first().spanStyles
            for(mark in listOf(Mark(0,3,"keyword"),Mark(4,5,"variable"),Mark(7,10,"type"))) {
                check(spans.any { it.start==mark.from && it.end==mark.until && it.item.color==w.prefs.colors.style(mark.kind) }) { spans }
            }
            captureDocs("signature")
            val generic="fn identity[T](value) -> *T"
            doc.tip=HoverTip("**$generic**\n\n---\n\n**fn read(p: *i64) -> *i64**",markdown=true)
            withTimeout(3000) { while(window.findControl(generic)==null) delay(50) }
            check(window.findControl("fn read(p: *i64) -> *i64")!=null)
            hover(150)
            println("PASS  Lumen hover signature colors, generics, pointers and overloads")
        } finally { doc.history(true) }
        doc.edit(TextFieldValue("const let a = 1;\n\noutln typeof(a);"))
        try {
            withTimeout(6000) { while(doc.analysis.marks.isEmpty()) delay(80) }
            hover(62)
            withTimeout(6000) { while(window.findControl("hover-docs")==null) delay(80) }
            val tip=checkNotNull(doc.tip)
            check(tip.markdown && tip.text.startsWith("**typeof**")) { tip }
            check(window.findControl("typeof")!=null)
            val example=tip.text.substringAfter("```lumen\n").substringBefore("\n```")
            check("echo typeof(x)" in example && window.findControl(example)!=null) { example }
            captureDocs("docs")
            println("PASS  Real typeof Markdown title and highlighted Lumen example")
            doc.tip=HoverTip("# Scroll test\n\n- **Item**\n\n| Key | Data |\n| --- | --- |\n| a | 1 |\n\n"+
                (1..45).joinToString("\n\n") { "Paragraph "+it },markdown=true)
            withTimeout(3000) { while(window.findControl("Scroll test")==null) delay(50) }
            check(window.findControl("Item")!=null && window.findControl("Data")!=null)
            val mid=checkNotNull(window.findControl("hover-docs")).boundsInWindow.center
            val point=java.awt.Point((mid.x/scale.scaleX).toInt(),(mid.y/scale.scaleY).toInt())
            val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(window.contentPane,point.x,point.y))
            val at=javax.swing.SwingUtilities.convertPoint(window.contentPane,point,target)
            java.awt.EventQueue.invokeLater {
                target.dispatchEvent(MouseEvent(target,MouseEvent.MOUSE_MOVED,System.currentTimeMillis(),0,at.x,at.y,0,false))
            }
            delay(300)
            check(window.findControl("hover-docs")!=null) { "Documentation closed on pointer entry" }
            val initialTop=checkNotNull(window.findControl("Scroll test")).boundsInWindow.top
            java.awt.EventQueue.invokeLater {
                target.dispatchEvent(MouseWheelEvent(target,MouseEvent.MOUSE_WHEEL,System.currentTimeMillis(),0,
                    at.x,at.y,0,false,MouseWheelEvent.WHEEL_UNIT_SCROLL,3,6))
            }
            delay(550)
            check(window.findControl("hover-docs")!=null) { "Documentation closed on scroll" }
            val title=window.findControl("Scroll test")?.boundsInWindow
            check(title==null || title.height==0f || title.top<initialTop) {
                "Documentation did not scroll at "+mid+" title="+title
            }
            println("PASS  Markdown lists, tables and scrollable documentation")
            hover(180)
        } finally { doc.history(true) }
        val sample="const strict let a: auto = 10;\n\noutln a\n\noutln typeof(a);"
        doc.edit(TextFieldValue(sample))
        try {
            withTimeout(6000) { while(doc.analysis.issues.none { !it.warning }) delay(80) }
            val point=doc.analysis.issues.first { !it.warning }
            check(point.row==2 && point.col==7 && point.end==7) { point }
            delay(200)
            capture("missing-semicolon")
            hover(54)
            check(doc.tip==HoverTip(point.message,true)) { "Missing semicolon hover: "+doc.tip }
            hover(150)
            println("PASS  Lumen missing semicolon tooltip on last visible character")
        } finally { doc.history(true) }
    } finally { w.closeTab(doc) }
}

suspend fun verifyTabDrag(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,dir:File,capture:suspend (String)->Unit) {
    val main=checkNotNull(w.doc)
    val file=dir.resolve("test.lm").apply { writeText("outln 1;") }
    w.open(file)
    val test=checkNotNull(w.doc)
    test.replace("// unsaved\n")
    val before=test.value
    delay(450)
    fun bounds(label:String)=checkNotNull(window.findControl(label)) { "Missing "+label }.boundsInWindow
    val area=bounds("editor-area")
    val left=area.center.copy(x=area.left+area.width*.22f)
    val right=area.center.copy(x=area.left+area.width*.81f)
    val top=area.center.copy(y=area.top+area.height*.18f)
    val bottom=area.center.copy(y=area.top+area.height*.82f)
    fun checkZone(point:androidx.compose.ui.geometry.Offset) {
        val zone=checkNotNull(window.findControl("tab-drop-zone"))
        check(zone.boundsInWindow.contains(point) && zone.children.isEmpty())
    }
    val tab="tab:"+main.name
    window.clickAt(bounds(tab).center,MouseEvent.BUTTON1,area.center)
    check(w.doc===test && w.extra==null) { "Invalid drop changed tabs" }
    window.clickAt(bounds(tab).center,MouseEvent.BUTTON1,right) {
        capture("drag")
        checkZone(right)
    }
    delay(400)
    check(w.doc===test && w.secondary===main && w.extra==Extra.Split && w.active===main)
    check(test.dirty && test.value==before && bounds(tab).center.x>area.center.x)
    capture("dropped")
    w.newFile()
    val third=checkNotNull(w.doc)
    delay(250)
    window.clickAt(bounds("tab:"+test.name).center,MouseEvent.BUTTON1,right) {
        checkZone(right)
    }
    check(w.doc===third && w.secondary===test && bounds(tab).center.x<area.center.x)
    check(test.value==before && test.dirty)
    window.clickAt(bounds(tab).center,MouseEvent.BUTTON1,right)
    check(w.doc===third && w.secondary===main)
    w.closeTab(third)
    delay(180)
    check(w.doc===test && w.secondary===main)
    window.clickAt(bounds(tab).center,MouseEvent.BUTTON1,left)
    check(w.extra==null && w.secondary==null && w.doc===main)
    window.clickControl("tab:"+test.name)
    check(w.doc===test && test.value==before)
    window.clickAt(bounds("tab:"+test.name).center,MouseEvent.BUTTON1,right)
    check(w.doc===main && w.secondary===test && test.value==before)
    window.clickControl("Unsplit editor")
    check(w.doc===main && w.extra==null && test in w.tabs)
    val other="tab:"+test.name
    window.clickAt(bounds(other).center,MouseEvent.BUTTON1,top) {
        checkZone(top)
        capture("drag-top")
    }
    delay(250)
    check(w.splitEdge==SplitEdge.Top && w.secondary===test && w.active===test)
    check(bounds(other).bottom<bounds(tab).top && bounds(tab).top>area.top+area.height*.4f)
    capture("stacked")
    window.clickAt(bounds(other).center,MouseEvent.BUTTON1,left)
    check(w.splitEdge==SplitEdge.Left && bounds(other).right<bounds(tab).left)
    window.clickAt(bounds(other).center,MouseEvent.BUTTON1,bottom) {
        checkZone(bottom)
    }
    check(w.splitEdge==SplitEdge.Bottom && bounds(other).top>area.top+area.height*.4f)
    check(w.active===test && test.value==before && test.dirty)
    window.clickAt(bounds(other).center,MouseEvent.BUTTON1,top)
    check(w.extra==null && w.doc===test && test.value==before)
    println("PASS  Split above, left and below, change orientation and merge")
    test.history(true)
    check(!test.dirty)
    w.closeTab(test)
    println("PASS  Tab drag, invalid drop, split preview, move back, click, unsaved edits and undo")
    check(w.tabs.single()===main)
    val settings="tab:Settings"
    val source=main.value
    w.settingsTab()
    val state=checkNotNull(w.settingsState)
    state.filter="Moss"
    delay(350)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,area.center)
    check(w.settingsInMain && w.extra==null)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,right) {
        checkZone(right)
    }
    delay(250)
    check(w.settingsInSide && w.doc===main && bounds(settings).left>bounds(tab).right)
    check(window.findControl("Moss & Honey")!=null && window.findControl("Save and close")!=null)
    capture("settings-right")
    window.clickControl(tab)
    check(!w.settings && w.settingsInSide)
    window.clickControl(settings)
    check(w.settings && w.settingsInSide)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,bottom)
    check(w.splitEdge==SplitEdge.Bottom && bounds(settings).top>bounds(tab).bottom)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,left) { checkZone(left) }
    check(w.splitEdge==SplitEdge.Left && bounds(settings).right<bounds(tab).left)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,top)
    check(w.splitEdge==SplitEdge.Top && bounds(settings).bottom<bounds(tab).top)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,bottom) { checkZone(bottom) }
    check(w.settingsInMain && w.extra==null && w.settingsState?.filter=="Moss")
    window.clickAt(bounds(tab).center,MouseEvent.BUTTON1,left)
    check(w.settingsInSide && w.splitEdge==SplitEdge.Right)
    window.clickControl("Save and close")
    check(!w.settingsOpen && w.extra==null && w.doc===main && main.value==source)
    println("PASS  Settings tab drag on all edges, merge, focus, filter and closing beside a single file")
}

suspend fun verifyCompletion(window:androidx.compose.ui.awt.ComposeWindow,d:Document,capture:suspend (String)->Unit) {
    val old=d.text
    val code="""
struct Stack { let size; }
fn start(value: i64) -> i64 : ret value;
fn status() -> str : ret "ok";
let stamp = 42;
let state = "ready";
let stage = 1;

outln state;
"""
    val pos=code.lastIndexOf("state;")+3
    d.replace(code,0,old.length)
    d.jump(pos)
    suspend fun press(key:Int,mods:Int=0) {
        val owner=checkNotNull(window.focusOwner)
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(owner,
            java.awt.event.KeyEvent(owner,java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),
                mods,key,java.awt.event.KeyEvent.CHAR_UNDEFINED))
        delay(100)
    }
    suspend fun request() {
        press(java.awt.event.KeyEvent.VK_SPACE,java.awt.event.InputEvent.CTRL_DOWN_MASK)
        withTimeout(6000) { while(d.proposals.isEmpty()) delay(60) }
        check(d.proposals.any { it.name=="static" }) { d.proposals }
        delay(220)
    }
    delay(240)
    request()
    capture("completion")
    press(java.awt.event.KeyEvent.VK_DOWN)
    check(d.chosen==1)
    press(java.awt.event.KeyEvent.VK_UP)
    check(d.chosen==0)
    val insert=d.proposals.first().insert
    press(java.awt.event.KeyEvent.VK_ENTER)
    check(d.text==code.replaceRange(pos-3,pos,insert))
    d.history(true)
    request()
    press(java.awt.event.KeyEvent.VK_TAB)
    check(d.text==code.replaceRange(pos-3,pos+2,insert))
    d.history(true)
    request()
    press(java.awt.event.KeyEvent.VK_ESCAPE)
    check(d.proposals.isEmpty() && d.text==code)
    request()
    window.clickControl("Next Tip")
    check(window.findControl("↑ and ↓ to select")!=null)
    window.clickControl("Completion options")
    window.clickControl("Details")
    check(window.findControl("i64")==null)
    window.clickControl("Details")
    check(window.findControl("i64")!=null)
    window.clickControl("Completion options")
    window.clickControl("stamp")
    check(d.proposals.isEmpty() && d.text==code.replaceRange(pos-3,pos,"stamp"))
    d.history(true)
    println("PASS  Completion mouse selection, Next Tip, and detail visibility")
    d.history(true)
    check(d.text==old)
    println("PASS  LSP completion popup, arrows, Enter, Tab and Escape")
    d.replace("fin",0,old.length)
    d.jump(3)
    delay(240)
    press(java.awt.event.KeyEvent.VK_SPACE,java.awt.event.InputEvent.CTRL_DOWN_MASK)
    withTimeout(6000) { while(window.findControl("final")==null) delay(60) }
    fun popupWidth()=checkNotNull(window.findControl("completion-popup")).boundsInWindow.width /
        window.graphicsConfiguration.defaultTransform.scaleX
    val compact=popupWidth()
    check(compact<=270 && window.findControl("Next Tip")!=null) { "Compact completion: $compact dp" }
    capture("completion-compact")
    d.proposals=listOf(Suggestion("findValue","i64",3,suffix="(key: str, fallback: i64)"))
    withTimeout(3000) { while(popupWidth()<=compact) delay(50) }
    check(popupWidth()<=541 && window.findControl("i64")!=null)
    press(java.awt.event.KeyEvent.VK_ESCAPE)
    d.history(true)
    check(d.text==old)
    println("PASS  Compact keyword completion and adaptive width for signatures")
    d.replace("#include ",0,old.length)
    suspend fun typePath(s:String) {
        for(c in s) {
            val owner=checkNotNull(window.focusOwner)
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(owner,
                java.awt.event.KeyEvent(owner,java.awt.event.KeyEvent.KEY_TYPED,System.currentTimeMillis(),
                    0,java.awt.event.KeyEvent.VK_UNDEFINED,c))
            delay(65)
        }
    }
    suspend fun waitFor(name:String,visible:Boolean=true) {
        check(withTimeoutOrNull(4000) {
            while(d.proposals.none { it.name==name } || visible && window.findControl(name)==null) delay(50)
            true
        }==true) { "Missing $name in ${d.text}, choices: ${d.proposals.map { it.name }}" }
    }
    delay(180)
    typePath("\"")
    waitFor("std/",visible=false) // May be below the first seven rows until filtered.
    typePath("st")
    waitFor("std/")
    check(d.proposals.first().name=="std/")
    capture("include")
    press(java.awt.event.KeyEvent.VK_ENTER)
    waitFor("Stream/")
    check(d.text=="#include \"std/")
    capture("include-std")
    window.clickControl("Stream/")
    waitFor("Output.lm")
    typePath("Out")
    waitFor("Output.lm")
    press(java.awt.event.KeyEvent.VK_TAB)
    check(d.text=="#include \"std/Stream/Output.lm\"" && d.proposals.isEmpty()) { d.text }
    d.replace(old,0,d.text.length)
    d.jump(0)
    println("PASS  Typed #include, folder traversal via Enter and mouse, file insertion via Tab")
}
