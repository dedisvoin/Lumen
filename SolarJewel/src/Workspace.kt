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

data class HoverColors(val background:Color,val border:Color,val text:Color)

class Palette(private val src: JsonObject) {
    val name = src.str("name", "Solar")
    val dark = src.flag("dark", true)
    private fun color(v: String, fallback: Color): Color {
        val hex = v.removePrefix("#")
        return if (hex.length == 6) hex.toLongOrNull(16)?.let { Color(it or 0xff000000L) } ?: fallback else fallback
    }
    private fun get(k: String, default: Color) = color(src.obj("colors").str(k), default)
    val bg = get("editor_background",get("background",if(dark) Color(0xff191b20) else Color.White))
    private val ink = get("foreground",if(dark) Color(0xffdddfe5) else Color(0xff24262A))
    private val highlight = get("accent",Color(0xff87aefa))
    val toolWindow = get("toolwindow.background",ink.copy(if(dark) .034f else .038f).compositeOver(bg))
    private val menu = get("menu_background",ink.copy(.075f).compositeOver(bg))
    val panel = get("popup.background",if(contrast(menu,bg)<1.07f) ink.copy(.075f).compositeOver(bg) else menu)
    val title = get("window.background",get("title_bar_background",menu))
    val tab = get("tab.active",highlight.copy(.12f).compositeOver(toolWindow))
    val inactiveTab = get("tab.inactive",ink.copy(.058f).compositeOver(toolWindow))
    private val surfaces=listOf(bg,panel,toolWindow,tab,inactiveTab)
    private fun contrast(a:Color,b:Color):Float {
        val x=a.luminance()+.05f
        val y=b.luminance()+.05f
        return maxOf(x,y)/minOf(x,y)
    }
    // Older schemes supply very faint gutter labels and borders. Derive readable UI colors.
    private fun readable(color:Color,minimum:Float):Color {
        var result=color
        val target=if(dark) Color.White else Color.Black
        repeat(24) {
            if(surfaces.all { contrast(result,it)>=minimum }) return result
            result=target.copy(.06f).compositeOver(result)
        }
        return result
    }
    val fg = readable(ink,5f)
    val muted = readable(get("text.secondary",get("margin_foreground",fg.copy(.65f).compositeOver(bg))),4.5f)
    val line = readable(get("border.subtle",get("border",fg.copy(.16f).compositeOver(bg))),1.28f)
    val accent = readable(highlight,4.5f)
    val onAccent = if(contrast(accent,Color.White)>contrast(accent,Color.Black)) Color.White else Color.Black
    val active = get("caret_line", line)
    val selection = get("selection", active)
    val focusBorder = get("border.focused",accent.copy(.50f).compositeOver(toolWindow))
    val hover = fg.copy(.08f)
    val listHighlight = accent.copy(if(dark) .19f else .13f)
    val inlineCode = get("doc_inline_code_background",accent.copy(.14f).compositeOver(panel))
    val inlineHint = get("inline_hint_background",fg.copy(.09f).compositeOver(bg))
    val red = get("error", Color(0xffeb7176))
    val warn = get("warning", accent)
    private fun diagnosticHover(border:Color):HoverColors {
        val background=border.copy(if(dark) .42f else .17f).compositeOver(panel)
        val text=if(contrast(fg,background)>=4.5f) fg
            else if(contrast(Color.White,background)>contrast(Color.Black,background)) Color.White else Color.Black
        return HoverColors(background,border,text)
    }
    val plainHover = HoverColors(panel,line,fg)
    val errorHover = diagnosticHover(red)
    val warningHover = diagnosticHover(warn)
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

class Options(val data: File, defaults:Boolean=false, snapshot:JsonObject?=null, schemes:List<Palette>?=null) {
    private val saved = snapshot ?: if(defaults) JsonObject() else json(data.resolve("preferences.json"))
    private val values = if(defaults) JsonObject() else json(home.resolve("Solar/settings.json")).apply {
        saved.entrySet().forEach { (k,v) -> add(k,v) }
    }
    val themes = schemes ?: (listOf(jetBrainsDark) + home.resolve("Solar/themes").listFiles().orEmpty().filter { it.extension=="json" }
        .mapNotNull { runCatching { Palette(json(it)) }.getOrNull() })
        .sortedWith(compareByDescending<Palette> { it.dark }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    private val ui=saved.obj("newUI")
    val previousScheme=values.str("themes.current")
    var colors by mutableStateOf(themes.find { it.name==ui.str("scheme",previousScheme) } ?: jetBrainsDark)
    var font by mutableStateOf(ui.str("font",values.str("editor.code_font_family")).ifBlank { "JetBrains Mono" })
    var zoomGeneration by mutableIntStateOf(0)
        private set
    private var zoomedSize by mutableStateOf(ui.num("size",values.num("editor.code_font_size",11)+3).coerceIn(8,36))
    // Keep the same line spacing ratio across large tabs and restored sessions.
    var baseSize by mutableStateOf(ui.num("baseSize",zoomedSize).coerceIn(8,36))
        private set
    var size:Int
        get()=zoomedSize
        set(value) { baseSize=value.coerceIn(8,36);zoomedSize=baseSize;zoomGeneration++ }
    fun zoomBy(step:Int) { zoomedSize=(zoomedSize+step).coerceIn(8,36) }
    var spacing by mutableStateOf(ui.num("spacing",values.num("editor.line_spacing",2)+1).coerceIn(0,20))
    // Spacing is specified at the configured font size. Scale the entire line,
    // including the default leading, at the size used for text layout.
    fun codeLineHeight(fontSize:Int):Float = fontSize.toFloat() * (baseSize + 4 + spacing) / baseSize

    private fun ratio(key:String,default:Float)=ui.str(key).toFloatOrNull()?.takeIf { it in 0.05f..0.95f } ?: default
    var filesRatio=ratio("files",.255f)
    var toolsRatio=ratio("tools",.59f)
    var splitRatio=ratio("split",.56f)
    var stackedRatio=ratio("stacked",.5f)
    fun restoreAppearance() {
        colors=themes.find { it.name==previousScheme } ?: jetBrainsDark
        font=values.str("editor.code_font_family","JetBrains Mono")
        size=(values.num("editor.code_font_size",13)+3).coerceIn(8,36)
        spacing=(values.num("editor.line_spacing",4)+1).coerceIn(0,20)
    }
    var wheelZoom by mutableStateOf(ui.flag("wheelZoom",true))
    var zoomAll by mutableStateOf(ui.flag("zoomAll",true))
    var pinnedSetting by mutableStateOf(ui.str("pinnedSetting"))
    var tabSize by mutableStateOf(values.num("editor.tab_width",4).coerceIn(1,16))
    var lines by mutableStateOf(values.flag("editor.show_line_numbers",true))
    var wrap by mutableStateOf(values.flag("editor.word_wrap"))
    var indent by mutableStateOf(values.flag("editor.auto_indent",true))
    var autoPairs by mutableStateOf(values.flag("editor.auto_pairs",true))
    var completionDetails by mutableStateOf(ui.flag("completionDetails",true))
    var completionIcons by mutableStateOf(ui.flag("completionIcons",true))
    var sticky by mutableStateOf(ui.flag("sticky",true))
    var caretLine by mutableStateOf(values.flag("editor.highlight_caret_line",true))
    var lsp by mutableStateOf(values.flag("lsp.enabled",true))
    var autosave by mutableStateOf(values.flag("jewel.autosave",values.flag("autosave.enabled")))
    var uiFont by mutableStateOf(values.str("general.ui_font_family").ifBlank { "Segoe UI" })
    var uiSize by mutableStateOf(values.num("general.ui_font_size",10).coerceIn(8,20))
    var terminalSize by mutableStateOf(values.num("terminal.font_size",11).coerceIn(8,32))
    var eol by mutableStateOf(values.str("editor.eol_mode","lf"))
    var whitespace by mutableStateOf(values.flag("editor.show_whitespace"))
    var foldMargin by mutableStateOf(values.flag("editor.show_fold_margin",true))
    var foldOpen by mutableStateOf(values.str("editor.fold_on_open","off"))
    var underline by mutableStateOf(values.flag("editor.underline_preprocessor"))
    var trim by mutableStateOf(values.flag("editor.trim_trailing_whitespace"))
    var hideBars by mutableStateOf(values.flag("editor.scrollbar_auto_hide",true))
    var fadeBars by mutableStateOf(values.flag("editor.scrollbar_fade",true))
    var barDelay by mutableStateOf(values.num("editor.scrollbar_hide_delay",800).coerceIn(0,10000))
    var interval by mutableStateOf(values.num("autosave.interval",20).coerceIn(5,600))
    var saveOnBlur by mutableStateOf(values.flag("autosave.on_focus_lost",true))
    var spotlight by mutableStateOf(values.flag("view.spotlight"))
    var dimDark by mutableStateOf(values.num("view.spotlight_dark_alpha",160).coerceIn(0,255))
    var dimLight by mutableStateOf(values.num("view.spotlight_light_alpha",120).coerceIn(0,255))
    var keepTerminal by mutableStateOf(values.flag("view.spotlight_skip_terminal",true))
    var keepProblems by mutableStateOf(values.flag("view.spotlight_skip_diagnostics",true))
    var completionDocs by mutableStateOf(ui.flag("completionDocs",true))
    val servers=serverSpecs.associate { it.id to ServerOptions(it,values) }
    fun server(language:String)=servers.getValue(when(language) {
        "cpp","c" -> "clangd"
        "rust","lisp","python" -> language
        else -> "lumen"
    })
    var hints:Boolean
        get()=server("lumen").hints
        set(value){ server("lumen").hints=value }
    val python get()=server("python").runtime.ifBlank { "python" }
    fun serverCommand(language:String)=server(language).command()
    val shortcuts=mutableStateMapOf<String,String>().apply {
        for(binding in keymap) put(binding.id,this@Options.values.str("shortcuts."+binding.id,binding.keys))
    }
    fun keyLabel(id:String)=shortcuts.getValue(id)
    fun keyFor(keys:String)=keymap.firstOrNull { it.keys==keys }?.let { keyLabel(it.id) } ?: keys
    val compiler = System.getenv("LUMENC") ?: home.resolve("lumenc.exe").path
    internal fun snapshot():JsonObject {
        val appearance=mapOf("wheelZoom" to wheelZoom,"zoomAll" to zoomAll,"pinnedSetting" to pinnedSetting,
            "completionDetails" to completionDetails,"completionIcons" to completionIcons,
            "completionDocs" to completionDocs,"scheme" to colors.name,"font" to font,"size" to size,"baseSize" to baseSize,"spacing" to spacing,
            "sticky" to sticky,"files" to filesRatio,"tools" to toolsRatio,"split" to splitRatio,
            "stacked" to stackedRatio)
        val props = mapOf("newUI" to appearance,"editor.tab_width" to tabSize,
            "editor.auto_pairs" to autoPairs,
            "editor.show_line_numbers" to lines,"editor.auto_indent" to indent,"editor.word_wrap" to wrap,
            "editor.highlight_caret_line" to caretLine,  "lsp.enabled" to lsp,"jewel.autosave" to autosave,
            "general.ui_font_family" to uiFont,"general.ui_font_size" to uiSize,"terminal.font_size" to terminalSize,
            "editor.eol_mode" to eol,"editor.show_whitespace" to whitespace,"editor.show_fold_margin" to foldMargin,
            "editor.fold_on_open" to foldOpen,"editor.underline_preprocessor" to underline,
            "editor.trim_trailing_whitespace" to trim,"editor.scrollbar_auto_hide" to hideBars,
            "editor.scrollbar_fade" to fadeBars,"editor.scrollbar_hide_delay" to barDelay,
            "autosave.enabled" to autosave,"autosave.interval" to interval,"autosave.on_focus_lost" to saveOnBlur,
            "view.spotlight" to spotlight,"view.spotlight_dark_alpha" to dimDark,"view.spotlight_light_alpha" to dimLight,
            "view.spotlight_skip_terminal" to keepTerminal,"view.spotlight_skip_diagnostics" to keepProblems)
        val result=saved.deepCopy()
        gson.toJsonTree(props).asJsonObject.entrySet().forEach { (k,v) -> result.add(k,v) }
        shortcuts.forEach { (id,keys) -> result.addProperty("shortcuts."+id,keys) }
        servers.values.forEach { it.store(result) }
        return result
    }
    fun save() {
        writeAtomic(data.resolve("preferences.json"), gson.toJson(snapshot()))
    }
}

fun starts(s: String) = buildList { add(0); s.forEachIndexed { i,c -> if(c=='\n') add(i+1) } }.toIntArray()
fun IntArray.line(pos: Int) = binarySearch(pos).let { if (it>=0) it else (-it-2).coerceAtLeast(0) }

enum class HoverKind { Plain, Markdown, Warning, Error }
data class HoverTip(val text:String,val kind:HoverKind=HoverKind.Plain)

sealed interface EditorTab { val name:String }
object SettingsTab:EditorTab { override val name="Settings" }

class Document(file: File?, var label: String, initial: String, eol: String="\n", bom: Boolean=false):EditorTab {
    var eol by mutableStateOf(eol)
        private set
    var bom=bom
        private set
    private var mixedOriginal:String?=null
    @Volatile internal var diskGeneration=0
        private set
    internal fun diskText()=mixedOriginal ?: content(saved)
    internal fun savedToDisk() {
        mixedOriginal=null
        saved=text
        recovered=false
        edits.separate()
        diskGeneration++
    }
    internal fun reload(fresh:Document) {
        val old=value.selection
        edit(TextFieldValue(fresh.text,old),false)
        edits.clear()
        eol=fresh.eol
        bom=fresh.bom
        mixedOriginal=fresh.mixedOriginal
        saved=text
        diskGeneration++
    }
    var path by mutableStateOf(file,referentialEqualityPolicy())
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
    internal var recovered by mutableStateOf(false)
    val dirty get() = recovered || text != saved
    var revision by mutableStateOf(0)
    var offsets = starts(initial)
    val row get() = offsets.line(value.selection.end)
    val col get() = value.selection.end - offsets[row]
    var lispIssue by mutableStateOf<Problem?>(null)
    private var diagnostics by mutableStateOf(Analysis())
    var analysis:Analysis
        get()=lispIssue?.let {diagnostics.copy(issues=diagnostics.issues+it)} ?: diagnostics
        set(value) {diagnostics=value}
    var tip by mutableStateOf<HoverTip?>(null)
    var proposals by mutableStateOf(listOf<Suggestion>())
    var suggestAt by mutableStateOf(-1)
    var collapsed by mutableStateOf(setOf<Int>())
    var chosen by mutableStateOf(0)
    val bookmarks = mutableStateListOf<Int>()
    internal val view=EditorViewState()
    var focus by mutableStateOf(0)
    var reveal by mutableStateOf(0)
    private val edits=EditHistory()
    internal val syntax=SyntaxIndex()
    fun edit(input: TextFieldValue, history: Boolean=true,typing:Boolean=false) {
        val v=if(input.text===text) input else input.normalizedLines()
        if (value==v) return
        if (v.text != text) {
            val change=Change.between(text,v.text,minOf(value.selection.min,v.selection.min))
            if(history) edits.record(change,value.selection,v.selection,typing)
            val lines=change.update(offsets)
            if(bookmarks.isNotEmpty()) {
                val next=bookmarks.mapNotNull { offsets.getOrNull(it) }.map { lines.line(change.shift(it)) }.distinct()
                bookmarks.clear()
                bookmarks.addAll(next)
            }
            val previous=if(collapsed.isEmpty()) emptyMap() else syntax.get(text,offsets).folds
            syntax.update(v.text,offsets,lines,change)
            if(collapsed.isNotEmpty()) {
                val folds=syntax.get(v.text,lines).folds
                collapsed=collapsed.mapNotNull { brace ->
                    val end=previous[brace] ?: return@mapNotNull null
                    if(change.start in brace+1..end || change.end>brace && change.start<=brace) null
                    else change.shift(brace).takeIf { folds[it]==change.shift(end) }
                }.toSet()
            }
            diagnostics=if(isLumen && (diagnostics.marks.isNotEmpty() || diagnostics.hints.isNotEmpty() ||
                    diagnostics.issues.isNotEmpty()) && !(change.start==0 && change.end==text.length)) {
                diagnostics.afterEdit(change,offsets,lines,syntax.get(v.text,lines).marks)
            } else Analysis()
            offsets=lines
            revision++
            lispIssue=null
        } else edits.separate()
        value = v
        tip = null
        dismissCompletion()
    }
    fun history(back: Boolean) {
        val old=edits.move(text,back) ?: return
        edit(old,false)
        revealSelection()
        reveal++
    }
    fun replace(s: String, from: Int=value.selection.min, to: Int=value.selection.max) {
        val normalized=s.normalizedLines()
        edit(TextFieldValue(text.replaceRange(from,to,normalized),TextRange(from+normalized.length)))
        reveal++
    }
    fun jump(start: Int,end: Int=start) {
        edit(value.copy(selection=TextRange(start.coerceIn(0,text.length),end.coerceIn(0,text.length))))
        revealSelection()
        focus++
        reveal++
    }
    private fun revealSelection() {
        if(collapsed.isEmpty()) return
        val folds=syntax.get(text,offsets).folds
        collapsed=collapsed.filterTo(mutableSetOf()) { start ->
            val end=folds[start] ?: return@filterTo false
            value.selection.max<=start || value.selection.min>=end
        }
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
        edit(v,typing=true)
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
            val close=!folder && (end==text.length || text[end]=='\n' || text[end]=='"')
            if(close && text.getOrNull(end)=='"') end++
            dismissCompletion()
            replace(item.insert+if(close) "\"" else "",start,end)
            if(folder) suggestAt=value.selection.end
            return
        }
        if(replaceWord && selection.collapsed) {
            while(end<text.length && (text[end].isLetterOrDigit() || text[end]=='_')) end++
        }
        dismissCompletion()
        if(item.importEdits.isEmpty() || !applyEdits(item.importEdits+SourceEdit(start,end,item.insert),start))
            replace(item.insert,start,end)
    }
    companion object {
        fun read(f: File): Document = fromRaw(f,readRaw(f))
        internal fun readRaw(f:File):String {
            require(f.isFile && f.length() <= 8_388_608) { "Open a text file up to 8 MiB." }
            val raw = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(f.readBytes())).toString()
            require('\u0000' !in raw) { "Binary files cannot be edited." }
            return raw
        }
        internal fun fromRaw(f:File,raw:String):Document {
            val eol = if ("\r\n" in raw) "\r\n" else if ('\r' in raw) "\r" else "\n"
            val result=Document(f,f.name,raw.removePrefix("\uFEFF").normalizedLines(),eol,raw.startsWith('\uFEFF'))
            if(result.diskText()!=raw) result.mixedOriginal=raw
            return result
        }
    }
}

enum class Extra { Cpp, Snap }
enum class SplitEdge(val stacked:Boolean,val first:Boolean) {
    Left(false,true), Right(false,false), Top(true,true), Bottom(true,false)
}
enum class Drawer { Files, Bookmarks, Symbols }
enum class Bottom { Output, Terminal, Problems, Find }

class Workspace(project: File,val data: File,val scope: CoroutineScope,val parent: Component?=null) {
    internal var recovery by mutableStateOf(Recovery(this))
        private set
    var prefs by mutableStateOf(Options(data))
        private set
    var serverGeneration by mutableIntStateOf(0)
        private set
    fun restartServers() {
        stopServices()
        servers.clear()
        tabs.forEach { it.lispIssue=null;it.analysis=Analysis();it.dismissCompletion();it.tip=null }
        serverGeneration++
    }
    fun resetOptions() {
        prefs=Options(data,defaults=true)
        restartServers()
    }
    // Live preview must not write a file using save options that could still be cancelled.
    val autosaveEnabled get()=settingsState?.baseline?.flag("jewel.autosave") ?: prefs.autosave
    val autosaveInterval get()=settingsState?.baseline?.num("autosave.interval",20) ?: prefs.interval
    val autosaveOnBlur get()=settingsState?.baseline?.flag("autosave.on_focus_lost") ?: prefs.saveOnBlur
    fun autosaveFiles() {
        if(autosaveEnabled) for(tab in tabs.toList()) if(tab.dirty && tab.path!=null) save(tab,auto=true)
    }
    var dir by mutableStateOf(project)
    val tabs = mutableStateListOf<Document>()
    val floating = mutableStateListOf<Document>()
    var panes by mutableStateOf(EditorPanes())
        private set
    private var lastFile by mutableStateOf<Document?>(null)
    val doc:Document? get()=panes.current.selected as? Document ?: if(settings) lastFile else null
    val active get()=doc
    var extra by mutableStateOf<Extra?>(null)
    var drawer by mutableStateOf<Drawer?>(Drawer.Files)
    var bottom by mutableStateOf<Bottom?>(null)
    val settings get()=panes.current.selected===SettingsTab && !taskPanel
    var settingsState by mutableStateOf<SettingsState?>(null)
        private set
    val settingsOpen get()=settingsState!=null
    var bottomFocused by mutableStateOf(false)
    var newTask by mutableIntStateOf(0)
    var taskPanel by mutableStateOf(false)
    var lastTask by mutableStateOf("")
    var foundCount by mutableStateOf(0)
    internal var editingProjectName=false
    var projectFocus by mutableStateOf(0)
    var projectQuery by mutableStateOf("")
    var finder by mutableStateOf(false)
    var search by mutableStateOf(false)
    var needle by mutableStateOf("")
    var replace by mutableStateOf(false)
    var status by mutableStateOf("")
    var refresh by mutableStateOf(0)
    var menu by mutableStateOf(false)
    val output = Console(this)
    val terminal = TerminalTabs(this)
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
    fun focusGroup(group:TabGroup) {
        bottomFocused=false
        panes.focus(group)
        taskPanel=false
        terminal.focusTarget=group.selected as? TerminalSession
        val d=group.selected as? Document ?: return
        lastFile=d
        if(!d.isLumen && extra==Extra.Cpp) extra=null
    }
    fun focusEditor(d:Document) {
        val group=panes.owner(d) ?: return
        if(group.selected===d) focusGroup(group)
    }
    fun activateCurrent() {
        focusGroup(panes.current)
        when(val tab=panes.current.selected) {
            is Document -> tab.focus++
            is TerminalSession -> tab.focus()
            else -> Unit
        }
    }
    fun show(d:Document) {
        panes.place(d,panes.owner(d) ?: panes.current)
        activateCurrent()
    }
    fun newFile(group:TabGroup=panes.current) {
        val d=Document(null,"Untitled "+(++count)+".lm","",if(prefs.eol=="crlf") "\r\n" else "\n")
        tabs.add(d)
        panes.place(d,group)
        activateCurrent()
    }
    private fun loadFile(file:File):Document? = try {
        val f=file.canonicalFile
        tabs.find { it.path==f }?.also { refreshFile(it) } ?: Document.read(f).also { doc ->
            if(prefs.foldMargin && prefs.foldOpen!="off") {
                val folds=doc.syntax.get(doc.text,doc.offsets).folds
                doc.collapsed=if(prefs.foldOpen=="all") folds.keys.toSet() else buildSet {
                    var outerEnd=-1
                    for(start in folds.keys.sorted()) {
                        if(start<outerEnd) add(start) else outerEnd=folds.getValue(start)
                    }
                }
            }
            tabs.add(doc)
        }
    } catch(e:Exception) {
        status="Cannot open "+file.name+" · "+e.message
        null
    }
    fun open(file: File, line: Int?=null, col: Int=0) {
        val d=loadFile(file) ?: return
        show(d)
        if(line!=null) d.goto(line,col)
        finder=false
    }
    private data class Place(val doc:Document,val offset:Int)
    private val earlier=ArrayDeque<Place>()
    private val later=ArrayDeque<Place>()
    internal fun visitDefinition(from:Document,offset:Int,dest:Location) {
        val target=if(dest.file==null) from else loadFile(dest.file) ?: return
        earlier.addLast(Place(from,offset))
        if(earlier.size>100) earlier.removeFirst()
        later.clear()
        show(target)
        target.goto(dest.row,dest.col)
    }
    internal fun navigateHistory(back:Boolean):Boolean {
        val source=if(back) earlier else later
        val destination=if(back) later else earlier
        val origin=doc ?: return false
        val next=source.removeLastOrNull() ?: return false
        destination.addLast(Place(origin,origin.value.selection.end))
        show(next.doc)
        next.doc.jump(next.offset)
        return true
    }
    fun pickDir() {
        val f=choose(true,title="Open project") ?: return
        if (!tabs.toList().all { confirm(it) }) return
        recovery.finish()
        recovery=Recovery(this)
        stopServices()
        output.dispose()
        terminal.dispose()
        bottom=null
        tabs.clear()
        earlier.clear()
        later.clear()
        floating.clear()
        panes=EditorPanes()
        lastFile=null
        dir=f
        extra=null
        drawer=Drawer.Files
        settingsState=null
        taskPanel=false
        search=false
        refresh++
    }
    fun save(d: Document, saveAs: Boolean=false, auto: Boolean=false): Boolean {
        return try {
            val f = (if (saveAs || d.path==null) choose(save=true,title="Save as") else d.path) ?: return false
            require(tabs.none { it!==d && it.path==f }) { "This file is open in another tab." }
            val changed = f==d.path && (!f.exists() || f.readText()!=d.diskText())
            if (changed || (f!=d.path && f.exists())) {
                if (auto) {
                    status=d.name+" changed on disk · autosave skipped"
                    return false
                }
                if(JOptionPane.showConfirmDialog(parent,"Replace the current contents of "+f.name+" on disk?",
                    "Save",JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION) return false
            }
            val clean=if(settingsState?.baseline?.flag("editor.trim_trailing_whitespace") ?: prefs.trim) d.withoutTrailingSpaces() else d.value
            writeAtomic(f,d.content(clean.text))
            if(clean.text!=d.text) d.edit(clean)
            if(d.path!=f) service(d).forget(d)
            d.path=f
            d.savedToDisk()
            if(prefs.lsp && d.language in listOf("lumen","rust") && prefs.server(d.language).checkSave) {
                val root=dir
                scope.launch { service(d).didSave(d,root) }
            }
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
        val current=panes.current.selected===d
        tabs.remove(d)
        earlier.removeAll { it.doc===d }
        later.removeAll { it.doc===d }
        floating.remove(d)
        service(d).forget(d)
        panes.remove(d)
        if(lastFile===d) lastFile=tabs.lastOrNull()
        if(current) activateCurrent()
        if(tabs.isEmpty()) extra=null
    }
    fun closeActive() {
        if(taskPanel) {taskPanel=false;return}
        when(val tab=panes.current.selected) {
            is TerminalSession -> terminal.close(tab)
            is Document -> closeTab(tab)
            SettingsTab -> closeSettings()
            null -> unsplit(panes.current)
        }
    }
    fun settingsTab() {
        bottomFocused=false
        terminal.focusTarget=null
        if(!settingsOpen) settingsState=SettingsState(prefs)
        panes.place(SettingsTab,panes.owner(SettingsTab) ?: panes.current)
        taskPanel=false
        search=false
    }
    fun applySettings():Boolean {
        val state=settingsState ?: return false
        if(runCatching { prefs.save() }.onFailure { status="Cannot save settings · "+it.message }.isFailure) return false
        if(state.serverSnapshot!=prefs.serverSnapshot()) restartServers()
        state.serverSnapshot=prefs.serverSnapshot()
        state.baseline=prefs.snapshot()
        return true
    }
    fun closeSettings(cancel:Boolean=false) {
        val state=settingsState ?: return
        if(cancel) {
            val current=prefs
            if(state.baseline!=current.snapshot()) {
                prefs=Options(data,snapshot=state.baseline,schemes=current.themes).apply {
                    filesRatio=current.filesRatio
                    toolsRatio=current.toolsRatio
                    splitRatio=current.splitRatio
                    stackedRatio=current.stackedRatio
                }
                restartServers()
            }
        } else if(!applySettings()) return
        val current=settings
        panes.remove(SettingsTab)
        settingsState=null
        if(current) activateCurrent()
    }
    fun toggle(d: Drawer) { drawer=if(drawer==d) null else d }
    fun toggle(b: Bottom) {
        bottom=if(bottom==b) null else b
        when(bottom) {
            Bottom.Terminal -> terminal.selected?.focus() ?: terminal.open()
            Bottom.Output -> output.session?.focus()
            null -> if(!taskPanel) activateCurrent()
            else -> Unit
        }
    }
    fun closeSide() {
        extra=null
        activateCurrent()
    }
    fun splitRatio(edge:SplitEdge)=if(edge.stacked) prefs.stackedRatio else prefs.splitRatio
    fun split(group:TabGroup=panes.current,edge:SplitEdge=SplitEdge.Right) {
        if(!panes.contains(group) || group.items.isEmpty()) return
        if(group.items.size>1) dropTab(checkNotNull(group.selected),group,edge)
        else {
            search=false
            taskPanel=false
            panes.split(group,edge,splitRatio(edge))
        }
    }
    fun unsplit(group:TabGroup) {
        panes.merge(group)
        activateCurrent()
    }
    fun dropFile(file:File,group:TabGroup,edge:SplitEdge?) {
        if(!panes.contains(group)) return
        val d=loadFile(file) ?: return
        dropTab(d,group,edge)
    }
    fun dropTab(tab:EditorTab,group:TabGroup,edge:SplitEdge?) {
        if(tab is Document && tab !in tabs || tab===SettingsTab && !settingsOpen) return
        if(tab is TerminalSession && tab !in terminal.items) return
        if(!panes.contains(group)) return
        search=false
        panes.place(tab,group,edge,edge?.let(::splitRatio) ?: .5f)
        if(tab is TerminalSession) terminal.leaveDock(tab)
        activateCurrent()
    }
    fun preview(p:Extra) {
        val d=active ?: return
        if(p==Extra.Cpp && !d.isLumen) { status="Select a Lumen source file"; return }
        show(d)
        extra=p
    }
    fun run(mode: String="-r") {
        val d=active ?: (if(panes.current.selected is TerminalSession) lastFile else null) ?: return
        if (output.running) return
        if (!d.isLumen && (mode!="-r" || d.language!="python")) {taskPanel=true;return}
        if(!prepareRun(d)) return
        val file=d.path!!
        if(d.language=="python") {
            bottom=Bottom.Output
            output.start(listOf(prefs.python,"-u",file.path),file.name)
            return
        }
        val cmd=mutableListOf(prefs.compiler,"-f",file.path)
        if(mode.isNotEmpty()) cmd+=mode
        if(mode=="-build") {
            val dest=data.resolve("bin").apply { mkdirs() }
            cmd+=listOf("-o",dest.resolve(file.nameWithoutExtension+".exe").path)
        }
        bottom=Bottom.Output
        output.start(cmd,if(mode=="-r") file.name else null)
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
            panes.restore(state.obj("layout"),tabs)
            tabs.find { it.path?.path==state.str("active") }?.let(::show) ?: activateCurrent()
        } else if(dir==home && dir.resolve("all_in_one.lm").isFile) open(dir.resolve("all_in_one.lm"))
    }
    fun persist() {
        prefs.save()
        val files=tabs.filter { it.path!=null }.map { mapOf("path" to it.path!!.path,"at" to it.value.selection.end,"marks" to it.bookmarks.toList()) }
        writeAtomic(session,gson.toJson(mapOf("files" to files,"root" to dir.path,"active" to doc?.path?.path,
            "layout" to panes.layout())))
    }
    fun dispose() { output.dispose();terminal.dispose();stopServices() }
}
