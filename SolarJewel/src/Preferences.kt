@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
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
import org.jetbrains.jewel.ui.component.Checkbox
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

@Composable private fun Step(name:String,value:Int,range:IntRange,change:(Int)->Unit) {
    Row(Modifier.fillMaxWidth().height(40.dp),verticalAlignment=Alignment.CenterVertically) {
        Txt(name,Modifier.weight(1f))
        Tool(Glyph.Minus,"Decrease "+name,dim=25) { change((value-1).coerceIn(range)) }
        Box(Modifier.width(38.dp),contentAlignment=Alignment.Center) { Txt(value.toString(),bold=true) }
        Tool(Glyph.Plus,"Increase "+name,dim=25) { change((value+1).coerceIn(range)) }
    }
}

@Composable private fun Toggle(name:String,checked:Boolean,set:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().height(35.dp).clickable { set(!checked) },
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Checkbox(checked,onCheckedChange=set)
        Txt(name)
    }
}

class SettingsState(opts:Options) {
    val list=LazyListState(opts.themes.indexOf(opts.colors).coerceAtLeast(0))
    val scroll=ScrollState(0)
    var filter by mutableStateOf("")
}

@Composable fun Preferences(w:Workspace) {
    val opts=w.prefs
    val state=w.settingsState ?: return
    BoxWithConstraints(Modifier.fillMaxSize().onPointerEvent(PointerEventType.Press,PointerEventPass.Initial) {
        if(!w.settings) w.settingsTab()
    }) {
        val narrow=maxWidth<560.dp
        val compact=narrow || maxHeight<320.dp
        val showHeading=maxWidth>=280.dp
        Column(Modifier.fillMaxSize().padding(if(compact) 10.dp else 22.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                if(showHeading) Txt("Settings",Modifier.weight(1f),size=if(narrow) 18 else 22,bold=true)
                else Spacer(Modifier.weight(1f))
                OutlinedButton(onClick={
                    runCatching { opts.save() }.onSuccess { w.status="Preferences saved";w.closeSettings() }
                        .onFailure { w.status=it.message.orEmpty() }
                }) { Text("Save and close") }
            }
            Spacer(Modifier.height(if(compact) 8.dp else 18.dp))
            if(narrow) {
                Column(Modifier.fillMaxSize().verticalScroll(state.scroll)) {
                    ThemeList(opts,state,narrow)
                    Spacer(Modifier.height(14.dp))
                    SettingsControls(w,narrow)
                }
            } else {
                Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(26.dp)) {
                    ThemeList(opts,state,narrow)
                    Column(Modifier.weight(1f).verticalScroll(state.scroll).padding(end=12.dp)) { SettingsControls(w,narrow) }
                }
            }
        }
    }
}

@Composable private fun ThemeList(opts:Options,state:SettingsState,narrow:Boolean) {
    val p=palette
    val scheme=opts.colors
    Column(if(narrow) Modifier.fillMaxWidth().heightIn(max=192.dp) else Modifier.width(220.dp)) {
        Field(state.filter,"Filter themes",Modifier.fillMaxWidth()) { state.filter=it }
        Spacer(Modifier.height(12.dp))
        LazyColumn(state=state.list,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            items(opts.themes.filter { it.name.contains(state.filter,true) }) { choice ->
                Row(Modifier.fillMaxWidth().height(37.dp).clip(RoundedCornerShape(6.dp))
                    .pick(choice==scheme) { opts.colors=choice }.padding(horizontal=10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    Row(Modifier.clip(RoundedCornerShape(4.dp)).background(choice.bg).padding(5.dp),
                        horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                        for(c in listOf(choice.accent,choice.green,choice.style("string")))
                            Box(Modifier.size(7.dp).background(c,CircleShape))
                    }
                    Txt(choice.name,Modifier.weight(1f),if(scheme==choice)p.accent else p.fg,size=12)
                    if(choice==scheme) IconLine(Glyph.Check,p.accent,14)
                }
            }
        }
    }
}

@Composable private fun SettingsControls(w:Workspace,narrow:Boolean) {
    val p=palette
    val opts=w.prefs
    val scheme=opts.colors
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Txt(scheme.name,Modifier.weight(1f),size=16,bold=true)
        if(opts.previousScheme.isNotBlank()) OutlinedButton(onClick={opts.restoreAppearance()}) {
            Text("Restore "+opts.previousScheme)
        }
    }
    Spacer(Modifier.height(12.dp))
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(scheme.bg).border(1.dp,p.line,RoundedCornerShape(10.dp)).padding(16.dp)) {
        Text(remember(scheme){colored(sample,scheme)},Modifier.horizontalScroll(rememberScrollState()),fontFamily=codeFont,
            color=scheme.fg,fontSize=opts.size.sp,lineHeight=(opts.size+opts.spacing+4).sp)
    }
    Spacer(Modifier.height(18.dp))
    Txt("Editor",size=16,bold=true)
    Spacer(Modifier.height(9.dp))
    Row(verticalAlignment=Alignment.CenterVertically) {
        Txt("Font family",Modifier.weight(1f))
        Field(opts.font,"Consolas",Modifier.width(if(narrow) 116.dp else 166.dp)) { opts.font=it }
    }
    Step("Font size",opts.size,8..36) { opts.size=it }
    Step("Line spacing",opts.spacing,0..20) { opts.spacing=it }
    Step("Tab width",opts.tabSize,1..8) { opts.tabSize=it }
    Toggle("Line numbers",opts.lines) {opts.lines=it}
    Toggle("Keep enclosing block visible",opts.sticky) {opts.sticky=it}
    Toggle("Highlight current line",opts.caretLine) {opts.caretLine=it}
    Toggle("Wrap long lines",opts.wrap) {opts.wrap=it}
    Toggle("Automatic indentation",opts.indent) {opts.indent=it}
    Toggle("Autosave named files every 20 seconds",opts.autosave) {opts.autosave=it}
    Spacer(Modifier.height(14.dp))
    Txt("Language servers",size=16,bold=true)
    Spacer(Modifier.height(8.dp))
    Toggle("Enable static analysis",opts.lsp) {opts.lsp=it;if(!it) w.stopServices()}
    Toggle("Inlay hints",opts.hints) {opts.hints=it}
    Toggle("Hover documentation",opts.hover) {opts.hover=it}
    Txt(opts.lspPath,c=p.muted,size=11)
}
