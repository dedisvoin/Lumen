package solar

import java.nio.file.Files
import java.io.File
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import kotlinx.coroutines.*
import kotlin.math.roundToInt

// Opt-in desktop test. The marks live in the native window backing and do not
// appear in a Compose layer capture.
suspend fun verifyTerminalResize(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace) {
    w.drawer=null
    w.prefs.size=20
    val robot=java.awt.Robot(window.graphicsConfiguration.device)
    val scale=window.graphicsConfiguration.defaultTransform.scaleY.toFloat()
    fun divider()=checkNotNull(window.findControl("Terminal")).boundsInWindow.center +
        androidx.compose.ui.geometry.Offset(200f,-(Ui.headerHeight.value+Ui.gap.value)*.5f*scale)

    fun checkPixels(view:java.awt.Component) {
        check(window.isActive) { "Keep the terminal test window visible and active" }
        val pos=view.locationOnScreen
        // CMD can start its prompt one line below the code-page change.
        val rect=java.awt.Rectangle(pos.x-4,pos.y-60,view.width+8,60+minOf(view.height,80))
        val image=robot.createMultiResolutionScreenCapture(rect).resolutionVariants.last() as java.awt.image.BufferedImage
        val gap=(divider().y-(rect.y-window.contentPane.locationOnScreen.y)*scale).roundToInt()
        // The tint can vary gradually across the divider. Stale glyphs have sharp edges.
        for(y in gap-1..gap+1) {
            for(x in 32 until image.width-36) {
                val a=image.getRGB(x,y) and 255
                val b=image.getRGB(x+4,y) and 255
                check(kotlin.math.abs(a-b)<20) { "Stale terminal pixels in divider at $x, $y" }
            }
        }
        fun white(x:Int,y:Int)=(image.getRGB(x,y) and 0xffffff)==0xffffff
        val top=(60*scale).roundToInt()
        val left=(4*scale).roundToInt()
        check((top+4 until image.height).any { y ->
            (left+4 until image.width/2).any { x -> (image.getRGB(x,y) and 255)>145 }
        }) { "Terminal prompt is not visible at $pos" }
        check((top-2..top+2).none { y -> (32 until image.width-32 step 16).all { x -> white(x,y) } }) {
            "White line above terminal at $pos"
        }
        check((left-2..left+2).none { x -> (top+3 until image.height).all { y -> white(x,y) } }) {
            "White line beside terminal at $pos"
        }
    }

    w.toggle(Bottom.Terminal)
    for(profile in ShellProfile.entries) {
        if(profile==ShellProfile.Cmd) {
            window.extendedState=java.awt.Frame.MAXIMIZED_BOTH
            delay(700)
            w.terminal.open(profile)
        }
        val session=checkNotNull(w.terminal.selected)
        withTimeout(15000) {
            while(session.widget?.terminalTextBuffer?.getScreenLines()?.contains(w.dir.name)!=true) {
                check(session.error==null) { session.error.orEmpty() }
                delay(50)
            }
        }
        val view=checkNotNull(session.widget)
        delay(300)
        checkPixels(view)
        for(dy in listOf(-85f,124f,-87f,33f)) {
            val start=divider()
            val old=view.height
            // Check the actual desktop during the gesture, including the first
            // exposed strip and mouse-up. A settled Swing frame can hide a flash.
            val pos=view.locationOnScreen
            val strip=java.awt.Rectangle(pos.x+view.width/2,pos.y-110,100,110+minOf(view.height,140))
            coroutineScope {
                var count=0
                val recording=launch(Dispatchers.IO) {
                    while(isActive) {
                        val image=robot.createMultiResolutionScreenCapture(strip).resolutionVariants.last() as java.awt.image.BufferedImage
                        val whiteRow=(0 until image.height).firstOrNull { y ->
                            (8 until image.width-8 step 8).all { x ->
                                val pixel=image.getRGB(x,y)
                                (pixel and 255)>235 && (pixel shr 8 and 255)>235 && (pixel shr 16 and 255)>235
                            }
                        }
                        check(whiteRow==null) { "$profile white flash during resize, row=$whiteRow frame=$count" }
                        count++
                        delay(4)
                    }
                }
                try {
                    window.clickAt(start,MouseEvent.BUTTON1,start+androidx.compose.ui.geometry.Offset(0f,dy*scale)) {
                        check(view.isShowing && old!=view.height) { "Terminal did not resize live at $start" }
                        checkPixels(view)
                    }
                } finally { recording.cancelAndJoin() }
                check(count>0) { "No frames captured for $profile" }
            }
            check(old!=view.height && session.running) { "Terminal did not resize at $start" }
            checkPixels(view)
        }
        println("PASS  "+profile.label+" terminal resize at "+scale+"x without stale text or white edges")
    }
}

suspend fun verifyTerminal(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace) {
    val tabs=w.terminal
    w.dir=w.data
    fun TerminalSession.screen()=widget?.terminalTextBuffer?.getScreenLines().orEmpty()
    suspend fun TerminalSession.expect(reason:String,condition:()->Boolean) {
        val ok=withTimeoutOrNull(15000) {
            while(!condition()) { check(error==null) { error.orEmpty() };delay(50) }
            true
        }
        check(ok==true) { "$reason failed for $title current=${w.panes.current.selected?.name} target=${tabs.focusTarget?.name}, exit=$exitCode, focus="+window.focusOwner?.javaClass?.name+"\n"+screen() }
    }
    suspend fun TerminalSession.focused()=expect("terminal focus") { widget?.terminalPanel?.hasFocus()==true }
    fun TerminalSession.key(code:Int,c:Char=KeyEvent.CHAR_UNDEFINED,modifiers:Int=0) {
        val panel=checkNotNull(widget).terminalPanel
        check(panel.hasFocus())
        for(id in listOf(KeyEvent.KEY_PRESSED,KeyEvent.KEY_TYPED,KeyEvent.KEY_RELEASED)) {
            if(c==KeyEvent.CHAR_UNDEFINED && id==KeyEvent.KEY_TYPED) continue
            val key=if(id==KeyEvent.KEY_TYPED) KeyEvent.VK_UNDEFINED else code
            val event=KeyEvent(panel,id,System.currentTimeMillis(),modifiers,key,c)
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().dispatchEvent(event)
        }
    }
    fun TerminalSession.type(s:String) {
        for(c in s) key(KeyEvent.getExtendedKeyCodeForChar(c.code),c)
    }
    fun TerminalSession.process()=(widget!!.ttyConnector as com.jediterm.terminal.ProcessTtyConnector).process as com.pty4j.PtyProcess

    w.toggle(Bottom.Terminal)
    val ps=checkNotNull(tabs.selected)
    ps.focused()
    ps.expect("project prompt") { w.dir.name in ps.screen() }
    ps.type("echo (20+22)\n")
    ps.expect("PowerShell keyboard input") { ps.screen().lines().any { it.trim()=="42" } }
    println("PASS  PowerShell in the project directory and direct keyboard input")
    ps.type("echo ('привет'.ToUpper())\n")
    ps.expect("Cyrillic I/O") { "ПРИВЕТ" in ps.screen() }
    ps.type("[Console]::WriteLine(([char]27).ToString()+'[31mSolarRed'+[char]27+'[0m')\n")
    ps.expect("ANSI text") { ps.screen().lines().any { it.trim()=="SolarRed" } }
    val redRow=ps.screen().lines().indexOfFirst { it.trim()=="SolarRed" }
    check(ps.widget!!.terminalTextBuffer.getLine(redRow).getStyleAt(0)?.foreground!=null)
    ps.type("Start-Sleep 30\n")
    delay(400)
    ps.key(KeyEvent.VK_C,'\u0003',KeyEvent.CTRL_DOWN_MASK)
    delay(200)
    ps.type("echo (610+7)\n")
    ps.expect("Ctrl+C") { ps.screen().lines().any { it.trim()=="617" } }
    val width=ps.process().winSize.columns
    w.drawer=null
    ps.expect("resize") { ps.process().winSize.columns>width }
    ps.focused()
    println("PASS  Cyrillic, ANSI colors, Ctrl+C and live ConPTY resize")
    window.clickControl("Choose shell")
    delay(250)
    window.clickControl("CMD")
    ps.expect("CMD tab") { tabs.selected!==ps }
    val cmd=checkNotNull(tabs.selected)
    cmd.focused()
    cmd.expect("CMD prompt") { w.dir.name in cmd.screen() }
    cmd.type("set /a 6*9\n")
    cmd.expect("CMD keyboard input") { cmd.screen().lines().any { it.trim()=="54" } }
    cmd.key(KeyEvent.VK_UP)
    cmd.type("\n")
    cmd.expect("command history") { cmd.screen().lines().count { "set /a 6*9" in it }>=2 }
    w.prefs.colors=w.prefs.themes.first { it.name=="Moss & Honey" }
    w.prefs.size=16
    delay(350)
    window.clickControl("Find in console  Ctrl+F")
    cmd.expect("search field") { window.focusOwner is javax.swing.JTextField }
    val owner=checkNotNull(window.focusOwner)
    java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().dispatchEvent(
        KeyEvent(owner,KeyEvent.KEY_PRESSED,System.currentTimeMillis(),0,KeyEvent.VK_ESCAPE,'\u001b'))
    cmd.focused()
    cmd.key(KeyEvent.VK_BACK_QUOTE,modifiers=KeyEvent.CTRL_DOWN_MASK)
    delay(250)
    check(!cmd.widget!!.isShowing && cmd.running && ps.running)
    w.toggle(Bottom.Terminal)
    cmd.focused()
    check("54" in cmd.screen())
    cmd.type("exit 7\n")
    cmd.expect("CMD exit") { cmd.exitCode==7 }
    window.clickControl("Restart shell")
    cmd.expect("restart shell") { tabs.selected!==cmd }
    val fresh=checkNotNull(tabs.selected)
    fresh.focused()
    fresh.expect("new shell prompt") { w.dir.name in fresh.screen() }
    val newProcess=fresh.process()
    fresh.key(KeyEvent.VK_W,modifiers=KeyEvent.CTRL_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK)
    ps.focused()
    ps.expect("close shell") { !newProcess.isAlive && tabs.items.size==1 }
    check("617" in ps.screen())
    println("PASS  CMD, history, console search, independent sessions, theme switch, hide, restore, restart and close")

    w.newFile()
    val doc=checkNotNull(w.doc)
    val psProcess=ps.process()
    tabs.open(ShellProfile.Cmd)
    val second=checkNotNull(tabs.selected)
    second.focused()
    second.expect("second prompt") { w.dir.name in second.screen() }
    val cmdProcess=second.process()
    second.type("set SOLAR_DOCK=9281\n")
    fun bounds(label:String)=checkNotNull(window.findControl(label)) { "Missing "+label }.boundsInWindow
    fun point(x:Float,y:Float)=bounds("editor-area").let {
        androidx.compose.ui.geometry.Offset(it.left+it.width*x,it.top+it.height*y)
    }
    suspend fun move(tab:TerminalSession,to:androidx.compose.ui.geometry.Offset,source:String="tab:"+tab.name) {
        val from=bounds(source).center
        window.clickAt(from,MouseEvent.BUTTON1,to) {
            val zone=window.findControl("tab-drop-zone")?.boundsInWindow
            check(zone?.contains(to)==true) { "Wrong drop zone $zone for $source from $from to $to, current=${w.panes.current.selected?.name} dock=${tabs.selected?.name}" }
        }
        delay(180)
        check(tab.running && tab.widget?.isShowing==true) { "Session lost: ${tab.name}" }
        tab.focused()
    }
    move(second,point(.94f,.5f))
    check(tabs.selected===ps && ps.widget!!.isShowing && w.panes.current.selected===second)
    move(ps,point(.78f,.94f))
    check(tabs.selected==null && w.bottom==null && w.panes.owner(ps)!==w.panes.owner(second))
    check(doc===w.panes.owner(doc)?.selected && second.widget!!.isShowing)
    move(second,point(.78f,.8f))
    check(w.panes.owner(ps)===w.panes.owner(second) && !ps.widget!!.isShowing)
    second.type("echo %SOLAR_DOCK%\n")
    second.expect("state after docking") { second.screen().lines().any { it.trim()=="9281" } }
    move(second,bounds("Terminal  Ctrl+backtick").center)
    check(tabs.selected===second && w.bottom==Bottom.Terminal && ps.widget!!.isShowing)
    move(ps,bounds("Terminal").center)
    check(tabs.selected===ps && w.panes.root is TabGroup && w.doc===doc)
    check(ps.process()===psProcess && second.process()===cmdProcess)
    move(ps,point(.5f,.5f),"terminal-title")
    check(w.panes.owner(ps)===w.panes.owner(doc))
    window.clickControl("tab:"+doc.name)
    check(w.doc===doc && ps.running && !ps.widget!!.isShowing)
    window.clickControl("tab:"+ps.title)
    ps.focused()
    check(ps.process()===psProcess)
    window.clickControl("Editor actions")
    delay(250)
    window.clickControl("New terminal")
    val extra=w.panes.current.selected as TerminalSession
    check(extra!==ps && tabs.selected===second)
    extra.focused()
    val extraProcess=extra.process()
    extra.key(KeyEvent.VK_W,modifiers=KeyEvent.CTRL_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK)
    ps.focused()
    ps.expect("close editor terminal") { !extraProcess.isAlive && extra !in tabs.items }
    window.clickControl("Move to Terminal panel")
    ps.focused()
    check(tabs.selected===ps && w.doc===doc)
    suspend fun menuCommand(tab:TerminalSession,name:String) {
        window.clickAt(bounds("tab:"+tab.name).center,MouseEvent.BUTTON3)
        delay(220)
        window.clickControl(name)
        delay(180)
        tab.focused()
    }
    menuCommand(ps,"Open as Editor Tab")
    check(w.panes.owner(ps)===w.panes.owner(doc) && tabs.selected===second)
    menuCommand(ps,"Return to Tool Window")
    check(tabs.selected===ps && w.doc===doc)
    ps.key(KeyEvent.VK_ENTER,modifiers=KeyEvent.ALT_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK)
    ps.expect("open terminal in editor") { w.panes.current.selected===ps && tabs.selected===second }
    delay(240)
    ps.focused()
    window.clickControl("Move to Terminal panel")
    ps.focused()
    check(tabs.selected===ps && ps.process()===psProcess)
    tabs.close(second)
    ps.type("echo (678+2)\n")
    ps.expect("input after moving") { ps.screen().lines().any { it.trim()=="680" } && !cmdProcess.isAlive }
    println("PASS  Live terminal tabs split, merge and return to dock with focus, process and shell state intact")

    val file=w.data.resolve("interactive.lm").apply { writeText("let answer = input(\"Value? \"); outln \"Got \" + answer;") }
    w.open(file)
    delay(350)
    w.run()
    val run=checkNotNull(w.output.session)
    run.focused()
    run.expect("Lumen input prompt") { "Value?" in run.screen() }
    run.type("123\n")
    run.expect("Lumen result") { "Got 123" in run.screen() && run.exitCode==0 }
    check(!w.output.running && ps.running)
    println("PASS  Interactive Lumen program under F5")
    w.run()
    val waiting=checkNotNull(w.output.session)
    waiting.focused()
    waiting.expect("second prompt") { "Value?" in waiting.screen() }
    val children=ProcessHandle.of(waiting.process().pid()).get().descendants().use { it.toList() }
    check(children.isNotEmpty())
    waiting.key(KeyEvent.VK_F5,modifiers=KeyEvent.SHIFT_DOWN_MASK)
    waiting.expect("Shift+F5 stops the running program") { children.none { it.isAlive } && !w.output.running }
    println("PASS  Shift+F5 terminates the program and compiler")
    w.toggle(Bottom.Terminal)
    ps.focused()
    val process=ps.process()
    tabs.close(ps)
    withTimeout(5000) { while(process.isAlive) delay(50) }
    check(tabs.items.isEmpty() && w.bottom==null)
    println("PASS  Closing the last tab terminates its shell")
}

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
    check(view.lenses==mapOf(0 to listOf(error,warning)))
    val pair=render("a\nb\n",Analysis(issues=listOf(missing,missing.copy(row=1))))
    check(pair.lenses.keys==setOf(0,2))
    check(view.issueAt(0)==error && view.issueAt(2)==null && view.issueAt(5)==error)
    check(render("",Analysis(issues=listOf(error))).underlines.single().start==0)
    println("PASS  Diagnostic underlines preserve syntax colors and handle EOF, line breaks and hints")

    val sample="sum(10, 20);\nlet x: auto = 1;"
    val doc=Document(null,"sample.lm",sample)
    val params=listOf(Insert(4," a: ",true),Insert(8," b: ",true),Insert(sample.indexOf(" =")," i64 "))
    doc.analysis=Analysis(lexical(sample),listOf(missing.copy(row=1)),params)
    doc.replace("",5,6)
    check(doc.analysis.marks==lexical(doc.text))
    check(doc.analysis.hints[0]==params[0] && doc.analysis.hints[1].at==7)
    doc.replace("42",4,5)
    check(doc.analysis.hints==params && doc.analysis.marks==lexical(doc.text))
    doc.replace("\n  ",4,4)
    check(doc.analysis.hints.first().at==7 && doc.analysis.issues.single().row==2)
    doc.replace("",7,9)
    check(doc.analysis.hints.size==2 && doc.analysis.hints[0].text==" b: ")
    val auto=doc.text.indexOf("auto")
    doc.replace("str",auto,auto+4)
    check(doc.analysis.hints.single().text==" b: ")

    val cpp="auto sit = structs->find(String(es.name));"
    val labels=listOf(Insert(cpp.indexOf(" =")," : const_iterator "),
        Insert(cpp.indexOf("String")," Keyval: ",true),Insert(cpp.indexOf("es.name")," utf8: ",true))
    val info=Analysis(marks=lexical(cpp),hints=labels)
    for((viewport,ordered) in listOf(false to false,true to false,true to true)) {
        val display=Display(cpp,jetBrainsDark,starts(cpp),info,true,emptyMap(),emptySet(),
            viewportColors=viewport,orderedMarks=ordered)
        val row=display.section(0,display.annotated.length)
        val backgrounds=row.spanStyles.filter { it.item.background==jetBrainsDark.inlineHint }
        check(backgrounds.map { it.start until it.end }==display.inlineSpans)
        check(backgrounds.map { row.text.substring(it.start,it.end) }==labels.map { it.text })
        check(row.spanStyles.all { it.item.fontSize==androidx.compose.ui.unit.TextUnit.Unspecified })
        val middle=display.inlineSpans[1]
        val part=display.section(middle.first+1,middle.last)
        val bg=part.spanStyles.single { it.item.background==jetBrainsDark.inlineHint }
        check(bg.start==0 && bg.end==part.length)
    }
    println("PASS  Inline backgrounds cover exactly the type and both parameter hints")

    // Count token reads rather than timing the test on a particular GPU.
    val big="let x = 1;\n".repeat(10000)
    var reads=0
    val counting=object:AbstractList<Mark>() {
        override val size=10000
        override fun get(index:Int):Mark {
            reads++
            return Mark(index*11,index*11+3,"keyword")
        }
    }
    val screen=Display(big,jetBrainsDark,starts(big),Analysis(counting),true,emptyMap(),emptySet(),
        viewportColors=true,orderedMarks=true)
    val painted=screen.section(99000,99110)
    check(painted.spanStyles.size==10 && reads<40) { "Read $reads marks" }
    check(screen.section(99000,99110)===painted)
    println("PASS  Local edits retain parameter hints and painting reads only visible tokens")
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
    check(hoverTip(marked)==HoverTip("```cpp\nint x;\n```\n\n**info**",HoverKind.Markdown))
    println("PASS  LSP plaintext and legacy Markdown hover formats")
    val root=Files.createTempDirectory("solar-check-").toFile()
    val app=Workspace(root,root,this)
    try {
        verifyEditing(root.resolve("editing"))
        verifyPreferences(root.resolve("options"))
        check(Options(root,defaults=true).colors===jetBrainsDark && Options(root,defaults=true).font=="JetBrains Mono")
        check(app.prefs.themes.zipWithNext().all { (a,b) ->
            if(a.dark==b.dark) a.name.compareTo(b.name,ignoreCase=true)<=0 else a.dark
        }) { "Expected dark schemes first and alphabetical order within each group" }
        for(p in app.prefs.themes) {
            check(p.toolWindow!=p.bg && p.tab!=p.inactiveTab && p.focusBorder!=p.tab) { p.name }
            for(surface in listOf(p.bg,p.toolWindow,p.panel,p.tab,p.inactiveTab)) {
                val fill=surface.luminance()+.05f
                for(color in listOf(p.fg,p.muted,p.accent)) {
                    val ink=color.luminance()+.05f
                    check(maxOf(ink,fill)/minOf(ink,fill)>=4.5f) { "Low text contrast in "+p.name+" on "+surface }
                }
            }
            for((hover,color) in listOf(p.warningHover to p.warn,p.errorHover to p.red)) {
                check(hover.border==color) { p.name }
                check(hover.background==color.copy(if(p.dark) .42f else .17f).compositeOver(p.panel)) { p.name }
                val fgLight=hover.text.luminance()+.05f
                val bgLight=hover.background.luminance()+.05f
                check(maxOf(fgLight,bgLight)/minOf(fgLight,bgLight)>=4.5f) { p.name }
            }
            check(setOf(p.style("comment"),p.style("comment_doc"),p.style("comment_warning")).size==3) { p.name }
        }
        println("PASS  Warning and error hover colors and contrast in ${app.prefs.themes.size} themes")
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
        val before=d.analysis
        val header="// test 🙂\n"
        d.replace(header,0,0)
        val shifted=before.hints.map { it.copy(at=it.at+header.length) }
        check(d.analysis.hints==shifted)
        val oldMacro=before.marks.first { it.kind=="macro_function" }
        check(d.analysis.marks.any { it.from==oldMacro.from+header.length && it.kind==oldMacro.kind })
        app.service(d).analyze(d,root)
        check(d.analysis.hints==shifted)
        d.history(true)
        check(d.analysis.hints==before.hints)
        app.service(d).analyze(d,root)
        check(d.analysis.marks==before.marks && d.analysis.hints==before.hints)
        val oldTokens=intArrayOf(0,0,3,0,0,0,4,1,7,0)
        val edit=com.google.gson.JsonParser.parseString("""{"edits":[{"start":6,"deleteCount":1,"data":[7]}]}""").asJsonObject
        check(tokenData(oldTokens,edit)!!.contentEquals(intArrayOf(0,0,3,0,0,0,7,1,7,0)))
        check(tokenData(null,edit)==null)
        println("PASS  Live Lumen highlights and inlays survive edits, UTF-16 shifts and undo")
        val folds=braces(code,d.offsets)
        val display=Display(code,app.prefs.colors,d.offsets,d.analysis,true,folds,emptySet())
        val visual=display.annotated.text
        val windowed=Display(code,app.prefs.colors,d.offsets,d.analysis,true,folds,emptySet(),
            viewportColors=true,orderedMarks=true)
        check(windowed.section(0,visual.length)==display.annotated)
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
        val docs=completionItems(com.google.gson.JsonParser.parseString("""
            [{"label":"one","documentation":{"kind":"markdown","value":"**one**"}},
             {"label":"two","documentation":"*plain*"},{"label":"three","data":{"id":17}}]
        """).asJsonArray,"",resolve=true)
        check(docs[0].documentation==HoverTip("**one**",HoverKind.Markdown) && docs[0].resolveItem==null)
        check(docs[1].documentation==HoverTip("*plain*") && docs[2].resolveItem?.obj("data")?.num("id")==17)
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
        val dep=root.resolve("run-dependency.lm").apply { writeText("let answer = 1;") }
        app.open(dep)
        val dependency=checkNotNull(app.doc)
        dependency.replace("42",dependency.text.indexOf('1'),dependency.text.indexOf('1')+1)
        val run=root.resolve("run.lm").apply { writeText("outln 0;") }
        app.open(run)
        run.writeText("#include \"run-dependency.lm\"\noutln answer;")
        app.run()
        withTimeout(60000) { while(app.output.running) delay(50) }
        check(app.doc?.text==run.readText() && !dependency.dirty && d.dirty)
        check("42" in app.output.text && "exit code 0" in app.output.text) { app.output.text }
        app.closeTab(dependency)
        println("PASS  C++ source map and compile/run")
        val plan=steps(Task("Echo","echo @AT_FILE\nSLEEP: 0.02\nOPEN: run.lm"),f,root)
        var opened:File?=null
        app.output.sequence(plan,root) {opened=it}
        withTimeout(8000) {while(app.output.running) delay(50)}
        check(f.name in app.output.text && opened==run) { app.output.text }
        val runDoc=checkNotNull(app.doc)
        app.split()
        val left=checkNotNull(app.panes.owner(d))
        val right=checkNotNull(app.panes.owner(runDoc))
        check(left!==right && app.active===runDoc)
        app.show(d)
        check(app.active===d && app.panes.current===left)
        app.settingsTab()
        app.dropTab(SettingsTab,left,SplitEdge.Bottom)
        val tree=app.panes.root as PaneSplit
        check(!tree.stacked && (tree.first as PaneSplit).stacked && tree.second===right)
        app.dropTab(d,right,SplitEdge.Right)
        check(tree.first===app.panes.owner(SettingsTab) && (tree.second as PaneSplit).first===right)
        app.settingsTab()
        app.closeActive()
        check(!app.settingsOpen && app.panes.root===tree.second && app.doc===runDoc && d in app.tabs)
        app.unsplit(checkNotNull(app.panes.owner(d)))
        check(app.panes.root===right && right.items.toSet()==setOf(runDoc,d))
        app.split(right,SplitEdge.Left)
        app.preview(Extra.Snap)
        check(app.extra==Extra.Snap)
        app.closeSide()
        check(app.panes.root is PaneSplit)
        app.unsplit(app.panes.current)
        app.show(runDoc)
        println("PASS  Nested split, move file, close Settings and preserve sibling subtree")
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

suspend fun verifyProjectMenu(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,dir:File,capture:suspend (String)->Unit) {
    val root=dir.resolve("tree project").apply { mkdirs() }
    val folder=root.resolve("lib").apply { mkdirs() }
    val file=root.resolve("example.lm").apply { writeText("outln 1;") }
    val previous=w.dir
    w.drawer=Drawer.Files
    w.dir=root
    val current=w.doc
    suspend fun rightClick(tag:String) {
        withTimeout(5000) { while(window.findControl(tag)==null) delay(50) }
        delay(150)
        val rect=checkNotNull(window.findControl(tag)).boundsInWindow
        window.clickAt(androidx.compose.ui.geometry.Offset(rect.right-10f,rect.center.y),MouseEvent.BUTTON3)
        check(window.findControl("Show in Explorer")!=null) { "Missing project menu on "+tag }
    }
    suspend fun press(code:Int) {
        val owner=checkNotNull(window.focusOwner)
        for(id in listOf(KeyEvent.KEY_PRESSED,KeyEvent.KEY_RELEASED))
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(owner,
                KeyEvent(owner,id,System.currentTimeMillis(),0,code,KeyEvent.CHAR_UNDEFINED))
        delay(200)
    }
    suspend fun beginRename(tag:String,end:Int) {
        val row=checkNotNull(window.findControl(tag)).boundsInWindow
        window.clickControl("Rename…")
        delay(180)
        check(window.findControl("project-submit")==null && w.editingProjectName) { "Expected focused inline rename" }
        val field=checkNotNull(window.findControl("project-rename"))
        check(field.boundsInWindow.center in row)
        check(field.config[SemanticsProperties.TextSelectionRange]==androidx.compose.ui.text.TextRange(0,end))
    }
    suspend fun rename(name:String) {
        val field=checkNotNull(window.findControl("project-rename"))
        check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(name)))
        delay(90)
        press(KeyEvent.VK_ENTER)
    }
    suspend fun submit(name:String) {
        val field=checkNotNull(window.findControl("project-name"))
        check(field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(name)))
        delay(100)
        window.clickControl("project-submit")
        delay(220)
    }
    try {
        rightClick("project-file:"+file.path)
        check(w.doc===current && window.findControl("Open in Right Split")!=null) { "Expected file menu without opening the file" }
        beginRename("project-file:"+file.path,7)
        capture("project-rename")
        val owner=checkNotNull(window.focusOwner)
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(owner,
            KeyEvent(owner,KeyEvent.KEY_TYPED,System.currentTimeMillis(),0,KeyEvent.VK_UNDEFINED,'x'))
        delay(120)
        val edited=checkNotNull(window.findControl("project-rename"))
        check(edited.config[SemanticsProperties.EditableText].text=="x.lm")
        window.clickAt(edited.boundsInWindow.center,MouseEvent.BUTTON1)
        check(w.doc===current && w.editingProjectName)
        press(KeyEvent.VK_ESCAPE)
        check(file.exists() && !w.editingProjectName && window.findControl("project-rename")==null)
        rightClick("project-file:"+file.path)
        beginRename("project-file:"+file.path,7)
        rename(folder.name)
        check(file.exists() && w.editingProjectName)
        rename("renamed file.lm")
        val renamed=root.resolve("renamed file.lm")
        check(renamed.readText()=="outln 1;" && !file.exists())
        rightClick("project-file:"+renamed.path)
        window.clickControl("Delete…")
        check(window.findControl("Move to Recycle Bin")!=null)
        window.clickControl("project-cancel")
        check(renamed.isFile)
        rightClick("project-folder:"+folder.path)
        check(window.findControl("Expand")!=null)
        window.clickControl("New File…")
        submit("nested.lm")
        val nested=folder.resolve("nested.lm")
        check(nested.isFile && w.doc?.path==nested.canonicalFile)
        rightClick("project-file:"+nested.path)
        window.clickControl("Open")
        val opened=checkNotNull(w.doc)
        rightClick("project-folder:"+folder.path)
        beginRename("project-folder:"+folder.path,folder.name.length)
        press(KeyEvent.VK_LEFT)
        check(window.findControl("project-file:"+nested.path)!=null) { "Caret movement collapsed the folder" }
        rename("src.v2")
        val moved=root.resolve("src.v2/nested.lm")
        check(opened.path==moved.canonicalFile && moved.exists())
        withTimeout(4000) { while(window.findControl("project-file:"+moved.path)==null) delay(50) }
        w.closeTab(opened)
        rightClick("project-root")
        check(window.findControl("Delete…")==null && window.findControl("Rename…")==null)
        window.clickControl("New Folder…")
        submit("more")
        check(root.resolve("more").isDirectory)
        println("PASS  Project menus, inline rename for files and folders, collision, Escape, creation and cancelled deletion")
    } finally { w.dir=previous }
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

            fun layout():androidx.compose.ui.text.TextLayoutResult {
                val field=checkNotNull(window.findControl(doc.text))
                val results=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                check(field.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
                return results.first()
            }
            val scroll=doc.view.y
            val before=layout()
            val line=before.getLineForOffset(doc.offsets[49]) + if(wrapped) 1 else 0
            val lineTop=before.getLineTop(line)
            val pitch=before.getLineBottom(line)-lineTop
            scroll.scrollTo((lineTop+pitch*.35f).roundToInt())
            delay(100)
            val startY=scroll.value
            val anchor=before.getLineStart(line)
            fun checkTop(target:Int) {
                val result=layout()
                val expected=result.getLineForOffset(anchor)
                val actual=result.getLineForVerticalPosition(scroll.value.toFloat())
                check(actual==expected) { "Zoom to $target sp (wrap=$wrapped) shifted top from $expected to $actual at y=${scroll.value}" }
                val top=result.getLineTop(actual)
                val fraction=(scroll.value-top)/(result.getLineBottom(actual)-top)
                check(kotlin.math.abs(fraction-.35f)<.06f) { "Top line moved within the viewport: $fraction" }
            }
            // Compare against the unrounded 25 sp base pitch. Scaling a measured
            // pixel height would amplify rounding at fractional display scales.
            val normal=25.0*window.graphicsConfiguration.defaultTransform.scaleY
            for(target in listOf(9,24,15)) {
                opts.zoomBy(target-opts.size)
                delay(if(wrapped) 400 else 180)
                checkTop(target)
                val result=layout()
                val actual=result.getLineTop(3)-result.getLineTop(2)
                check(kotlin.math.abs(actual-normal*target/15f)<=1.5f) {
                    "Unexpected line pitch at $target sp (wrap=$wrapped): $actual, base $normal"
                }
            }
            check(kotlin.math.abs(scroll.value-startY)<=1) { "Zoom round trip drifted from $startY to ${scroll.value}" }
            scroll.scrollTo(scroll.maxValue)
            delay(100)
            val bottom=layout()
            val offset=bottom.getLineStart(bottom.getLineForVerticalPosition(scroll.value.toFloat()))
            opts.zoomBy(-6)
            delay(400)
            val smaller=layout()
            check(smaller.getLineForVerticalPosition(scroll.value.toFloat())==smaller.getLineForOffset(offset)) {
                "Zooming out near EOF lost the top line (wrap=$wrapped)"
            }
            opts.zoomBy(6)
            delay(400)
        }
        println("PASS  Stable top line, partial row, EOF and proportional spacing with and without wrapping")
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
    suspend fun hover(label:String) {
        val center=checkNotNull(window.findControl(label)).boundsInWindow.center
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
    val density=window.graphicsConfiguration.defaultTransform.scaleY.toFloat()
    for(label in listOf("Main menu","Run  F5","Run actions","Go to file  Ctrl+P","Settings  Ctrl+,")) {
        val button=checkNotNull(window.findControl(label)) { label }
        val bounds=button.boundsInWindow
        check(button.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) &&
            minOf(bounds.width,bounds.height)>=32*density-1 && kotlin.math.abs(bounds.center.y-22*density)<=1f) {
            "Expected a centered toolbar button with a 32 dp click target for $label, got $bounds"
        }
    }
    hover("Run  F5")
    capture("toolbar-run-hover")
    hover("run-selector")
    capture("run-selector-hover")
    hover("Settings  Ctrl+,")
    capture("settings-hover")
    hover("CodeSnap")
    capture("right-rail-hover")
    hover("Main menu")
    capture("main-menu-hover")
    hover("project-selector")
    capture("project-selector-hover")
    hover("Structure  Ctrl+Q")
    capture("structure-hover")
    hover("Project  Ctrl+B")
    capture("project-hover")
    w.prefs.colors=w.prefs.themes.first { it.name=="Lumen Daylight" }
    delay(350)
    capture("daylight-project-hover")
    hover("Run actions")
    capture("daylight-run-actions-hover")
    hover("CodeSnap")
    capture("daylight-right-rail-hover")
    hover("Project actions")
    capture("daylight-project-actions-hover")
    hover("New file  Ctrl+N")
    capture("daylight-editor-new-hover")
    hover("Close")
    capture("daylight")
    w.settingsTab()
    delay(350)
    capture("daylight-settings")
    window.clickControl("nav:Themes")
    delay(350)
    w.settingsState?.filter="Moss"
    delay(250)
    window.clickControl("Moss & Honey")
    delay(350)
    check(w.settings && w.prefs.colors.name=="Moss & Honey")
    capture("moss-settings")
    window.clickControl("Close")
    delay(350)
    check(!w.settingsOpen && w.doc===doc)
    hover("Project  Ctrl+B")
    capture("moss-project-hover")
    hover("Run actions")
    capture("moss-run-actions-hover")
    hover("Settings  Ctrl+,")
    capture("moss-settings-hover")
    hover("CodeSnap")
    capture("moss-right-rail-hover")
    hover("New file")
    capture("moss-project-new-hover")
    hover("Editor actions")
    capture("moss-editor-actions-hover")
    hover("Close")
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
        val start=androidx.compose.ui.geometry.Offset(initial.left-Ui.gap.value*.5f*scale,initial.center.y)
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
    w.prefs.hints=true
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
        check(result.layoutInput.text.spanStyles.isEmpty())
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
        d.analysis=if(pass==0) savedAnalysis.copy(hints=savedAnalysis.hints+Insert(d.offsets[1],"hint: ")) else savedAnalysis
        delay(500)
        check(bottomArrow()!=null) { "Lost line "+(bottomRow+1)+" after inlay update" }
    }
    // Explicit navigation to the unchanged caret position must still work.
    d.jump(0)
    withTimeout(3000) { while(window.findControl("2")==null || bottomArrow()!=null) delay(50) }
    println("PASS  Folding at EOF with an off-screen caret, delayed inlays and explicit navigation")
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
        w.prefs.wheelZoom=false
        wheel(preview.center.x,-1)
        check(w.prefs.size==original && numberHeight()==height)
        w.prefs.wheelZoom=true
        w.prefs.zoomAll=false
        delay(150)
        repeat(3) {wheel(preview.center.x,-1)}
        check(w.prefs.size==original && numberHeight()>height)
        w.prefs.zoomAll=true
        delay(150)
        check(numberHeight()==height)
        wheel(preview.center.x,-1)
        check(w.prefs.size==original+1) { "Ctrl+wheel in C++ preview: "+w.prefs.size }
        wheel((area.left+preview.left)/2,1)
        check(w.prefs.size==original) { "Ctrl+wheel in editor: "+w.prefs.size }
        w.prefs.size=16
        delay(180)
        val full=numberHeight()
        w.prefs.zoomBy(-8)
        delay(180)
        check(kotlin.math.abs(numberHeight()-full/2f)<=1.5f) { "C++ preview spacing did not scale with zoom" }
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
                (field.top/scale.scaleY+2.5*w.prefs.codeLineHeight(w.prefs.size)).toInt())
            val target=checkNotNull(javax.swing.SwingUtilities.getDeepestComponentAt(window.contentPane,point.x,point.y))
            val at=javax.swing.SwingUtilities.convertPoint(window.contentPane,point,target)
            java.awt.EventQueue.invokeLater {
                target.dispatchEvent(MouseEvent(target,MouseEvent.MOUSE_MOVED,System.currentTimeMillis(),0,at.x,at.y,0,false))
            }
            delay(650)
        }
        fun captureDocs(name:String,tag:String="hover-docs") {
            if(System.getenv("SOLAR_CAPTURE_DOCS")!="1" || !window.isActive) return
            val origin=window.contentPane.locationOnScreen
            val bounds=checkNotNull(window.findControl(tag)).boundsInWindow
            val rect=java.awt.Rectangle(origin.x+(bounds.left/scale.scaleX).toInt(),
                origin.y+(bounds.top/scale.scaleY).toInt(),(bounds.width/scale.scaleX).toInt(),(bounds.height/scale.scaleY).toInt())
            val shot=java.awt.Robot(window.graphicsConfiguration.device).createMultiResolutionScreenCapture(rect)
            javax.imageio.ImageIO.write(shot.resolutionVariants.last() as java.awt.image.BufferedImage,
                "png",home.resolve("build_input/jewel-hover-$name.png"))
        }
        hover(6)
        check(doc.tip==HoverTip(error.message,HoverKind.Error) && window.findControl(error.message)!=null) { "Error hover: "+doc.tip }
        hover(150)
        check(doc.tip==null) { "Error tooltip leaked into empty space" }
        doc.edit(TextFieldValue("final let a = 10;\n\n#warning \"This is Warning\""))
        try {
            withTimeout(6000) { while(doc.analysis.issues.none { it.warning && it.row==2 }) delay(80) }
            val warning=doc.analysis.issues.first { it.warning && it.row==2 }
            check(warning.message=="This is Warning") { warning.message }
            hover(6)
            check(doc.tip==HoverTip(warning.message,HoverKind.Warning) && window.findControl(warning.message)!=null) {
                "Warning hover: "+doc.tip
            }
            captureDocs("warning","hover-message")
            hover(150)
            capture("warning-row")
        } finally { doc.history(true) }
        println("PASS  Error tooltip on const reassignment, warning styling and empty space")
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
            doc.tip=HoverTip("**$generic**\n\n---\n\n**fn read(p: *i64) -> *i64**",HoverKind.Markdown)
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
            check(tip.kind==HoverKind.Markdown && tip.text.startsWith("**typeof**")) { tip }
            check(window.findControl("typeof")!=null)
            val example=tip.text.substringAfter("```lumen\n").substringBefore("\n```")
            check("echo typeof(x)" in example && window.findControl(example)!=null) { example }
            captureDocs("docs")
            println("PASS  Real typeof Markdown title and highlighted Lumen example")
            doc.tip=HoverTip("# Scroll test\n\n- **Item**\n\n| Key | Data |\n| --- | --- |\n| a | 1 |\n\n"+
                (1..45).joinToString("\n\n") { "Paragraph "+it },HoverKind.Markdown)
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
        val pair="""final fn create_person(name: str, age: i64) -> Namespace : {
    ret namespace {};
}

let p1 = create_person("Ivan", 20)
outln p1::name
outln p1::age;
"""
        doc.edit(TextFieldValue(pair))
        try {
            withTimeout(6000) { while(doc.analysis.issues.count { !it.warning }<2) delay(80) }
            val display=Display(pair,w.prefs.colors,doc.offsets,doc.analysis,w.prefs.hints,emptyMap(),emptySet())
            check(display.lenses.size>=2) { doc.analysis.issues }
            delay(250)
            capture("error-lens-pair")
            println("PASS  Multiple ErrorLens rows for missing semicolons")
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
            check(doc.tip==HoverTip(point.message,HoverKind.Error)) { "Missing semicolon hover: "+doc.tip }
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
    fun point(x:Float,y:Float)=androidx.compose.ui.geometry.Offset(area.left+area.width*x,area.top+area.height*y)
    val tab="tab:"+main.name
    val other="tab:"+test.name
    suspend fun drag(label:String,x:Float,y:Float,shot:String?=null) {
        val dest=point(x,y)
        window.clickAt(bounds(label).center,MouseEvent.BUTTON1,dest) {
            val zone=bounds("tab-drop-zone")
            check(zone.contains(dest) && window.findControl("tab-drop-zone")!!.children.isEmpty()) {
                "Wrong drop preview for "+label+" at "+dest+": "+zone
            }
            if(shot!=null) capture(shot)
        }
        delay(160)
    }
    window.clickAt(bounds(tab).center,MouseEvent.BUTTON1,area.center)
    check(w.doc===test && w.panes.root is TabGroup) { "Invalid drop changed tabs" }
    drag(tab,.88f,.5f,"drag")
    val root=w.panes.root as PaneSplit
    val left=root.first as TabGroup
    val right=root.second as TabGroup
    check(left.selected===test && right.selected===main && w.active===main)
    check(test.dirty && test.value==before && bounds(tab).center.x>area.center.x)
    capture("dropped")
    w.newFile()
    val third=checkNotNull(w.doc)
    val thirdTab="tab:"+third.name
    delay(250)
    check(w.panes.owner(third)===right)
    drag(thirdTab,.78f,.87f)
    val rightBranch=root.second as PaneSplit
    check(rightBranch.stacked && rightBranch.first===right && root.first===left)
    check(bounds(thirdTab).top>area.center.y && bounds(tab).top<area.center.y)
    val savedDir=w.dir
    val grid=dir.resolve("00-grid.lm").apply { writeText("outln 42;\n".repeat(240)) }
    w.dir=dir
    val fileTag="project-file:"+grid.path
    withTimeout(5000) { while(window.findControl(fileTag)==null) delay(50) }
    drag(fileTag,.25f,.12f,"drag-top")
    val fourth=checkNotNull(w.doc)
    check(fourth.path==grid.canonicalFile && w.tabs.size==4)
    check(root.second===rightBranch && (root.first as PaneSplit).second===left)
    val fourthTab="tab:"+fourth.name
    check(bounds(fourthTab).bottom<bounds(other).top && bounds(other).right<bounds(thirdTab).left)
    capture("nested-grid")
    fourth.view.y.scrollTo(1250)
    delay(200)
    check(fourth.view.y.value==1250)
    drag(other,.79f,.25f)
    check(root.first===w.panes.owner(fourth) && root.second===rightBranch)
    check(fourth.view.y.value==1250) { "Scroll changed when the neighboring group was removed" }
    check(w.panes.owner(test)===right && right.selected===test && test.value==before && test.dirty)
    window.clickControl(tab)
    check(w.doc===main && right.selected===main)
    w.closeTab(third)
    check(root.second===right && w.doc===main)
    w.closeTab(fourth)
    delay(250)
    check(w.panes.root===right && test.value==before)
    drag(other,.12f,.5f)
    check(bounds(other).right<bounds(tab).left && w.active===test)
    window.clickControl("Unsplit editor")
    check(w.panes.root is TabGroup && w.tabs.size==2)
    test.history(true)
    check(!test.dirty)
    w.closeTab(test)
    check(w.tabs.single()===main)
    println("PASS  Nested four-pane grid, Project drag, center merge, unsplit, unsaved edits and undo")
    delay(200)
    window.clickControl("Editor actions")
    window.clickControl("Split down")
    check(w.panes.current.items.isEmpty() && (w.panes.root as PaneSplit).stacked)
    drag(fileTag,.5f,.77f)
    val below=checkNotNull(w.doc)
    check(below.path==grid.canonicalFile && bounds(fourthTab).top>area.center.y)
    w.closeActive()
    check(w.doc===main && w.panes.root is TabGroup)
    w.dir=savedDir
    println("PASS  Split a single file, drop from Project into empty pane and close it")
    val settings="tab:Settings"
    val source=main.value
    w.settingsTab()
    val state=checkNotNull(w.settingsState)
    state.filter="Moss"
    delay(350)
    window.clickAt(bounds(settings).center,MouseEvent.BUTTON1,area.center)
    check(w.settings && w.panes.root is TabGroup)
    drag(settings,.86f,.5f)
    check(w.settings && bounds(settings).left>bounds(tab).right)
    check(window.findControl("Moss & Honey")!=null && window.findControl("settings-ok")!=null)
    capture("settings-right")
    window.clickControl(tab)
    check(!w.settings && w.active===main)
    window.clickControl(settings)
    check(w.settings)
    drag(settings,.27f,.87f)
    check((w.panes.root as PaneSplit).stacked && bounds(settings).top>bounds(tab).bottom)
    drag(settings,.12f,.25f)
    check(bounds(settings).right<bounds(tab).left)
    drag(settings,.78f,.12f)
    check(bounds(settings).bottom<bounds(tab).top)
    drag(settings,.5f,.77f)
    check(w.settings && w.panes.root is TabGroup && w.settingsState?.filter=="Moss")
    drag(tab,.12f,.5f)
    check(bounds(tab).right<bounds(settings).left)
    window.clickControl("settings-ok")
    check(!w.settingsOpen && w.panes.root is TabGroup && w.doc===main && main.value==source)
    println("PASS  Settings tab drag on all edges, merge, focus, filter and closing beside a single file")
}

suspend fun verifyCompletion(window:androidx.compose.ui.awt.ComposeWindow,d:Document,capture:suspend (String)->Unit) {
    val old=d.text
    val code="""
struct Stack { let size; }
//? Returns the supplied value.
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
    val startIndex=d.proposals.indexOfFirst { it.name=="start" }
    check(startIndex>=0)
    repeat(startIndex) { press(java.awt.event.KeyEvent.VK_DOWN) }
    withTimeout(4500) { while(window.findControl("Returns the supplied value.")==null) delay(50) }
    val menu=checkNotNull(window.findControl("completion-popup")).boundsInWindow
    val docs=checkNotNull(window.findControl("completion-docs")).boundsInWindow
    check(!menu.overlaps(docs) && d.text==code && d.value.selection.end==pos)
    capture("completion")
    press(java.awt.event.KeyEvent.VK_DOWN)
    withTimeout(4500) {
        while(window.findControl("completion-docs")==null || window.findControl("Returns the supplied value.")!=null) delay(50)
    }
    repeat(d.chosen) { press(java.awt.event.KeyEvent.VK_UP) }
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
    check(window.findControl("completion-docs")==null)
    println("PASS  Completion docs resolve a partial word, follow selection and close with the menu")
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
    suspend fun typeChars(s:String) {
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
    typeChars("\"")
    check(d.text=="#include \"\"" && d.value.selection.end==d.text.lastIndex) { d.text }
    waitFor("std/",visible=false) // May be below the first seven rows until filtered.
    typeChars("st")
    waitFor("std/")
    check(d.proposals.first().name=="std/")
    capture("include")
    press(java.awt.event.KeyEvent.VK_ENTER)
    waitFor("Stream/")
    check(d.text=="#include \"std/\"" && d.value.selection.end==d.text.lastIndex)
    capture("include-std")
    window.clickControl("Stream/")
    waitFor("Output.lm")
    typeChars("Out")
    waitFor("Output.lm")
    press(java.awt.event.KeyEvent.VK_TAB)
    check(d.text=="#include \"std/Stream/Output.lm\"" && d.proposals.isEmpty()) { d.text }
    check(d.value.selection.end==d.text.length)
    d.replace("",0,d.text.length)
    delay(150)
    typeChars("([")
    check(d.text=="([])" && d.col==2) { d.text }
    press(java.awt.event.KeyEvent.VK_BACK_SPACE)
    check(d.text=="()" && d.col==1)
    typeChars(")")
    check(d.text=="()" && d.col==2)
    typeChars("{")
    press(java.awt.event.KeyEvent.VK_ENTER)
    check(d.text=="(){\n    \n}" && d.row==1 && d.col==4) { d.text }
    println("PASS  Typed pairs, skipping closers, paired Backspace and Enter between braces")
    d.replace(old,0,d.text.length)
    d.jump(0)
    println("PASS  Typed #include, folder traversal via Enter and mouse, file insertion via Tab")
}

internal suspend fun verifySettingsUI(window:androidx.compose.ui.awt.ComposeWindow,w:Workspace,capture:suspend (String)->Unit) {
    w.settingsTab()
    delay(500)
    capture("prefs-editor")
    val initial=w.prefs.size
    suspend fun step(name:String,up:Boolean) {
        window.clickControl("number:"+name)
        val input=checkNotNull(window.focusOwner)
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(input,
            java.awt.event.KeyEvent(input,java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),
                0,if(up) KeyEvent.VK_UP else KeyEvent.VK_DOWN,KeyEvent.CHAR_UNDEFINED))
        delay(150)
    }
    window.clickControl("nav:Font")
    delay(200)
    step("Font size",true)
    check(w.prefs.size==initial+1)
    window.clickControl("settings-Back")
    check(w.settingsState?.page=="General")
    window.clickControl("settings-Forward")
    check(w.settingsState?.page=="Font")
    window.clickControl("Pin as start page")
    window.clickControl("settings-apply")
    check(w.settings && Options(w.data).size==initial+1 && Options(w.data).pinnedSetting=="Font")
    step("Font size",false)
    check(w.prefs.size==initial)
    window.clickControl("settings-cancel")
    check(!w.settingsOpen && w.prefs.size==initial+1)
    w.settingsTab()
    delay(300)
    check(w.settingsState?.page=="Font")
    window.clickControl("Unpin page")
    for(page in listOf("Appearance","Themes","Saving","Terminal","Languages","Keys","About")) {
        val category=when(page) {
            "Appearance","Saving" -> "Appearance & Behavior"
            "Terminal" -> "Tools"
            else -> null
        }
        if(category!=null) window.clickControl("branch:"+category)
        delay(180)
        window.clickControl("nav:"+page)
        delay(300)
        check(w.settingsState?.page==page)
        if(page=="Themes") {
            val list=checkNotNull(w.settingsState).list
            window.clickControl("themes-Light")
            delay(180)
            check(list.firstVisibleItemIndex==w.prefs.themes.indexOfFirst { !it.dark })
            window.clickControl("themes-Dark")
            delay(180)
            check(list.firstVisibleItemIndex==0)
        }
        capture("prefs-"+page)
        if(category!=null) window.clickControl("branch:"+category)
        if(page=="Keys") {
            window.clickControl("Ctrl+N")
            check(w.settingsState?.recording=="file.new")
            val input=checkNotNull(window.focusOwner)
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(input,
                java.awt.event.KeyEvent(input,java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),
                    java.awt.event.InputEvent.CTRL_DOWN_MASK or java.awt.event.InputEvent.ALT_DOWN_MASK,
                    java.awt.event.KeyEvent.VK_N,'n'))
            delay(150)
            check(w.prefs.keyLabel("file.new")=="Ctrl+Alt+N")
            window.clickControl("Restore Ctrl+N")
            check(w.prefs.keyLabel("file.new")=="Ctrl+N")
        }
    }
    val state=checkNotNull(w.settingsState)
    for(page in listOf("Lumen","Cpp","Python","Rust","Lisp")) {
        window.clickControl("nav:"+page)
        delay(150)
        check(state.page==page)
        check((window.findControl("option:Inlay hints")!=null)==(page!="Lisp"))
        check(window.findControl("option:Inline diagnostics (ErrorLens)")!=null)
        if(page=="Lumen") capture("prefs-lumen")
    }
    state.filter="inlay hints"
    delay(250)
    check(window.findControl("nav:Python")!=null && window.findControl("nav:Lisp")==null)
    capture("prefs-search")
    state.filter="terminal font size"
    delay(250)
    val size=w.prefs.terminalSize
    step("Terminal font size",true)
    window.clickControl("settings-ok")
    check(!w.settingsOpen && Options(w.data).terminalSize==size+1)
    println("PASS  Preferences hierarchy, history, apply, cancel, search and OK")
}

private suspend fun verifyPreferences(dir:File)=kotlinx.coroutines.coroutineScope {
    dir.mkdirs()
    val file=dir.resolve("preferences.json")
    file.writeText("""{"jewel.autosave":false,"editor.tab_width":12,"general.ui_font_size":11,"lsp.python.hover":false,
        "lsp.clangd_args":"--log=verbose\n--query=one two","shortcuts.file.new":"Ctrl+Alt+N","custom":3}""")
    val app=Workspace(dir,dir,this)
    try {
        val opts=app.prefs
        check(!opts.autosave && opts.tabSize==12 && opts.uiSize==11)
        check(!opts.server("python").hover)
        check(opts.serverCommand("cpp").takeLast(2)==listOf("--log=verbose","--query=one two"))
        check(opts.bind("file.open","Ctrl+Alt+N")!=null)
        check(opts.bind("file.open","Ctrl+Alt+O")==null)
        opts.server("lumen").deep=false
        opts.server("rust").checkSave=false
        opts.server("cpp").standard="c++20"
        opts.server("python").typeCheck="strict"
        opts.uiFont="Consolas"
        opts.spotlight=true
        opts.terminalSize=18
        opts.interval=35
        opts.trim=true
        opts.eol="crlf"
        opts.foldOpen="level1"
        opts.foldMargin=true
        opts.completionDocs=false
        opts.save()
        val copy=Options(dir)
        check(copy.uiFont=="Consolas" && copy.terminalSize==18 && copy.spotlight && !copy.completionDocs)
        check(copy.serverSnapshot()==opts.serverSnapshot() && !copy.server("lumen").deep)
        check(copy.keyLabel("file.open")=="Ctrl+Alt+O" && copy.interval==35 && json(file).num("custom")==3)
        app.newFile()
        check(app.doc?.eol=="\r\n")
        val src=dir.resolve("sample.txt")
        src.writeText("one {  \n  two {\n  }\n}\n")
        app.open(src)
        val d=checkNotNull(app.doc)
        check(d.collapsed.single()==d.text.lastIndexOf('{'))
        check(app.save(d) && src.readText()=="one {\n  two {\n  }\n}\n")
        val py=Document(null,"test.py","x = da")
        py.jump(6)
        py.complete(Suggestion("date","",importEdits=listOf(SourceEdit(0,0,"from datetime import date\n"))))
        check(py.text=="from datetime import date\nx = date" && py.value.selection.end==py.text.length)
        py.history(true)
        check(py.text=="x = da")
        if(System.getenv("SOLAR_TEST_PROFILES")=="1") {
            val lisp=dir.resolve("check.lisp").apply { writeText("(+ 1 2)") }
            app.open(lisp)
            val doc=checkNotNull(app.doc)
            app.checkLisp(doc,true)
            check(app.status=="SBCL · Forms parsed") {app.status}
            doc.edit(TextFieldValue("(+ 1"))
            app.checkLisp(doc,true)
            check(doc.lispIssue!=null)
            opts.server("cpp").args=""
            for((name,code) in listOf("probe.cpp" to "int answer = 42;","probe.py" to "answer = 42")) {
                val source=dir.resolve(name).apply {writeText(code)}
                app.open(source)
                val target=checkNotNull(app.doc)
                val server=app.service(target)
                server.analyze(target,dir)
                check(server.state=="Ready") {name+" · "+server.state}
                println("PASS  "+name+" server with configured options")
            }
            println("PASS  SBCL valid and incomplete forms")
        }
        println("PASS  Settings migration, per-language options, shortcuts, trimming, folding and completion imports")
    } finally {app.dispose()}
}
