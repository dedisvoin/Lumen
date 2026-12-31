package solar

import androidx.compose.ui.input.key.*
import kotlinx.coroutines.launch

data class Binding(val id:String,val name:String,val keys:String)
val keymap=listOf(
    Binding("file.new","New file","Ctrl+N"),
    Binding("file.open","Open file","Ctrl+O"),
    Binding("file.save","Save file","Ctrl+S"),
    Binding("file.close_pane","Close tab","Ctrl+W"),
    Binding("view.settings","Open settings","Ctrl+,"),
    Binding("view.zoom_reset","Reset zoom","Ctrl+0"),
    Binding("view.find","Find in file","Ctrl+F"),
    Binding("view.find_next","Next match","F3"),
    Binding("view.find_previous","Previous match","Shift+F3"),
    Binding("view.find_file","Find in files","Ctrl+Shift+F"),
    Binding("bookmarks.find","Bookmarks","Ctrl+Shift+B"),
    Binding("view.diagnostics","Problems","Ctrl+M"),
    Binding("view.symbols","Structure","Ctrl+Q"),
    Binding("view.toggle_tree","Project","Ctrl+B"),
    Binding("view.new_terminal","Terminal","Ctrl+`"),
    Binding("view.cycle_tab","Next tab","Ctrl+Tab"),
    Binding("view.cycle_tab_prev","Previous tab","Ctrl+Shift+Tab"),
    Binding("view.goto_definition","Go to definition","F12"),
    Binding("view.rename_symbol","Rename symbol","F2"),
    Binding("bookmarks.toggle","Toggle bookmark","Ctrl+F2"),
    Binding("view.check_lisp","Check Lisp","Ctrl+Shift+L"),
    Binding("run.task_create","Create task","Ctrl+Alt+T"),
    Binding("run.task_run","Choose task","Alt+Shift+T"),
    Binding("run.task_last","Run last task","Alt+T")
)
private val reserved=setOf("Ctrl+Shift+O","Ctrl+Shift+S","Ctrl+Shift+T","Ctrl+Shift+W","Ctrl+H","Ctrl+P","Ctrl+Z","Ctrl+Shift+Z","Ctrl+Y",
    "Ctrl+C","Ctrl+X","Ctrl+V","Ctrl+A","Ctrl+/","Ctrl+Space","Ctrl+-","Ctrl+=","F5","Shift+F5","F6","Alt+F4",
    "Alt+Left","Alt+Right")
private fun KeyEvent.chord()=chord(key.nativeKeyCode,isCtrlPressed,isAltPressed,isShiftPressed)
internal fun chord(code:Int,isCtrlPressed:Boolean,isAltPressed:Boolean,isShiftPressed:Boolean):String? {
    val token=when(code) {
        in 65..90,in 48..57 -> code.toChar().toString()
        in 112..123 -> "F"+(code-111)
        9 -> "Tab"
        192 -> "`"
        44,45,46,47,59,61,91,92,93 -> code.toChar().toString()
        32 -> "Space"
        37 -> "Left"
        39 -> "Right"
        38 -> "Up"
        40 -> "Down"
        36 -> "Home"
        35 -> "End"
        10 -> "Enter"
        127 -> "Delete"
        else -> return null
    }
    if(!isCtrlPressed && !isAltPressed && code !in 112..123) return null
    return (if(isCtrlPressed)"Ctrl+" else "")+(if(isAltPressed)"Alt+" else "")+
        (if(isShiftPressed)"Shift+" else "")+token
}

internal fun Options.bind(id:String,keys:String):String? {
    if(keys in reserved) return "Reserved by the editor"
    val conflict=keymap.find { it.id!=id && keys.isNotBlank() && keyLabel(it.id).equals(keys,true) }
    if(conflict!=null) return "Already used by "+conflict.name
    shortcuts[id]=keys
    return null
}

internal fun Workspace.dispatchKey(e:KeyEvent,detached:Document?=null):Boolean {
    if(e.type!=KeyEventType.KeyDown) return false
    val state=if(settings && detached==null) settingsState else null
    val capture=state?.recording
    if(state!=null && capture!=null) {
        if(e.key==Key.Escape) state.recording=null
        else {
            val keys=if(e.key==Key.Backspace) "" else e.chord()
            if(keys!=null) {
                state.keyError=prefs.bind(capture,keys)
                if(state.keyError==null) state.recording=null
            }
        }
        return true
    }
    val keys=e.chord() ?: return false
    val id=keymap.firstOrNull { prefs.keyLabel(it.id).equals(keys,true) }?.id ?: return false
    if(detached!=null) {
        when(id) {
            "file.save" -> save(detached)
            "file.close_pane" -> floating.remove(detached)
            "view.goto_definition" -> navigate(detached)
            "bookmarks.toggle" -> detached.bookmark()
            "view.rename_symbol" -> renameSymbol(detached)
            else -> return false
        }
        return true
    }
    when(id) {
        "file.new" -> newFile()
        "file.open" -> choose()?.let {open(it)}
        "file.save" -> if(settings) closeSettings() else active?.let { save(it) }
        "file.close_pane" -> closeActive()
        "view.settings" -> settingsTab()
        "view.zoom_reset" -> prefs.size=prefs.baseSize
        "view.find" -> if(settings) state?.focusSearch=state.focusSearch+1 else {search=true;replace=false}
        "view.find_next","view.find_previous" -> find(needle,id=="view.find_previous")
        "view.find_file" -> { bottom=Bottom.Find;projectFocus++ }
        "bookmarks.find" -> toggle(Drawer.Bookmarks)
        "view.diagnostics" -> toggle(Bottom.Problems)
        "view.symbols" -> toggle(Drawer.Symbols)
        "view.toggle_tree" -> toggle(Drawer.Files)
        "view.new_terminal" -> toggle(Bottom.Terminal)
        "view.cycle_tab","view.cycle_tab_prev" -> if(tabs.isNotEmpty())
            show(tabs[(tabs.indexOf(doc)+(if(id.endsWith("prev")) -1 else 1)).mod(tabs.size)])
        "view.goto_definition" -> if(!settings) doc?.let { navigate(it) }
        "bookmarks.toggle" -> if(!settings) doc?.bookmark()
        "view.rename_symbol" -> if(!settings) doc?.let { renameSymbol(it) }
        "view.check_lisp" -> doc?.takeIf { it.language=="lisp" }?.let { scope.launch { checkLisp(it,true) } }
        "run.task_create" -> { newTask++;taskPanel=true }
        "run.task_run" -> taskPanel=true
        "run.task_last" -> {
            val task=tasks(data).find { it.name==lastTask }
            if(task==null) taskPanel=true else runTask(task)
        }
        else -> return false
    }
    return true
}
