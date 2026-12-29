package solar

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.google.gson.*
import java.awt.Component
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.*
import javax.swing.*
import kotlinx.coroutines.*

val home = File(System.getProperty("solar.home"))
val gson = GsonBuilder().setPrettyPrinting().create()
fun json(file: File) = runCatching { JsonParser.parseString(file.readText()).asJsonObject }.getOrNull() ?: JsonObject()
fun JsonObject.str(k: String, d: String = "") = get(k)?.takeIf { it.isJsonPrimitive }?.asString ?: d
fun JsonObject.num(k: String, d: Int = 0) = str(k).toIntOrNull() ?: d
fun JsonObject.flag(k: String, d: Boolean = false) = str(k).toBooleanStrictOrNull() ?: d
fun JsonObject.obj(k: String) = get(k)?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
fun JsonObject.array(k: String) = get(k)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

fun writeAtomic(file: File, data: String) {
    val dest = file.absoluteFile.toPath()
    val tmp = Files.createTempFile(dest.parent, ".solar-", ".tmp")
    try {
        Files.writeString(tmp, data)
        try { Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING) }
    } finally { Files.deleteIfExists(tmp) }
}

class Palette(private val src: JsonObject) {
    val name = src.str("name", "Solar")
    val dark = src.flag("dark", true)
    private fun color(v: String, fallback: Color): Color {
        val hex = v.removePrefix("#")
        return if (hex.length == 6) hex.toLongOrNull(16)?.let { Color(it or 0xff000000L) } ?: fallback else fallback
    }
    private fun get(k: String, default: Color) = color(src.obj("colors").str(k), default)
    val bg = get("editor_background",get("background",if(dark) Color(0xff191b20) else Color.White))
    val fg = get("foreground",if(dark) Color(0xffdddfe5) else Color(0xff24262A))
    val panel = get("menu_background",fg.copy(.05f).compositeOver(bg))
    val title = get("title_bar_background",panel)
    private fun contrast(a:Color,b:Color):Float {
        val x=a.luminance()+.05f
        val y=b.luminance()+.05f
        return maxOf(x,y)/minOf(x,y)
    }
    // Older schemes supply very faint gutter labels and borders. Derive readable UI colors.
    private fun readable(color:Color,minimum:Float):Color {
        var result=color
        repeat(10) {
            if(minOf(contrast(result,bg),contrast(result,panel))>=minimum) return result
            result=fg.copy(.14f).compositeOver(result)
        }
        return result
    }
    val muted = readable(get("margin_foreground",fg.copy(.65f).compositeOver(bg)),4f)
    val line = readable(get("border",fg.copy(.16f).compositeOver(bg)),1.28f)
    val accent = readable(get("accent",Color(0xff87aefa)),4.5f)
    val onAccent = if(contrast(accent,Color.White)>contrast(accent,Color.Black)) Color.White else Color.Black
    val active = get("caret_line", line)
    val selection = get("selection", active)
    val tab = accent.copy(.12f).compositeOver(bg)
    val hover = fg.copy(.08f).compositeOver(panel)
    val inlineCode = get("doc_inline_code_background",accent.copy(.14f).compositeOver(panel))
    val inlineHint = get("inline_hint_background",fg.copy(.09f).compositeOver(bg))
    val red = get("error", Color(0xffeb7176))
    val errorBackground = red.copy(if(dark) .42f else .17f).compositeOver(panel)
    val errorText = if(contrast(fg,errorBackground)>=4.5f) fg
        else if(contrast(Color.White,errorBackground)>contrast(Color.Black,errorBackground)) Color.White else Color.Black
    val warn = get("warning", accent)
    val green = terminal("green",if(dark) Color(0xff7ac795) else Color(0xff267443))
    fun terminal(key:String,fallback:Color=accent)=readable(color(src.obj("terminal").str(key),fallback),3f)
    private val syntax = src.obj("styles").entrySet().associate { (k,s) ->
        k to color(s.asJsonObject.str("color"), fg)
    }
    // Older themes sometimes use the same swatch for comments, docs and warnings.
    private val warningComment = syntax["comment_warning"] ?: warn
    private val docComment = listOfNotNull(syntax["comment_doc"],syntax["comment_question"],
        terminal("cyan"),accent,green).firstOrNull { it!=syntax["comment"] && it!=warningComment } ?: fg
    fun style(k: String) = when(k) {
        "comment_doc" -> docComment
        "comment_warning" -> warningComment
        else -> syntax[k] ?: fg
    }
}

class Options(val data: File) {
    private val saved = json(data.resolve("preferences.json"))
    private val values = json(home.resolve("Solar/settings.json")).apply {
        saved.entrySet().forEach { (k,v) -> add(k,v) }
    }
    val themes = listOf(jetBrainsDark) + home.resolve("Solar/themes").listFiles().orEmpty().filter { it.extension=="json" }
        .mapNotNull { runCatching { Palette(json(it)) }.getOrNull() }.sortedBy { it.name }
    private val ui=saved.obj("newUI")
    val previousScheme=saved.str("themes.current")
    var colors by mutableStateOf(themes.find { it.name==ui.str("scheme") } ?: jetBrainsDark)
    var font by mutableStateOf(ui.str("font","JetBrains Mono"))
    private var zoomedSize by mutableStateOf(ui.num("size",14).coerceIn(8,36))
    // Keep the same line spacing ratio across large tabs and restored sessions.
    var baseSize by mutableStateOf(ui.num("baseSize",zoomedSize).coerceIn(8,36))
        private set
    var size:Int
        get()=zoomedSize
        set(value) { baseSize=value.coerceIn(8,36);zoomedSize=baseSize }
    fun zoomBy(step:Int) { zoomedSize=(zoomedSize+step).coerceIn(8,36) }
    var spacing by mutableStateOf(ui.num("spacing",3).coerceIn(0,20))
    private fun ratio(key:String,default:Float)=ui.str(key).toFloatOrNull()?.takeIf { it in 0.05f..0.95f } ?: default
    var filesRatio=ratio("files",.255f)
    var toolsRatio=ratio("tools",.59f)
    var splitRatio=ratio("split",.56f)
    var stackedRatio=ratio("stacked",.5f)
    fun restoreAppearance() {
        colors=themes.find { it.name==previousScheme } ?: jetBrainsDark
        font=saved.str("editor.code_font_family","JetBrains Mono")
        size=(saved.num("editor.code_font_size",13)+3).coerceIn(8,36)
        spacing=(saved.num("editor.line_spacing",4)+1).coerceIn(0,20)
    }
    var tabSize by mutableStateOf(values.num("editor.tab_width",4).coerceIn(1,8))
    var lines by mutableStateOf(values.flag("editor.show_line_numbers",true))
    var wrap by mutableStateOf(values.flag("editor.word_wrap"))
    var indent by mutableStateOf(values.flag("editor.auto_indent",true))
    var completionDetails by mutableStateOf(ui.flag("completionDetails",true))
    var completionIcons by mutableStateOf(ui.flag("completionIcons",true))
    var sticky by mutableStateOf(ui.flag("sticky",true))
    var caretLine by mutableStateOf(values.flag("editor.highlight_caret_line",true))
    var hints by mutableStateOf(values.flag("lsp.lumen.inlay_hints",true))
    var lsp by mutableStateOf(values.flag("lsp.enabled",true))
    var hover by mutableStateOf(values.flag("lsp.lumen.hover",true))
    var autosave by mutableStateOf(values.flag("jewel.autosave"))
    val lspPath = values.str("lsp.lumen_path").ifBlank { home.resolve("lumen-lsp.exe").path }
    val python = values.str("lsp.python_path").ifBlank { "python" }
    fun serverCommand(language:String):List<String> = when(language) {
        "cpp","c" -> listOf(values.str("lsp.clangd_path").ifBlank { "clangd" },"--background-index=false","--log=error")
        "python" -> listOf(values.str("lsp.basedpyright_path").ifBlank {
            File(python).parentFile?.resolve("Scripts/basedpyright-langserver.exe")
                ?.takeIf { it.isFile }?.path ?: "basedpyright-langserver"
        },"--stdio")
        "rust" -> listOf(values.str("lsp.rust_analyzer_path").ifBlank { "rust-analyzer" })
        "lisp" -> listOf(values.str("lsp.cl_lsp_path").ifBlank { "cl-lsp" })
        else -> listOf(lspPath)
    }
    val compiler = System.getenv("LUMENC") ?: home.resolve("lumenc.exe").path
    fun save() {
        val appearance=mapOf("completionDetails" to completionDetails,"completionIcons" to completionIcons,
            "scheme" to colors.name,"font" to font,"size" to size,"baseSize" to baseSize,"spacing" to spacing,
            "sticky" to sticky,"files" to filesRatio,"tools" to toolsRatio,"split" to splitRatio,
            "stacked" to stackedRatio)
        val props = mapOf("newUI" to appearance,"editor.tab_width" to tabSize,
            "editor.show_line_numbers" to lines,"editor.auto_indent" to indent,"editor.word_wrap" to wrap,
            "editor.highlight_caret_line" to caretLine, "lsp.lumen.inlay_hints" to hints, "lsp.enabled" to lsp,
            "lsp.lumen.hover" to hover, "jewel.autosave" to autosave)
        val result=saved.deepCopy()
        gson.toJsonTree(props).asJsonObject.entrySet().forEach { (k,v) -> result.add(k,v) }
        writeAtomic(data.resolve("preferences.json"), gson.toJson(result))
    }
}

fun starts(s: String) = buildList { add(0); s.forEachIndexed { i,c -> if(c=='\n') add(i+1) } }.toIntArray()
fun IntArray.line(pos: Int) = binarySearch(pos).let { if (it>=0) it else (-it-2).coerceAtLeast(0) }

data class HoverTip(val text:String,val error:Boolean=false,val markdown:Boolean=false)

sealed interface EditorTab { val name:String }
object SettingsTab:EditorTab { override val name="Settings" }

class Document(file: File?, val label: String, initial: String, val eol: String="\n", val bom: Boolean=false):EditorTab {
    var path by mutableStateOf(file)
    override val name get() = path?.name ?: label
    val isLumen get() = name.endsWith(".lm",true)
    val language get() = when(name.substringAfterLast('.',"").lowercase()) {
        "lm" -> "lumen"
        "cpp","cxx","cc","h","hpp","hxx" -> "cpp"
        "c" -> "c"
        "py","pyi" -> "python"
        "rs" -> "rust"
        "lisp","cl","asd" -> "lisp"
        else -> ""
    }
    var value by mutableStateOf(TextFieldValue(initial))
    val text get() = value.text
    var saved by mutableStateOf(initial)
    val dirty get() = text != saved
    var revision by mutableStateOf(0)
    var offsets = starts(initial)
    val row get() = offsets.line(value.selection.end)
    val col get() = value.selection.end - offsets[row]
    var analysis by mutableStateOf(Analysis())
    var tip by mutableStateOf<HoverTip?>(null)
    var proposals by mutableStateOf(listOf<Suggestion>())
    var suggestAt by mutableStateOf(-1)
    var collapsed by mutableStateOf(setOf<Int>())
    var chosen by mutableStateOf(0)
    val bookmarks = mutableStateListOf<Int>()
    var scrollX = 0
    var scrollY = 0
    var focus by mutableStateOf(0)
    var reveal by mutableStateOf(0)
    private val undo = ArrayDeque<TextFieldValue>()
    private val redo = ArrayDeque<TextFieldValue>()
    private var lastEdit = 0L
    fun edit(v: TextFieldValue, history: Boolean=true) {
        if (value==v) return
        val now = System.currentTimeMillis()
        if (v.text != text) {
            if (history) {
                val group = now-lastEdit<500 && v.text.length==text.length+1 && value.selection.collapsed &&
                    v.selection.end==value.selection.end+1 && v.text.getOrNull(v.selection.end-1)!='\n'
                if (!group) undo.addLast(value)
                if (undo.size>120) undo.removeFirst()
                redo.clear()
            }
            lastEdit = if (history) now else 0
            offsets = starts(v.text)
            collapsed=emptySet()
            revision++
            analysis = Analysis()
        } else lastEdit = 0
        value = v
        tip = null
        dismissCompletion()
    }
    fun history(back: Boolean) {
        val old = (if(back) undo else redo).removeLastOrNull() ?: return
        (if(back) redo else undo).addLast(value)
        edit(old,false)
        reveal++
    }
    fun replace(s: String, from: Int=value.selection.min, to: Int=value.selection.max) {
        edit(TextFieldValue(text.replaceRange(from,to,s),TextRange(from+s.length)))
        reveal++
    }
    fun jump(start: Int,end: Int=start) {
        collapsed=emptySet()
        edit(value.copy(selection=TextRange(start.coerceIn(0,text.length),end.coerceIn(0,text.length))))
        focus++
        reveal++
    }
    fun goto(line: Int,column: Int=0) = jump((offsets.getOrNull(line) ?: text.length)+column)
    fun bookmark() { if (!bookmarks.remove(row)) bookmarks.add(row) }
    fun content(s: String) = (if (bom) "\uFEFF" else "") + s.replace("\n",eol)
    fun prefixStart():Int {
        includePrefix()?.let { return value.selection.end-it.name.length }
        var i=value.selection.min
        while(i>0 && (text[i-1].isLetterOrDigit() || text[i-1]=='_')) i--
        if(i>0 && text[i-1]=='#') i--
        return i
    }
    fun prefix()=text.substring(prefixStart(),value.selection.min)
    fun onEditorInput(v:TextFieldValue) {
        val delta=v.text.length-text.length
        val changed=v.text!=text
        val previous=proposals
        val continuing=suggestAt>=0 && value.selection.collapsed &&
            v.selection.end==value.selection.end+delta
        edit(v)
        if(changed && includePrefix()!=null) {
            suggestAt=v.selection.end
            return
        }
        if(!v.selection.collapsed || (delta!=1 && !(continuing && delta==-1))) return
        val last=text.getOrNull(v.selection.end-1) ?: return
        if(last in "#.:") {
            suggestAt=v.selection.end
            return
        }
        if(!last.isLetterOrDigit() && last!='_') return
        val word=prefix()
        if(word.isEmpty() || word.first().isDigit() || (!continuing && word.length<2)) return
        suggestAt=v.selection.end
        // Keep matching rows visible while the next asynchronous LSP response arrives.
        if(continuing) proposals=previous.mapNotNull { item ->
            val at=item.name.indexOf(word,ignoreCase=true)
            if(at<0 || item.insert==word) null else item.copy(match=at)
        }
    }
    fun dismissCompletion() {
        proposals=emptyList()
        suggestAt=-1
        chosen=0
    }
    fun complete(item:Suggestion,replaceWord:Boolean=false) {
        val selection=value.selection
        val start=if(selection.collapsed) prefixStart() else selection.min
        var end=selection.max
        if((item.kind==FOLDER_KIND || item.kind==FILE_KIND) && includePrefix()!=null) {
            val folder=item.kind==FOLDER_KIND
            // Replace only the component under the cursor, including its extension.
            while(end<text.length && text[end] !in "\"/\\\r\n") end++
            if(folder && text.getOrNull(end) in listOf('/','\\')) end++
            val close=!folder && (end==text.length || text[end]=='\n')
            dismissCompletion()
            replace(item.insert+if(close) "\"" else "",start,end)
            if(folder) suggestAt=value.selection.end
            return
        }
        if(replaceWord && selection.collapsed) {
            while(end<text.length && (text[end].isLetterOrDigit() || text[end]=='_')) end++
        }
        dismissCompletion()
        replace(item.insert,start,end)
    }
    companion object {
        fun read(f: File): Document {
            require(f.isFile && f.length() <= 8_388_608) { "Open a text file up to 8 MiB." }
            val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(f.readBytes())).toString()
            require('\u0000' !in raw) { "Binary files cannot be edited." }
            val eol = if ("\r\n" in raw) "\r\n" else if ('\r' in raw) "\r" else "\n"
            return Document(f,f.name,raw.removePrefix("\uFEFF").replace("\r\n","\n").replace('\r','\n'),eol,raw.startsWith('\uFEFF'))
        }
    }
}

enum class Extra { Cpp, Snap, Split }
enum class SplitEdge(val stacked:Boolean,val first:Boolean) {
    Left(false,true), Right(false,false), Top(true,true), Bottom(true,false)
}
enum class Drawer { Files, Bookmarks, Symbols }
enum class Bottom { Output, Terminal, Problems, Find }

class Workspace(project: File,val data: File,val scope: CoroutineScope,val parent: Component?=null) {
    val prefs = Options(data)
    var dir by mutableStateOf(project)
    val tabs = mutableStateListOf<Document>()
    val floating = mutableStateListOf<Document>()
    var doc by mutableStateOf<Document?>(null)
    var secondaryTab by mutableStateOf<EditorTab?>(null)
        private set
    val secondary get()=secondaryTab as? Document
    var splitEdge by mutableStateOf(SplitEdge.Right)
        private set
    var focused by mutableStateOf<Document?>(null)
    val active:Document? get()=if(extra==Extra.Split && focused===secondary && secondary!=null) secondary else doc
    var extra by mutableStateOf<Extra?>(null)
    var drawer by mutableStateOf<Drawer?>(Drawer.Files)
    var bottom by mutableStateOf<Bottom?>(null)
    var settings by mutableStateOf(false)
    var settingsState by mutableStateOf<SettingsState?>(null)
        private set
    val settingsOpen get()=settingsState!=null
    val settingsInSide get()=extra==Extra.Split && secondaryTab===SettingsTab
    val settingsInMain get()=settings && !settingsInSide
    val canSplit get()=tabs.size>1 || settingsOpen && tabs.isNotEmpty()
    var taskPanel by mutableStateOf(false)
    var lastTask by mutableStateOf("")
    var foundCount by mutableStateOf(0)
    var projectFocus by mutableStateOf(0)
    var projectQuery by mutableStateOf("")
    var finder by mutableStateOf(false)
    var search by mutableStateOf(false)
    var needle by mutableStateOf("")
    var replace by mutableStateOf(false)
    var status by mutableStateOf("")
    var refresh by mutableStateOf(0)
    var menu by mutableStateOf(false)
    val output = Console(scope)
    val terminal = Console(scope)
    private val servers=mutableMapOf<String,LanguageService>()
    fun service(d:Document)=servers.getOrPut(d.language) { LanguageService(scope,prefs,d.language) }
    fun stopServices() { servers.values.forEach { it.close() } }
    private var count=0
    val session get() = data.resolve("session.json")
    fun choose(folder: Boolean=false, save: Boolean=false, title: String="Open"): File? {
        val chooser = JFileChooser(dir).apply {
            dialogTitle=title
            if (folder) fileSelectionMode=JFileChooser.DIRECTORIES_ONLY
            if (save && active!=null) selectedFile=active!!.path ?: dir.resolve(active!!.name)
        }
        val result = if(save) chooser.showSaveDialog(parent) else chooser.showOpenDialog(parent)
        return if(result==JFileChooser.APPROVE_OPTION) chooser.selectedFile.canonicalFile else null
    }
    fun show(d: Document) {
        taskPanel=false
        if (secondary===d) secondaryTab=doc
        focused=d
        doc=d
        settings=false
        if (!d.isLumen && extra==Extra.Cpp) extra=null
        d.focus++
    }
    fun newFile() {
        val d = Document(null,"Untitled "+(++count)+".lm","")
        tabs.add(d)
        show(d)
    }
    fun open(file: File, line: Int?=null, col: Int=0) {
        try {
            val f=file.canonicalFile
            val d=tabs.find { it.path==f } ?: Document.read(f).also { tabs.add(it) }
            show(d)
            if(line!=null) d.goto(line,col)
            finder=false
        } catch(e: Exception) { status="Cannot open "+file.name+" · "+e.message }
    }
    fun pickDir() {
        val f=choose(true,title="Open project") ?: return
        if (!tabs.toList().all { confirm(it) }) return
        stopServices()
        output.stop()
        terminal.stop()
        bottom=null
        tabs.clear()
        floating.clear()
        doc=null
        dir=f
        extra=null
        secondaryTab=null
        drawer=Drawer.Files
        settings=false
        refresh++
    }
    fun save(d: Document, saveAs: Boolean=false, auto: Boolean=false): Boolean {
        return try {
            val f = (if (saveAs || d.path==null) choose(save=true,title="Save as") else d.path) ?: return false
            require(tabs.none { it!==d && it.path==f }) { "This file is open in another tab." }
            val changed = f==d.path && (!f.exists() || f.readText()!=d.content(d.saved))
            if (changed || (f!=d.path && f.exists())) {
                if (auto) {
                    status=d.name+" changed on disk · autosave skipped"
                    return false
                }
                if(JOptionPane.showConfirmDialog(parent,"Replace the current contents of "+f.name+" on disk?",
                    "Save",JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return false
            }
            writeAtomic(f,d.content(d.text))
            if(d.path!=f) service(d).forget(d)
            d.path=f
            d.saved=d.text
            refresh++
            status="Saved "+f.name
            true
        } catch(e: Exception) { status="Save failed · "+e.message; false }
    }
    fun confirm(d: Document): Boolean {
        if (!d.dirty) return true
        return when(JOptionPane.showConfirmDialog(parent,"Save changes to "+d.name+"?", "Solar", JOptionPane.YES_NO_CANCEL_OPTION)) {
            JOptionPane.YES_OPTION -> save(d)
            JOptionPane.NO_OPTION -> true
            else -> false
        }
    }
    fun closeTab(d: Document) {
        if (!confirm(d)) return
        val i=tabs.indexOf(d)
        tabs.remove(d)
        floating.remove(d)
        service(d).forget(d)
        if(secondary===d) closeSide()
        if(doc===d) {
            val remaining=tabs.filter { it!==secondary }
            doc=remaining.getOrNull(i.coerceAtMost(remaining.lastIndex)) ?: secondary
            if(doc===secondary) closeSide()
            else if(focused===d) focused=doc
        }
        if(doc==null) {
            extra=null
            secondaryTab=null
            if(settingsOpen) settingsTab()
        }
    }
    fun closeActive() {
        if(taskPanel) {taskPanel=false;return}
        if(settings) closeSettings() else active?.let { closeTab(it) }
    }
    fun settingsTab() {
        taskPanel=false
        if(!settingsOpen) settingsState=SettingsState(prefs)
        settings=true
        search=false
    }
    fun closeSettings() {
        if(settingsInSide) closeSide() else if(settings) doc?.focus++
        settings=false
        settingsState=null
    }
    fun toggle(d: Drawer) { drawer=if(drawer==d) null else d }
    fun toggle(b: Bottom) {
        bottom=if(bottom==b) null else b
        if(bottom==Bottom.Terminal && !terminal.running) terminal.start(listOf("cmd.exe","/D","/Q"),dir)
    }
    fun closeSide() {
        if(settingsInSide) settings=false
        extra=null
        secondaryTab=null
        focused=doc
        doc?.focus++
    }
    fun dropTab(tab:EditorTab,edge:SplitEdge,merge:Boolean=false) {
        if(tab is Document && tab !in tabs || tab===SettingsTab && !settingsOpen) return
        if(merge) {
            closeSide()
            if(tab is Document) show(tab) else settingsTab()
            return
        }
        if(!canSplit) { status="Open another tab to split the editor";return }
        // Keep a real document in the main editor, even when the file is dragged
        // away from Settings. The edge determines the visual order of the panes.
        val moveFileAlone=tab is Document && tabs.size==1
        val side=if(moveFileAlone) SettingsTab else tab
        val primary=doc?.takeUnless { it===side } ?: secondary?.takeUnless { it===side }
            ?: tabs.lastOrNull { it!==side } ?: return
        taskPanel=false
        search=false
        doc=primary
        secondaryTab=side
        splitEdge=if(moveFileAlone) when(edge) {
            SplitEdge.Right -> SplitEdge.Left
            SplitEdge.Left -> SplitEdge.Right
            SplitEdge.Top -> SplitEdge.Bottom
            SplitEdge.Bottom -> SplitEdge.Top
        } else edge
        extra=Extra.Split
        settings=tab===SettingsTab
        focused=tab as? Document
        if(tab is Document) tab.focus++
    }
    fun preview(p: Extra) {
        val d=active ?: return
        taskPanel=false
        if(d!==doc) show(d)
        if(p==Extra.Cpp && !d.isLumen) { status="Select a Lumen source file"; return }
        if(p==Extra.Split) {
            if(settings || (tabs.size==1 && settingsOpen)) {
                dropTab(SettingsTab,SplitEdge.Right)
                return
            }
            secondaryTab=tabs.lastOrNull { it!==d }
            if(secondary==null) { status="Open another tab to split the editor"; return }
        } else secondaryTab=null
        splitEdge=SplitEdge.Right
        extra=p
        settings=false
    }
    fun run(mode: String="-r") {
        val d=active ?: return
        if (output.running) return
        if (!d.isLumen && (mode!="-r" || d.language!="python")) {taskPanel=true;settings=false;return}
        if ((d.path==null || d.dirty) && !save(d)) return
        val file=d.path!!
        if(d.language=="python") {
            bottom=Bottom.Output
            output.start(listOf(prefs.python,"-u",file.path),dir)
            return
        }
        val cmd=mutableListOf(prefs.compiler,"-f",file.path)
        if(mode.isNotEmpty()) cmd+=mode
        if(mode=="-build") {
            val dest=data.resolve("bin").apply { mkdirs() }
            cmd+=listOf("-o",dest.resolve(file.nameWithoutExtension+".exe").path)
        }
        bottom=Bottom.Output
        output.start(cmd,dir)
    }
    fun find(text: String,back: Boolean=false) {
        val d=doc ?: return
        if(text.isEmpty()) return
        val s=d.value.selection
        val i=if(back) d.text.lastIndexOf(text,s.min-1,true).let { if(it<0) d.text.lastIndexOf(text,ignoreCase=true) else it }
              else d.text.indexOf(text,s.max,true).let { if(it<0) d.text.indexOf(text,ignoreCase=true) else it }
        if(i>=0) d.jump(i,i+text.length) else status="No matches"
    }
    fun restore() {
        val state=json(session)
        if (state.str("root")==dir.path) {
            for (record in state.array("files")) {
                val r=record.asJsonObject
                val f=File(r.str("path"))
                if (!f.isFile) continue
                open(f)
                val d=tabs.find { it.path==f } ?: continue
                d.jump(r.num("at"))
                d.bookmarks.addAll(r.array("marks").map { it.asInt }.filter { it in d.offsets.indices })
            }
            tabs.find { it.path?.path==state.str("active") }?.let(::show)
        } else if(dir==home && dir.resolve("all_in_one.lm").isFile) open(dir.resolve("all_in_one.lm"))
    }
    fun persist() {
        prefs.save()
        val files=tabs.filter { it.path!=null }.map { mapOf("path" to it.path!!.path,"at" to it.value.selection.end,"marks" to it.bookmarks.toList()) }
        writeAtomic(session,gson.toJson(mapOf("files" to files,"root" to dir.path,"active" to doc?.path?.path)))
    }
    fun dispose() { output.stop();terminal.stop();stopServices() }
}
