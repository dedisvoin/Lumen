@file:Suppress("DEPRECATION","DEPRECATION_ERROR")
package solar

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.*
import com.google.gson.JsonParser
import java.io.File
import org.jetbrains.jewel.ui.component.*

data class Task(val name:String,val commands:String,val type:String="Command")
sealed interface Step {
    data class Run(val cmd:List<String>,val env:Map<String,String> = emptyMap()):Step
    data class Wait(val ms:Long):Step
    data class Open(val file:File):Step
}

fun tasks(data:File):List<Task> {
    val saved=data.resolve("tasks.json")
    val file=if(saved.isFile) saved else home.resolve("Solar/tasks.json")
    return runCatching { JsonParser.parseString(file.readText()).asJsonArray.map {
        Task(it.asJsonObject.str("name"),it.asJsonObject.str("commands"),it.asJsonObject.str("type"))
    } }.getOrDefault(emptyList())
}

fun steps(task:Task,source:File?,dir:File):List<Step> {
    val env=mapOf("SOLAR_FILE" to source?.path.orEmpty(),"SOLAR_NAME" to source?.nameWithoutExtension.orEmpty())
    require(source!=null || "@AT_FILE" !in task.commands) {"Save a source file first."}
    return task.commands.lines().map(String::trim).filter { it.isNotBlank() && !it.startsWith('#') }.map { line ->
        val arg=line.substringAfter(':').trim()
        when {
            line.startsWith("SLEEP:",true) -> Step.Wait((arg.toDouble()*1000).toLong().coerceIn(0,3600000))
            line.startsWith("OPEN:",true) -> {
                val path=arg.trim('"').replace("@AT_FILE_NAME",env.getValue("SOLAR_NAME")).replace("@AT_FILE",env.getValue("SOLAR_FILE"))
                Step.Open(dir.resolve(path))
            }
            else -> {
                var command=if(line.startsWith("CMD:",true)) arg else line
                // Expand paths as quoted environment variables rather than command fragments.
                for((marker,key) in listOf("@AT_FILE_NAME" to "SOLAR_NAME","@AT_FILE" to "SOLAR_FILE")) {
                    command=command.replace("\""+marker+"\"",marker).replace(marker,"\"%"+key+"%\"")
                }
                Step.Run(listOf("cmd.exe","/D","/V:OFF","/C",command),env)
            }
        }
    }
}

internal fun Workspace.runTask(task:Task) {
    if(output.running) {status="A task is already running";return}
    runCatching {
        val d=active
        if(d!=null && (d.dirty || d.path==null) && !save(d)) return
        val plan=steps(task,d?.path,dir)
        require(plan.isNotEmpty()) { "Add a command first." }
        output.sequence(plan,dir) {open(it)}
        lastTask=task.name
        taskPanel=false
        bottom=Bottom.Output
    }.onFailure {status=it.message.orEmpty()}
}

@Composable fun Tasks(w:Workspace) {
    var items by remember { mutableStateOf(tasks(w.data)) }
    var selected by remember {mutableStateOf(items.indexOfFirst { it.name==w.lastTask }.coerceAtLeast(0))}
    LaunchedEffect(w.newTask) {
        if(w.newTask!=0) { items=items+Task("New task","");selected=items.lastIndex;w.newTask=0 }
    }
    var error by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Txt("Run tasks",Modifier.weight(1f),size=22,bold=true)
            Tool(Glyph.Close,"Close tasks"){w.taskPanel=false}
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement=Arrangement.spacedBy(26.dp)) {
            Column(Modifier.width(208.dp).verticalScroll(rememberScrollState())) {
                for((i,task) in items.withIndex()) {
                    Txt(task.name,Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).pick(selected==i) {
                        selected=i;error=""
                    }.padding(9.dp))
                }
                Option("+ New task") {items=items+Task("New task","");selected=items.lastIndex}
            }
            if(selected in items.indices) key(selected) {
                val task=items[selected]
                var name by remember {mutableStateOf(task.name)}
                var commands by remember {mutableStateOf(TextFieldValue(task.commands))}
                Column(Modifier.weight(1f).fillMaxHeight(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Field(name,"Task name",Modifier.fillMaxWidth()) {name=it}
                    TextArea(value=commands,onValueChange={commands=it},modifier=Modifier.fillMaxWidth().weight(1f))
                    Txt("Working directory   "+w.dir.path,c=palette.muted)
                    Txt("Active file   "+(w.active?.path?.name ?: "None"),c=palette.muted)
                    if(error.isNotBlank()) Text(error,color=palette.red)
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick={
                            val list=items.toMutableList()
                            list[selected]=Task(name,commands.text,task.type)
                            runCatching {writeAtomic(w.data.resolve("tasks.json"),gson.toJson(list))}
                                .onSuccess {items=list;error="";w.status="Task saved"}
                                .onFailure {error=it.message.orEmpty()}
                        },enabled=name.isNotBlank()) {Text("Save task")}
                        DefaultButton(onClick={
                            w.runTask(Task(name,commands.text,task.type))
                            if(w.taskPanel) error=w.status
                        },enabled=!w.output.running && commands.text.isNotBlank()) {Text("Run task")}
                    }
                }
            }
        }
    }
}
