package solar

import androidx.compose.ui.window.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.key.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.text.platform.asComposeFontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.SwingWindow
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.nio.file.Files
import javax.swing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
internal fun editorFont(name:String):FontFamily {
    val normalized=name.replace(" ","")
    val bundled=File(System.getProperty("java.home"),"lib/fonts/"+normalized+"-Regular.ttf")
    if(bundled.isFile) return FontFamily(Font(bundled))
    val fonts=File(System.getenv("LOCALAPPDATA") ?: "","Microsoft/Windows/Fonts")
    val local=fonts.listFiles()?.firstOrNull {
        it.isFile && (it.name.equals(normalized+"-Regular.ttf",true) || it.name.equals(normalized+".ttf",true))
    }
    if(local!=null) return FontFamily(Font(local))
    val awt=java.awt.Font(name,java.awt.Font.PLAIN,14)
    if(awt.family=="Dialog") return FontFamily.Monospace
    return awt.asComposeFontFamily()
}

fun main(args:Array<String>) {
    if("--check" in args) { verify();return }
    val smoke="--smoke" in args
    var smokeFailure:Throwable?=null
    val temp=if(smoke)Files.createTempDirectory("solar-ui-test").toFile() else null
    val data=temp ?: File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),"SolarJewel")
    data.mkdirs()
    if(smoke) Options(data,defaults=true).save()
    val target=File(args.firstOrNull() ?: home.path).canonicalFile
    val root=if(target.isFile)target.parentFile else target
    UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
    application(exitProcessOnExit=!smoke) {
        val scope=rememberCoroutineScope()
        var app by remember { mutableStateOf<Workspace?>(null) }
        fun closeMain() {
            val w=app
            if (w==null || w.tabs.toList().all { w.confirm(it) }) {
                if(w!=null) {
                    runCatching { w.persist() }.onFailure { JOptionPane.showMessageDialog(w.parent,it.message) }
                    w.recovery.finish()
                    w.dispose()
                }
                exitApplication()
            }
        }
        val caption=listOfNotNull(app?.doc?.name,root.name,"Solar").joinToString("   ·   ")
        val testPattern=remember {
            if(smoke && System.getenv("SOLAR_TEST_BLUR")=="1") BackdropTest() else null
        }
        var titleBar by remember { mutableStateOf<com.jetbrains.WindowDecorations.CustomTitleBar?>(null) }
        SwingWindow(create={
            ComposeWindow().apply frame@{
                prepareBackdrop()
                titleBar=if(com.jetbrains.JBR.isWindowDecorationsSupported()) {
                    val decorations=com.jetbrains.JBR.getWindowDecorations()!!
                    decorations.createCustomTitleBar().apply {
                        height=Ui.titleHeight.value
                        putProperty("controls.dark",true)
                        decorations.setCustomTitleBar(this@frame,this)
                    }
                } else null
                defaultCloseOperation=WindowConstants.DO_NOTHING_ON_CLOSE
                addWindowListener(object:WindowAdapter() {
                    override fun windowClosing(e:WindowEvent) = closeMain()
                })
                val desktop=java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
                setSize(minOf(1310,desktop.width),minOf(840,desktop.height))
                setLocationRelativeTo(null)
                testPattern?.showBehind(this)
            }
        },dispose={ testPattern?.dispose();it.dispose() },update={ it.title=caption },
            onPreviewKeyEvent={ app?.shortcuts(it)==true }) {
            val w=remember {
                Workspace(root,data,scope,window).also {
                    // UI scenarios deliberately undo edits after waiting for LSP responses.
                    if(smoke) it.prefs.autosave=false
                }
            }
            val p=w.prefs.colors
            // A resized Swing cutout exposes the native host before the next Swing repaint.
            LaunchedEffect(p.bg) {
                val background=java.awt.Color(p.bg.toArgb())
                window.background=background
                window.contentPane.background=background
                window.rootPane.background=background
            }
            LaunchedEffect(titleBar,p.dark) { titleBar?.putProperty("controls.dark",p.dark) }
            val family=remember(w.prefs.font) { editorFont(w.prefs.font) }
            for (document in w.floating.toList()) key(document) {
                Window(onCloseRequest={w.floating.remove(document)},
                    title=(if(document.dirty) "● " else "")+document.name+"   ·   Solar",
                    state=rememberWindowState(width=900.dp,height=650.dp),
                    onPreviewKeyEvent={ e ->
                        if(e.isCtrlPressed && e.isShiftPressed && e.key==Key.S && e.type==KeyEventType.KeyDown) {
                            w.save(document,true);true
                        } else w.dispatchKey(e,document)
                    }) {
                    SolarTheme(p,w.prefs) {
                        CompositionLocalProvider(LocalCodeFont provides family) {
                            Editor(w,document,detached=true)
                        }
                    }
                }
            }
            DisposableEffect(Unit) {
                app=w
                val blur=object:java.awt.event.WindowAdapter() {
                    override fun windowLostFocus(e:java.awt.event.WindowEvent) {
                        if(e.oppositeWindow==null && w.autosaveOnBlur) w.autosaveFiles()
                    }
                }
                window.addWindowFocusListener(blur)
                window.minimumSize=Dimension(840,540)
                window.rootPane.transferHandler=object:TransferHandler() {
                    override fun canImport(s:TransferSupport)=s.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                    override fun importData(s:TransferSupport):Boolean {
                        if(!canImport(s)) return false
                        val files=s.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>
                        files.filterIsInstance<File>().filter { it.isFile }.forEach { w.open(it) }
                        return true
                    }
                }
                onDispose { window.removeWindowFocusListener(blur);w.dispose() }
            }
            val acrylic by rememberUpdatedState(rememberBackdrop(window,p.dark,titleBar!=null))
            val layer=if(smoke && System.getenv("SOLAR_CAPTURE")=="1") rememberGraphicsLayer() else null
            SolarTheme(p,w.prefs) {
                CompositionLocalProvider(LocalCodeFont provides family) {
                    if(layer==null) Studio(w,titleBar,acrylic)
                    else Box(Modifier.fillMaxSize().drawWithContent {
                        layer.record { this@drawWithContent.drawContent() }
                        drawLayer(layer)
                    }) { Studio(w,titleBar,acrylic) }
                }
            }
            LaunchedEffect(Unit) {
                if(smoke) {
                    try {
                        suspend fun capture(name:String) {
                            val image=layer?.toImageBitmap()?.toAwtImage() ?: return
                            javax.imageio.ImageIO.write(image,"png",home.resolve("build_input/jewel-"+name+".png"))
                        }
                        if(System.getenv("SOLAR_TEST_PROJECT")=="1") {
                            verifyProjectMenu(window,w,temp!!,::capture)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        if(System.getenv("SOLAR_TEST_SETTINGS")=="1") {
                            delay(650)
                            verifySettingsUI(window,w,::capture)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        val terminalTest=System.getenv("SOLAR_TEST_TERMINAL")
                        if(terminalTest=="1" || terminalTest=="resize") {
                            if(terminalTest=="resize") verifyTerminalResize(window,w)
                            else verifyTerminal(window,w)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        if(System.getenv("SOLAR_TEST_FOLD") in listOf("1","clangd")) {
                            verifyLargeFolding(window,w,::capture)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        if(System.getenv("SOLAR_TEST_DIVIDER")=="1") {
                            verifyProjectDivider(window,w)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        if(System.getenv("SOLAR_TEST_ZOOM")=="anchor") {
                            verifyLineNumbers(window,w,temp!!)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        if(System.getenv("SOLAR_TEST_ZOOM") in listOf("1","clangd")) {
                            verifyLargeZoom(window,w,::capture)
                            exitApplication()
                            return@LaunchedEffect
                        }
                        val f=temp!!.resolve("Example.lm")
                        f.writeText("#macro ptr_to(T) { *T }\n\nstruct Point {\n    strict let x: i64;\n    strict let y: i64;\n}\n\nfn sum(a: i64, b: i64) -> auto : {\n    ret a + b;\n}\n\nstrict let p: #ptr_to(i64) = new 10;\noutln sum(10, 20);\n")
                        w.open(f)
                        val d=w.doc!!
                        withTimeout(12000) { while(d.analysis.marks.isEmpty()) delay(100) }
                        delay(550)
                        println("Backdrop: acrylic="+acrylic+", renderer="+window.renderApi)
                        capture("editor")
                        if(layer!=null) {
                            val originalSize=w.prefs.size
                            val originalSpacing=w.prefs.spacing
                            val call=d.text.indexOf("outln sum")
                            try {
                                w.prefs.spacing=6
                                w.prefs.zoomBy(24-originalSize)
                                d.jump(call,d.text.indexOf('\n',call))
                                delay(350)
                                capture("selected-inlays")
                            } finally {
                                w.prefs.zoomBy(originalSize-w.prefs.size)
                                w.prefs.spacing=originalSpacing
                            }
                            val eol=d.text.indexOf('\n')
                            for((pos,name) in listOf(1 to "glyph",eol to "eol",eol+1 to "blank",0 to "start")) {
                                d.jump(pos)
                                delay(160)
                                capture("caret-"+name)
                            }
                        }
                        if(System.getenv("SOLAR_TEST_CAPTION")=="1") verifyCaption(window,checkNotNull(titleBar))
                        val owner=window.focusOwner
                        if(owner!=null) {
                            val old=d.text
                            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(owner,
                                java.awt.event.KeyEvent(owner,java.awt.event.KeyEvent.KEY_TYPED,System.currentTimeMillis(),
                                    0,java.awt.event.KeyEvent.VK_UNDEFINED,'x'))
                            delay(120)
                            check(d.text=="x"+old) {"Typing into editor failed"}
                            d.history(true)
                            check(d.text==old)
                            println("PASS  Keyboard input and undo in Jewel window")
                        }
                        withTimeout(12000) { while(d.analysis.marks.isEmpty()) delay(100) }
                        if(testPattern!=null) {
                            try { testPattern.verify(window) } finally { testPattern.dispose() }
                        }
                        if(System.getenv("SOLAR_TEST_DRAG")=="1") verifyTitleBar(window,w,checkNotNull(titleBar))
                        verifyCompletion(window,d,::capture)
                        verifyEditorMenu(window,w,d)
                        verifyNavigation(window,w,temp)
                        verifyDiagnosticTip(window,w,temp,::capture)
                        verifyTabDrag(window,w,temp,::capture)
                        d.jump(0, d.text.indexOf("strict let p:"))
                        w.preview(Extra.Snap)
                        delay(700)
                        capture("snap")
                        w.preview(Extra.Cpp)
                        delay(850)
                        capture("cpp")
                        verifyZoom(window,w,::capture)
                        w.closeSide()
                        w.settingsTab()
                        delay(600)
                        capture("prefs")
                        w.closeActive()
                        verifyThemes(window,w,::capture)
                        w.toggle(Bottom.Problems)
                        delay(500)
                        w.bottom=null
                        w.finder=true
                        delay(400)
                        w.finder=false
                        w.taskPanel=true
                        delay(450)
                        w.taskPanel=false
                        w.open(home.resolve("all_in_one.lm"))
                        delay(800)
                        w.split()
                        delay(700)
                        capture("split")
                        w.floating.add(d)
                        delay(450)
                        w.floating.clear()
                        w.unsplit(w.panes.current)
                        w.projectQuery="ptr_to"
                        w.bottom=Bottom.Find
                        withTimeout(20000) { while(w.foundCount==0) delay(100) }
                        delay(650)
                        capture("find")
                        val input=checkNotNull(window.focusOwner)
                        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent(input,
                            java.awt.event.KeyEvent(input,java.awt.event.KeyEvent.KEY_PRESSED,System.currentTimeMillis(),
                                0,java.awt.event.KeyEvent.VK_ENTER,'\n'))
                        delay(250)
                        val found=checkNotNull(w.doc)
                        check(found.text.substring(found.value.selection.min,found.value.selection.max).equals("ptr_to",true)) {
                            "Find failed to select match in "+found.name
                        }
                        println("PASS  Find tool window and Enter navigation")
                        w.bottom=null
                        verifySpec(window,w)
                        delay(200)
                        capture("spec")
                        verifyCommentColors(w,temp,::capture)
                        verifyLineNumbers(window,w,temp)
                        verifyProjectMenu(window,w,temp,::capture)
                        println("PASS  Jewel window, editing, CodeSnap, C++ preview, settings, diagnostics, tasks, split and file finder")
                    } catch(t:Throwable) {
                        smokeFailure=t
                    }
                    exitApplication()
                } else {
                    w.restore()
                    if(target.isFile) w.open(target)
                    launch { snapshotFlow { w.recovery }.collectLatest { it.run() } }
                    w.watchFiles()
                }
            }
        }
    }
    temp?.deleteRecursively()
    smokeFailure?.let { throw it }
}
