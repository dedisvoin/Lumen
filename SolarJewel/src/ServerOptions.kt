package solar

import androidx.compose.runtime.*
import com.google.gson.JsonObject
import java.io.File

data class ServerSpec(val id:String,val name:String,val tool:String,val program:String,val key:String)
val serverSpecs=listOf(
    ServerSpec("lumen","Lumen","lumen-lsp","lumen-lsp","lumen"),
    ServerSpec("clangd","C / C++","clangd","clangd","clangd"),
    ServerSpec("python","Python","basedpyright","basedpyright-langserver","basedpyright"),
    ServerSpec("rust","Rust","rust-analyzer","rust-analyzer","rust_analyzer"),
    ServerSpec("lisp","Common Lisp","cl-lsp","cl-lsp","cl_lsp")
)

class ServerOptions(val spec:ServerSpec,values:JsonObject) {
    private val id=spec.id
    private val prefix="lsp.$id."
    private val pathKey="lsp."+spec.key+"_path"
    private val argKey="lsp."+spec.key+"_args"
    private val runtimeKey=if(id=="python") "lsp.python_path" else "lsp.sbcl_path"
    private val importKey=if(id=="python") "editor.auto_import.python" else "editor.auto_import.cpp"
    var path by mutableStateOf(values.str(pathKey))
    var args by mutableStateOf(values.str(argKey))
    var runtime by mutableStateOf(values.str(runtimeKey))
    var hints by mutableStateOf(values.flag(prefix+"inlay_hints",id!="lisp"))
    var hover by mutableStateOf(values.flag(prefix+"hover",true))
    var lens by mutableStateOf(values.flag(prefix+"error_lens",true))
    var checkSave by mutableStateOf(values.flag(prefix+"check_on_save",true))
    var deep by mutableStateOf(values.flag(prefix+"deep_analysis",true))
    var imports by mutableStateOf(values.flag(importKey,true))
    var standard by mutableStateOf(values.str(prefix+"standard").removePrefix("-std="))
    var typeCheck by mutableStateOf(values.str(prefix+"type_checking","default"))
    var checkDelay by mutableStateOf(values.num(prefix+"check_delay",400).coerceIn(0,10000))

    fun store(out:JsonObject) {
        out.addProperty(pathKey,path)
        out.addProperty(argKey,args)
        out.addProperty(prefix+"error_lens",lens)
        out.addProperty(prefix+"hover",hover)
        if(id!="lisp") out.addProperty(prefix+"inlay_hints",hints)
        if(id=="lumen" || id=="rust") out.addProperty(prefix+"check_on_save",checkSave)
        if(id=="python" || id=="lisp") out.addProperty(runtimeKey,runtime)
        if(id=="python" || id=="clangd") out.addProperty(importKey,imports)
        when(id) {
            "clangd" -> out.addProperty(prefix+"standard",standard)
            "lumen" -> out.addProperty(prefix+"deep_analysis",deep)
            "python" -> out.addProperty(prefix+"type_checking",typeCheck)
            "lisp" -> out.addProperty(prefix+"check_delay",checkDelay)
        }
    }

    fun command():List<String> = buildList {
        val executable=path.trim().ifBlank {
            when(id) {
                "lumen" -> home.resolve("lumen-lsp.exe").path
                "python" -> File(runtime).parentFile?.resolve("Scripts/basedpyright-langserver.exe")
                    ?.takeIf { it.isFile }?.path ?: spec.program
                "lisp" -> home.resolve("Solar/lsp/bin/lisp/cl-lsp").takeIf { it.isFile }?.path ?: spec.program
                else -> spec.program
            }
        }
        if(id=="lisp" && File(executable).extension.isEmpty() && File(executable).isFile &&
            System.getProperty("os.name").startsWith("Windows")) {
            val ros=File(System.getProperty("user.home"),"scoop/apps/roswell/current/ros.exe")
            addAll(listOf(if(ros.isFile) ros.path else "ros","-Q","--"))
        }
        add(executable)
        if(id=="clangd") addAll(listOf("--background-index=false","--log=error"))
        if(id=="python" || id=="lumen") add("--stdio")
        addAll(args.lineSequence().map { it.trim() }.filter { it.isNotEmpty() })
    }

    fun initialization():Map<String,Any> = when(id) {
        "lumen" -> mapOf("lumen" to mapOf("deepAnalysis" to mapOf("enable" to deep),
            "checkOnSave" to mapOf("enable" to checkSave),"inlayHints" to mapOf("enable" to hints)))
        "clangd" -> if(standard.isBlank()) emptyMap() else mapOf("fallbackFlags" to listOf("-std=$standard"))
        "rust" -> mapOf("checkOnSave" to checkSave)
        else -> emptyMap()
    }
    fun configuration():JsonObject {
        val settings=JsonObject()
        if(id=="python") {
            val analysis=JsonObject()
            if(typeCheck!="default") analysis.addProperty("typeCheckingMode",typeCheck)
            analysis.addProperty("autoImportCompletions",imports)
            settings.add("python",JsonObject().apply {
                if(runtime.isNotBlank()) addProperty("pythonPath",runtime)
                add("analysis",analysis)
            })
            settings.add("basedpyright",JsonObject().apply { add("analysis",analysis) })
        }
        if(id=="rust") settings.add("rust-analyzer",gson.toJsonTree(initialization()))
        return settings
    }
}
