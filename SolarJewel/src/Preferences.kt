@file:Suppress("DEPRECATION","DEPRECATION_ERROR")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class,androidx.compose.foundation.ExperimentalFoundationApi::class)
package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import org.jetbrains.jewel.ui.component.Checkbox
import org.jetbrains.jewel.ui.component.RadioButton
import org.jetbrains.jewel.ui.component.TextField
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.TextRange
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import com.google.gson.JsonObject
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.TextArea
import kotlinx.coroutines.*
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.OutlinedButton

private val sample="""#macro ptr_to(T) { *T }

struct Point {
    strict let x: i64;
    strict let y: i64;
}

fn sum(a: i64, b: i64) -> auto : ret a + b;
let result = sum(10, 20);
outln "Result: ", result;"""

private const val APPEARANCE="Appearance & Behavior"
private const val EDITOR="Editor"
private const val LANGUAGES="Languages"

private enum class Page(val label:String,val parent:String="",val server:String?=null) {
    Appearance("Appearance",APPEARANCE),
    Saving("Files & Saving",APPEARANCE),
    Spotlight("Spotlight",APPEARANCE),
    Keys("Keymap"),
    General("General",EDITOR),
    Editing("Code Editing",EDITOR),
    Font("Font",EDITOR),
    Themes("Color Scheme",EDITOR),
    Folding("Code Folding",EDITOR),
    Completion("Code Completion",EDITOR),
    Lumen("Lumen",LANGUAGES,"lumen"),
    Cpp("C/C++",LANGUAGES,"clangd"),
    Python("Python",LANGUAGES,"python"),
    Rust("Rust",LANGUAGES,"rust"),
    Lisp("Common Lisp",LANGUAGES,"lisp"),
    Languages("Language Servers",LANGUAGES),
    Terminal("Terminal","Tools"),
    About("About");

    val path get()=if(parent.isBlank()) label else "$parent  ›  $label"
}
private val categories=Page.entries.groupBy { it.parent.ifEmpty { it.label } }

fun Options.serverSnapshot()=com.google.gson.JsonObject().also { obj ->
    servers.values.forEach { it.store(obj) }
    obj.addProperty("lsp.enabled",lsp)
}

class SettingsState(opts:Options) {
    private val initial=when(opts.pinnedSetting) {
        "Hints","Inspections" -> Page.Lumen
        else -> Page.entries.firstOrNull { it.name==opts.pinnedSetting } ?: Page.General
    }
    internal var page by mutableStateOf(initial.name)
    var filter by mutableStateOf("")
    var recording by mutableStateOf<String?>(null)
    var keyError by mutableStateOf<String?>(null)
    var focusSearch by mutableIntStateOf(0)
    var serverSnapshot=opts.serverSnapshot()
    var baseline by mutableStateOf(opts.snapshot())
    val scrolls=mutableMapOf<String,ScrollState>()
    val list=LazyListState(opts.themes.indexOf(opts.colors).coerceAtLeast(0))
    val treeScroll=ScrollState(0)
    val expanded=mutableStateListOf(EDITOR,LANGUAGES).also { if(initial.parent.isNotEmpty() && initial.parent !in it) it.add(initial.parent) }
    private val back=mutableStateListOf<String>()
    private val forward=mutableStateListOf<String>()
    val canBack get()=back.isNotEmpty()
    val canForward get()=forward.isNotEmpty()
    internal fun go(name:String,remember:Boolean=true) {
        if(remember && name!=page) {
            back.add(page)
            forward.clear()
        }
        val parent=Page.valueOf(name).parent
        if(parent.isNotEmpty() && parent !in expanded) expanded.add(parent)
        page=name
        filter=""
        recording=null
    }
    fun travel(previous:Boolean) {
        val history=if(previous) back else forward
        if(history.isEmpty()) return
        (if(previous) forward else back).add(page)
        go(history.removeAt(history.lastIndex),false)
    }
}

private val compactForm=compositionLocalOf { false }

@Composable private fun Notice(text:String,color:Color=palette.muted) {
    Text(text,color=color,fontSize=(LocalUiSize.current-1).sp,lineHeight=(LocalUiSize.current+4).sp)
}

@Composable private fun Choice(value:String,choices:Map<String,String>,change:(String)->Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick={open=true}) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                Txt(choices[value] ?: value,Modifier.widthIn(max=190.dp))
                IconLine(Glyph.Down,palette.muted,12)
            }
        }
        if(open) MenuList({open=false}) {
            for((id,label) in choices) selectableItem(selected=value==id,onClick={open=false;change(id)}) {Text(label)}
        }
    }
}

@Composable private fun SettingRow(name:String,note:String="",control:@Composable ()->Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical=2.dp)) {
        if(compactForm.current) {
            Text(name,color=palette.fg,modifier=Modifier.padding(bottom=4.dp))
            control()
        } else Row(Modifier.fillMaxWidth().heightIn(min=27.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Box(Modifier.widthIn(max=206.dp)) {Text(name+":",color=palette.fg)}
            control()
        }
        if(note.isNotEmpty()) Notice(note)
    }
}

@Composable private fun Toggle(name:String,checked:Boolean,note:String="",enabled:Boolean=true,set:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=24.dp).clickable(enabled=enabled) {set(!checked)}.padding(vertical=2.dp),
        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Checkbox(checked,onCheckedChange=set,enabled=enabled,modifier=Modifier.testTag("option:"+name))
        Column {
            Text(name,color=if(enabled) palette.fg else palette.muted)
            if(note.isNotBlank()) Notice(note)
        }
    }
}

@Composable private fun NumberField(name:String,value:Int,range:IntRange,unit:String,step:Int,change:(Int)->Unit) {
    var raw by remember { mutableStateOf(value.toString()) }
    LaunchedEffect(value) { raw=value.toString() }
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
        Field(raw,"",Modifier.width(if(range.last>999) 78.dp else 62.dp).testTag("number:"+name)
            .onPreviewKeyEvent {
                if(it.type!=KeyEventType.KeyDown || it.key !in listOf(Key.DirectionUp,Key.DirectionDown)) false
                else {
                    val updated=(value+if(it.key==Key.DirectionUp) step else -step).coerceIn(range)
                    raw=updated.toString()
                    change(updated)
                    true
                }
            }.onFocusChanged {
            if(!it.hasFocus) {
                val n=raw.toIntOrNull()?.coerceIn(range) ?: value
                if(n!=value) change(n)
                raw=n.toString()
            }
        }) {
            if(it.length<=5 && it.all(Char::isDigit)) {
                raw=it
                it.toIntOrNull()?.takeIf { n -> n in range }?.let(change)
            }
        }
        if(unit.isNotEmpty()) Txt(unit,c=palette.muted,size=12)
    }
}

@Composable private fun FontControl(value:String,set:(String)->Unit) {
    var open by remember { mutableStateOf(false) }
    var fonts by remember { mutableStateOf(listOf("JetBrains Mono","Consolas","Fira Code","Segoe UI")) }
    LaunchedEffect(Unit) {
        fonts=withContext(Dispatchers.IO) {
            (fonts+java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames).distinct()
        }
    }
    Box {
        Row(Modifier.width(220.dp),verticalAlignment=Alignment.CenterVertically) {
            Field(value,"Font family",Modifier.weight(1f),set)
            Tool(Glyph.Down,"Choose font") {open=true}
        }
        if(open) MenuList({open=false}) {
            val matches=if(value in fonts) fonts else fonts.filter { it.contains(value,true) }
            for(font in matches.ifEmpty { fonts }) {
                selectableItem(selected=font==value,onClick={open=false;set(font)}) {Text(font)}
            }
        }
    }
}

@Composable private fun PathControl(w:Workspace,label:String,value:String,hint:String,change:(String)->Unit) {
    Text(label,color=palette.fg,modifier=Modifier.padding(top=4.dp,bottom=2.dp))
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        Field(value,hint,Modifier.weight(1f),change)
        Tool(Glyph.Folder,"Browse "+label){ w.choose(title=label)?.let {change(it.path)} }
    }
}

@Composable private fun Preview(opts:Options,full:Boolean) {
    val p=palette
    val code=if(full) sample else "fn sum(a: i64, b: i64) -> auto : ret a + b;\nlet result = sum(10, 20);\noutln result;"
    Row(Modifier.fillMaxWidth().padding(vertical=10.dp).clip(Ui.controlShape).background(p.toolWindow)
        .border(1.dp,p.line,Ui.controlShape).horizontalScroll(rememberScrollState()).padding(14.dp,12.dp),
        horizontalArrangement=Arrangement.spacedBy(16.dp)) {
        val line=opts.codeLineHeight(opts.size).sp
        if(opts.lines) Text((1..code.lines().size).joinToString("\n"),color=p.muted,fontFamily=codeFont,
            fontSize=opts.size.sp,lineHeight=line,textAlign=androidx.compose.ui.text.style.TextAlign.End)
        Text(remember(p,code) { colored(code,p) },color=p.fg,fontFamily=codeFont,fontSize=opts.size.sp,lineHeight=line)
    }
}

@Composable private fun Themes(opts:Options,state:SettingsState,filter:String) {
    val p=palette
    val choices=opts.themes.filter { it.name.contains(filter,true) }
    if(choices.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(bottom=6.dp),verticalAlignment=Alignment.CenterVertically) {
        Txt(p.name,Modifier.weight(1f),p.accent,15,true)
        if(opts.previousScheme.isNotBlank() && !compactForm.current) {
            OutlinedButton(onClick={opts.restoreAppearance()}) { Text("Restore Solar appearance") }
        }
    }
    val list=if(filter.isEmpty()) state.list else key(filter) { rememberLazyListState() }
    val darkCount=choices.count { it.dark }
    if(darkCount in 1 until choices.size) {
        val scope=rememberCoroutineScope()
        Row(Modifier.fillMaxWidth().padding(bottom=4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            for(dark in listOf(true,false)) {
                val label=if(dark) "Dark" else "Light"
                val count=if(dark) darkCount else choices.size-darkCount
                Txt("$label ($count)",Modifier.testTag("themes-"+label).clip(Ui.controlShape)
                    .pick { scope.launch { list.scrollToItem(if(dark) 0 else darkCount) } }
                    .padding(horizontal=8.dp,vertical=4.dp),p.accent)
            }
        }
    }
    Box(Modifier.fillMaxWidth().heightIn(max=214.dp)) {
        LazyColumn(state=list,modifier=Modifier.padding(end=10.dp),verticalArrangement=Arrangement.spacedBy(2.dp)) {
            itemsIndexed(choices) { index,scheme ->
                if(index==darkCount && index>0) HRule()
                Row(Modifier.fillMaxWidth().height(34.dp).clip(Ui.controlShape)
                    .pick(p==scheme) {opts.colors=scheme}.padding(horizontal=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.clip(RoundedCornerShape(4.dp)).background(scheme.bg).padding(6.dp),
                        horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        for(c in listOf(scheme.accent,scheme.style("keyword"),scheme.style("string"),scheme.green))
                            Box(Modifier.size(8.dp).background(c,CircleShape))
                    }
                    Txt(scheme.name,Modifier.weight(1f),if(p==scheme)p.accent else p.fg)
                    if(p==scheme) IconLine(Glyph.Check,p.accent)
                }
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(list),Modifier.align(Alignment.TopEnd).height(minOf(214,choices.size*36).dp))
    }
    Preview(opts,true)
}

private class Form(val page:Page,val query:String) {
    val rows=mutableListOf<Triple<String,String,@Composable ()->Unit>>()
    private var group=""
    fun group(title:String) {group=title}
    fun item(name:String,content:@Composable ()->Unit) {
        val path=page.path+" "+group+" "+name
        if(query.split(' ').all { path.contains(it,true) }) rows.add(Triple(group,name,content))
    }
    fun flag(name:String,value:Boolean,note:String="",change:(Boolean)->Unit) =
        item(name+" "+note) { Toggle(name,value,note,set=change) }
    fun number(name:String,value:Int,range:IntRange,unit:String="",step:Int=1,change:(Int)->Unit) =
        item(name) { SettingRow(name) {NumberField(name,value,range,unit,step,change)} }
    fun choice(name:String,value:String,items:Map<String,String>,change:(String)->Unit) =
        item(name+" "+items.values.joinToString(" ")) { SettingRow(name) {Choice(value,items,change)} }
}
private fun Form.controls(w:Workspace,state:SettingsState) {
    val o=w.prefs
    when(page) {
        Page.Font -> {
            group("Font")
            item("Code font family") { SettingRow("Code font") {FontControl(o.font){o.font=it}} }
            number("Font size",o.size,8..36,"sp") {o.size=it}
            number("Line spacing",o.spacing,0..20,"sp") {o.spacing=it}
            if(query.isEmpty()) item("Preview") { Preview(o,true) }
        }
        Page.Editing -> {
            group("Indentation")
            number("Tab width",o.tabSize,1..16,"spaces"){o.tabSize=it}
            flag("Automatic indentation",o.indent){o.indent=it}
            group("Smart Keys")
            flag("Auto-close brackets and quotes",o.autoPairs){o.autoPairs=it}
            group("Highlighting")
            flag("Show whitespace",o.whitespace,"Mark spaces and tabs in the code area."){o.whitespace=it}
            flag("Highlight current line",o.caretLine){o.caretLine=it}
        }
        Page.General -> {
            group("Mouse Control")
            item("Change font size with Ctrl+Mouse Wheel zoom active editor all editors") {
                Toggle("Change font size with Ctrl+Mouse Wheel in:",o.wheelZoom) {o.wheelZoom=it}
                val options:@Composable ()->Unit={
                    for(all in listOf(false,true)) {
                        val select={o.zoomAll=all}
                        Row(Modifier.selectable(o.zoomAll==all,enabled=o.wheelZoom,onClick=select).padding(vertical=4.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            RadioButton(o.zoomAll==all,select,enabled=o.wheelZoom)
                            Text(if(all) "All editors" else "Active editor",
                                color=if(o.wheelZoom) palette.fg else palette.muted.copy(.65f))
                        }
                    }
                }
                if(compactForm.current) Column(Modifier.padding(start=23.dp)) {options()}
                else Row(Modifier.padding(start=23.dp),horizontalArrangement=Arrangement.spacedBy(18.dp)) {options()}
            }
            group("Soft Wraps")
            flag("Wrap long lines",o.wrap,"Fit lines to the editor width without changing the file."){o.wrap=it}
            group("Gutter")
            flag("Show line numbers",o.lines){o.lines=it}
            flag("Keep enclosing block visible",o.sticky){o.sticky=it}
            group("Scrolling")
            flag("Hide idle scrollbars",o.hideBars){o.hideBars=it}
            item("Fade out smoothly") {Toggle("Fade out smoothly",o.fadeBars,enabled=o.hideBars){o.fadeBars=it}}
            number("Scrollbar hide delay",o.barDelay,0..10000,"ms",100){o.barDelay=it}
        }
        Page.Folding -> {
            group("Code Folding")
            flag("Show folding controls",o.foldMargin){o.foldMargin=it}
            choice("Fold on open",o.foldOpen,mapOf("off" to "Off","level1" to "Nested blocks","all" to "All blocks")) {
                o.foldOpen=it
                if(it!="off") o.foldMargin=true
            }
        }
        Page.Completion -> {
            group("Suggestions")
            flag("Show icons",o.completionIcons){o.completionIcons=it}
            flag("Show signatures and details",o.completionDetails){o.completionDetails=it}
            flag("Show documentation beside suggestions",o.completionDocs){o.completionDocs=it}
        }
        Page.Appearance -> {
            group("Interface")
            item("UI font family") {SettingRow("Interface font"){FontControl(o.uiFont){o.uiFont=it}}}
            number("UI font size",o.uiSize,8..20,"pt"){o.uiSize=it}
            item("Color theme") {SettingRow("Color theme"){OutlinedButton(onClick={state.go(Page.Themes.name)}){Text(o.colors.name)}}}
        }
        Page.Spotlight -> {
            group("Inactive Panes")
            flag("Dim inactive panes",o.spotlight,"Keep the focused editor in full contrast."){o.spotlight=it}
            number("Dark theme opacity",o.dimDark,0..255,"/ 255",5){o.dimDark=it}
            number("Light theme opacity",o.dimLight,0..255,"/ 255",5){o.dimLight=it}
            flag("Keep terminals bright",o.keepTerminal){o.keepTerminal=it}
            flag("Keep Problems bright",o.keepProblems){o.keepProblems=it}
        }
        Page.Saving -> {
            group("File format")
            choice("New file line endings",o.eol,mapOf("lf" to "LF · Unix","crlf" to "CRLF · Windows")){o.eol=it}
            flag("Trim trailing whitespace on save",o.trim){o.trim=it}
            group("Autosave")
            flag("Save modified files automatically",o.autosave,"Only files with a path are saved. External changes are never overwritten."){o.autosave=it}
            number("Save interval",o.interval,5..600,"sec",5){o.interval=it}
            flag("Also save when the app loses focus",o.saveOnBlur){o.saveOnBlur=it}
        }
        Page.Terminal -> {
            group("Terminal & run output")
            number("Terminal font size",o.terminalSize,8..32,"pt"){o.terminalSize=it}
            item("Font family") {
                SettingRow("Shared code font","Change the font family in Editor.") {
                    OutlinedButton(onClick={state.go(Page.Font.name)}) {Text(o.font)}
                }
                Text("PS > lumenc -r -f main.lm\nHello, Lumen!",Modifier.fillMaxWidth().padding(top=10.dp)
                    .clip(Ui.controlShape).background(palette.toolWindow).padding(14.dp),
                    fontFamily=codeFont,fontSize=o.terminalSize.sp,color=palette.fg,lineHeight=(o.terminalSize+5).sp)
            }
        }
        Page.Themes -> {
            val filter=if("color themes".contains(query,true) || page.path.contains(query,true)) "" else query
            if(o.themes.any { it.name.contains(filter,true) }) rows.add(Triple("","Themes") { Themes(o,state,filter) })
        }
        Page.Languages -> {
            group("Analysis")
            flag("Enable language servers",o.lsp,"Diagnostics, code completion and navigation.") {
                o.lsp=it;w.restartServers()
            }
            item("Restart LSP servers") {
                SettingRow("Server configuration","Apply changes to restart affected servers.") {
                    OutlinedButton(onClick={
                        w.restartServers()
                        state.serverSnapshot=o.serverSnapshot()
                        w.status="Language services reset"
                    }) {Text("Restart servers")}
                }
            }
        }
        Page.Lumen,Page.Cpp,Page.Python,Page.Rust,Page.Lisp -> {
            val id=checkNotNull(page.server)
            val s=o.servers.getValue(id)
            group("Editor")
            flag("Inline diagnostics (ErrorLens)",s.lens){s.lens=it}
            if(id!="lisp") flag("Inlay hints",s.hints){s.hints=it}
            flag("Hover documentation",s.hover){s.hover=it}
            if(id=="clangd") flag("Underline preprocessor directives",o.underline){o.underline=it}
            if(id=="clangd" || id=="python") flag("Auto-import on completion",s.imports){s.imports=it}

            group("Analysis")
            when(id) {
                "clangd" -> choice("Fallback C++ standard",s.standard,mapOf("" to "Automatic")+
                    listOf("c++98","c++03","c++11","c++14","c++17","c++20","c++23","c++26","gnu++17","gnu++20","gnu++23").associateWith {it}) {s.standard=it}
                "python" -> choice("Type checking",s.typeCheck,listOf("default","off","basic","standard","strict")
                    .associateWith {it.replaceFirstChar(Char::uppercase)}){s.typeCheck=it}
                "lumen" -> flag("Deep analysis",s.deep,"Type inference and semantic diagnostics."){s.deep=it}
                "lisp" -> number("SBCL check delay",s.checkDelay,0..10000,"ms",100){s.checkDelay=it}
            }
            if(id=="rust" || id=="lumen") flag("Check on save",s.checkSave){s.checkSave=it}

            group("Language Server · "+s.spec.tool)
            item("Server path executable") {
                PathControl(w,"Server path",s.path,"Auto-detect "+s.spec.tool) {s.path=it}
            }
            if(id=="python" || id=="lisp") {
                val label=if(id=="python") "Python interpreter" else "SBCL path"
                item(label) {PathControl(w,label,s.runtime,"Auto-detect"){s.runtime=it}}
            }
            item("Extra arguments") {
                Text("Extra arguments (one per line)",color=palette.fg,modifier=Modifier.padding(top=5.dp))
                var args by remember(s) { mutableStateOf(TextFieldValue(s.args)) }
                TextArea(value=args,onValueChange={args=it;s.args=it.text},
                    modifier=Modifier.fillMaxWidth().padding(vertical=3.dp).height(56.dp))
            }
        }
        Page.Keys -> {
            group("Keyboard shortcuts")
            item("Record shortcut") {Notice("Select a shortcut and press new keys. Backspace clears it. Esc cancels.")}
            for(binding in keymap) {
                val id=binding.id
                val value=o.keyLabel(id)
                item(binding.name+" "+value) {
                    val capture=state.recording==id
                    SettingRow(binding.name) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            OutlinedButton(onClick={ state.recording=if(capture) null else id;state.keyError=null }) {
                                Text(if(capture) "Press keys…" else value.ifBlank {"Unassigned"})
                            }
                            if(value!=binding.keys) Tool(Glyph.Refresh,"Restore "+binding.keys) {
                                state.recording=id
                                state.keyError=o.bind(id,binding.keys)
                                if(state.keyError==null) state.recording=null
                            }
                        }
                    }
                    if(capture) state.keyError?.let {Notice(it,palette.warn)}
                }
            }
        }
        Page.About -> {
            group("Solar Jewel")
            item("Lumen editor") { Notice("Lumen code editor built with JetBrains Jewel and Compose Desktop.") }
            item("Settings file preferences.json") {
                Spacer(Modifier.height(12.dp))
                Text("Preferences",color=palette.fg)
                Notice(o.data.resolve("preferences.json").path)
            }
            item("Reset all settings defaults") {
                var confirm by remember { mutableStateOf(false) }
                Spacer(Modifier.height(24.dp))
                if(!confirm) OutlinedButton(onClick={confirm=true}){Text("Reset all settings…")}
                else {
                    Notice("Restore default preferences and shortcuts? Files, tasks and tabs will stay open.",palette.warn)
                    Row(Modifier.padding(top=8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick={confirm=false}) {Text("Cancel")}
                        DefaultButton(onClick={w.resetOptions();state.go(Page.General.name);confirm=false}) {Text("Reset")}
                    }
                }
            }
        }
    }
}


private fun modifiedPages(old:JsonObject,new:JsonObject):Set<Page> = buildSet {
    fun changed(vararg keys:String)=keys.any { old.get(it)!=new.get(it) }
    fun ui(vararg keys:String)=keys.any { old.obj("newUI").get(it)!=new.obj("newUI").get(it) }
    if(ui("wheelZoom","zoomAll","sticky") || changed("editor.word_wrap","editor.show_line_numbers",
        "editor.scrollbar_auto_hide","editor.scrollbar_fade","editor.scrollbar_hide_delay")) add(Page.General)
    if(ui("font","baseSize","spacing","size")) add(Page.Font)
    if(ui("scheme")) add(Page.Themes)
    if(ui("completionDetails","completionIcons","completionDocs")) add(Page.Completion)
    if(changed("editor.show_fold_margin","editor.fold_on_open")) add(Page.Folding)
    if(changed("editor.tab_width","editor.auto_indent","editor.auto_pairs","editor.show_whitespace","editor.highlight_caret_line")) add(Page.Editing)
    if(changed("editor.underline_preprocessor")) add(Page.Cpp)
    if(changed("general.ui_font_family","general.ui_font_size")) add(Page.Appearance)
    if(changed("terminal.font_size")) add(Page.Terminal)
    if(changed("editor.eol_mode","editor.trim_trailing_whitespace")) add(Page.Saving)
    if(changed("lsp.enabled")) add(Page.Languages)
    for(key in new.keySet()) if(changed(key)) {
        when {
            key.startsWith("shortcuts.") -> add(Page.Keys)
            key.startsWith("view.") -> add(Page.Spotlight)
            key.startsWith("autosave.") -> add(Page.Saving)
            key.startsWith("lsp.") || key.startsWith("editor.auto_import.") -> {
                val server=serverSpecs.find { key.startsWith("lsp."+it.id+".") || key.startsWith("lsp."+it.key+"_") }
                val id=when(key) {
                    "lsp.python_path","editor.auto_import.python" -> "python"
                    "editor.auto_import.cpp" -> "clangd"
                    "lsp.sbcl_path" -> "lisp"
                    else -> server?.id
                }
                if(id!=null) Page.entries.find { it.server==id }?.let { add(it) }
            }
        }
    }
}

@Composable private fun SettingsSearch(state:SettingsState,focus:FocusRequester,mod:Modifier) {
    var field by remember { mutableStateOf(TextFieldValue(state.filter)) }
    val text=if(field.text==state.filter) field else TextFieldValue(state.filter,TextRange(state.filter.length))
    TextField(value=text,onValueChange={
        field=it
        state.filter=it.text
        state.recording=null
    },modifier=mod.focusRequester(focus).testTag("settings-search").semantics {contentDescription="Search settings"},
        leadingIcon={Box(Modifier.padding(end=4.dp)) {IconLine(Glyph.Search,palette.muted,15)}},
        trailingIcon=if(state.filter.isEmpty()) null else {
            { Tool(Glyph.Close,"Clear search",dim=20) {state.filter="";focus.requestFocus()} }
        })
    LaunchedEffect(state.focusSearch) {
        if(state.focusSearch>0) {
            focus.requestFocus()
            field=text.copy(selection=TextRange(0,text.text.length))
        }
    }
}

@Composable private fun TreeItem(label:String,tag:String,child:Boolean,selected:Boolean,changed:Boolean,
                                 expanded:Boolean?=null,click:()->Unit) {
    val p=palette
    val interaction=remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val fill=when {
        selected -> p.selection
        hovered || focused -> p.hover
        else -> Color.Transparent
    }
    Row(Modifier.fillMaxWidth().heightIn(min=23.dp).background(fill).testTag(tag)
        .hoverable(interaction).selectable(selected,interaction,null,onClick=click)
        .padding(start=if(child) 24.dp else 9.dp,end=8.dp,top=2.dp,bottom=2.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Box(Modifier.width(20.dp),contentAlignment=Alignment.CenterStart) {
            if(expanded!=null) IconLine(if(expanded) Glyph.Down else Glyph.Arrow,p.muted,14)
        }
        Text(label,Modifier.weight(1f,fill=false),color=p.fg,
            fontWeight=if(child) FontWeight.Normal else FontWeight.Medium)
        if(changed) Box(Modifier.padding(start=6.dp).size(6.dp).background(p.accent,CircleShape))
    }
}

@Composable private fun NavigationTree(state:SettingsState,current:Page,results:List<Page>,dirty:Set<Page>) {
    val searching=state.filter.isNotBlank()
    Box(Modifier.fillMaxSize()) {
        val scroll=if(searching) remember(state.filter){ScrollState(0)} else state.treeScroll
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(bottom=8.dp)) {
            for((name,pages) in categories) key(name) {
                val matches=if(searching) pages.filter {it in results} else pages
                if(matches.isEmpty()) continue
                val branch=pages.first().parent.isNotEmpty()
                val open=name in state.expanded || searching
                if(branch) TreeItem(name,"branch:"+name,false,!open && current in pages,
                    !open && pages.any { it in dirty },open) {
                    if(searching) state.go(matches.first().name)
                    else if(open) state.expanded.remove(name) else state.expanded.add(name)
                }
                if(open || !branch) for(entry in matches) key(entry) {
                    TreeItem(entry.label,"nav:"+entry.name,branch,entry==current,entry in dirty) {
                        state.go(entry.name)
                    }
                }
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

@Composable private fun PageHeader(w:Workspace,state:SettingsState,page:Page,narrow:Boolean,query:String) {
    val p=palette
    val pinned=w.prefs.pinnedSetting==page.name
    Row(Modifier.fillMaxWidth().padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
        if(narrow) Box(Modifier.weight(1f)) {
            Choice(page.name,Page.entries.associate { it.name to it.path }) {state.go(it)}
        } else {
            Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                if(query.isNotEmpty()) Txt("Search Results",size=14,bold=true)
                else {
                    if(page.parent.isNotEmpty()) {
                        Txt(page.parent,size=14,bold=true)
                        IconLine(Glyph.Arrow,p.muted,12)
                    }
                    Txt(page.label,Modifier.weight(1f,fill=false),size=14,bold=true)
                }
            }
        }
        if(!narrow || query.isEmpty()) {
            for(previous in listOf(true,false)) {
                val enabled=if(previous) state.canBack else state.canForward
                val label=if(previous) "Back" else "Forward"
                org.jetbrains.jewel.ui.component.Tooltip(tooltip={Text(label)}) {
                    org.jetbrains.jewel.ui.component.IconButton(onClick={state.travel(previous)},enabled=enabled,
                        modifier=Modifier.size(24.dp).testTag("settings-"+label)) {
                        IconLine(if(previous) Glyph.Back else Glyph.Forward,if(enabled) p.fg else p.fg.copy(.32f))
                    }
                }
            }
            if(query.isEmpty()) Tool(if(pinned) Glyph.Pinned else Glyph.Pin,if(pinned) "Unpin page" else "Pin as start page",
                dim=24,color=if(pinned) p.accent else p.fg) {
                w.prefs.pinnedSetting=if(pinned) "" else page.name
            }
        }
    }
}

@Composable private fun FormBody(form:Form,narrow:Boolean) {
    var last=""
    val indent=if(narrow) 4.dp else 14.dp
    for((title,name,row) in form.rows) key(title,name) {
        if(title!=last) {
            Row(Modifier.fillMaxWidth().padding(top=if(last.isEmpty()) 2.dp else 13.dp,bottom=4.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(title,color=palette.fg)
                Box(Modifier.weight(1f)){ HRule() }
            }
            last=title
        }
        Column(Modifier.fillMaxWidth().padding(start=if(title.isEmpty()) 0.dp else indent)) {row()}
    }
    Spacer(Modifier.height(20.dp))
}

@Composable private fun BottomActions(w:Workspace,changed:Boolean) {
    HRule()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tiny=maxWidth<250.dp
        Row(Modifier.fillMaxWidth().padding(horizontal=if(tiny) 4.dp else 14.dp,vertical=6.dp),
            horizontalArrangement=Arrangement.spacedBy(if(tiny) 3.dp else 8.dp,Alignment.End),
            verticalAlignment=Alignment.CenterVertically) {
            DefaultButton(onClick={w.closeSettings()},modifier=Modifier.testTag("settings-ok")) {
                Box(Modifier.widthIn(min=if(tiny) 0.dp else 40.dp),contentAlignment=Alignment.Center){Text("OK")}
            }
            OutlinedButton(onClick={w.closeSettings(cancel=true)},modifier=Modifier.testTag("settings-cancel")) {Text("Cancel")}
            if(tiny) Tool(Glyph.Save,"Apply"){w.applySettings()}
            else OutlinedButton(onClick={w.applySettings()},enabled=changed,modifier=Modifier.testTag("settings-apply")) {Text("Apply")}
        }
    }
}

@Composable fun Preferences(w:Workspace) {
    val state=w.settingsState ?: return
    val opts=w.prefs
    val page=Page.valueOf(state.page)
    val query=state.filter.trim()
    val forms=(if(query.isEmpty()) listOf(page) else Page.entries).map {
        Form(it,query).apply { controls(w,state) }
    }.filter { it.rows.isNotEmpty() }
    val dirty by remember(state,opts) { derivedStateOf { modifiedPages(state.baseline,opts.snapshot()) } }
    val focus=remember { FocusRequester() }
    BoxWithConstraints(Modifier.fillMaxSize().background(palette.bg)
        .onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) { if(!w.settings) w.settingsTab() }) {
        val scale=(LocalUiSize.current-13).coerceAtLeast(0)
        val narrow=maxWidth<(600+scale*20).dp
        val nav=(maxWidth*.24f).coerceIn((198+scale*9).dp,(232+scale*9).dp)
        val inset=if(narrow) 10.dp else 17.dp
        val tight=(if(narrow) maxWidth else maxWidth-nav)<(385+scale*14).dp
        val short=maxHeight<235.dp
        Column(Modifier.fillMaxSize()) {
            if(narrow && !short) SettingsSearch(state,focus,Modifier.fillMaxWidth().padding(horizontal=9.dp,vertical=7.dp))
            Row(Modifier.weight(1f)) {
                if(!narrow) {
                    Column(Modifier.width(nav).fillMaxHeight()) {
                        SettingsSearch(state,focus,Modifier.fillMaxWidth().padding(start=9.dp,end=9.dp,top=7.dp,bottom=5.dp))
                        NavigationTree(state,page,forms.map {it.page},dirty)
                    }
                    VRule()
                }
                Column(Modifier.weight(1f)) {
                    if(!short) Box(Modifier.padding(horizontal=inset)){PageHeader(w,state,page,narrow,query)}
                    val scroll=if(query.isNotEmpty()) remember(query){ScrollState(0)}
                        else state.scrolls.getOrPut(page.name) {ScrollState(0)}
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal=inset)) {
                            if(short) {
                                if(narrow) SettingsSearch(state,focus,Modifier.fillMaxWidth().padding(top=6.dp))
                                PageHeader(w,state,page,narrow,query)
                            }
                            if(forms.isEmpty()) {
                                Txt("No settings found",Modifier.padding(vertical=8.dp),size=15,bold=true)
                                Notice("Try a setting, a language or a theme name.")
                            }
                            CompositionLocalProvider(compactForm provides tight) {
                                for(form in forms) key(form.page,opts) {
                                    if(query.isNotEmpty()) Txt(form.page.path,Modifier.fillMaxWidth().clickable {
                                        state.go(form.page.name)
                                    }.padding(vertical=5.dp),palette.accent,bold=true)
                                    FormBody(form,tight)
                                }
                            }
                        }
                        VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }
                }
            }
            BottomActions(w,dirty.isNotEmpty() || opts.pinnedSetting!=state.baseline.obj("newUI").str("pinnedSetting"))
        }
    }
}
