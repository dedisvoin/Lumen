package solar

import java.io.File
import java.util.UUID
import javax.swing.JOptionPane
import kotlinx.coroutines.*

// A separate journal per editor process prevents one running window from claiming another's drafts.
internal class Recovery(private val workspace:Workspace) {
    private val folder=workspace.data.resolve("recovery")
    private val pid=ProcessHandle.current().pid()
    private val journal=folder.resolve("$pid-"+UUID.randomUUID()+".json")
    private var last=emptyList<Pair<Document,Int>>()
    private var closed=false

    @Synchronized private fun publish(data:String?) {
        if(closed) return
        if(data==null) {
            if(journal.exists()) check(journal.delete())
        } else {
            folder.mkdirs()
            writeAtomic(journal,data)
        }
    }

    suspend fun checkpoint() {
        val dirty=workspace.tabs.filter { it.dirty }
        val stamp=dirty.map { it to it.revision }
        if(stamp==last) return
        val entries=dirty.map { mapOf("name" to it.name,"text" to it.text,"caret" to it.value.selection.end) }
        val snapshot=mapOf("root" to workspace.dir.path,"entries" to entries)
        withContext(Dispatchers.IO) { publish(if(entries.isEmpty()) null else gson.toJson(snapshot)) }
        last=stamp
    }

    suspend fun recover(choose:(Int)->Int) {
        for(file in folder.listFiles().orEmpty()) {
            if(file.extension!="json") continue
            val owner=file.name.substringBefore('-').toLongOrNull() ?: continue
            if(ProcessHandle.of(owner).isPresent) continue
            val state=withContext(Dispatchers.IO) { json(file) }
            if(state.str("root")!=workspace.dir.path) continue
            val entries=state.array("entries")
            if(entries.size()==0 || entries.any { !it.isJsonObject || !it.asJsonObject.has("text") }) continue
            when(choose(entries.size())) {
                JOptionPane.YES_OPTION -> {
                    for(entry in entries) {
                        val record=entry.asJsonObject
                        val text=record.str("text")
                        // Never let autosave overwrite a newer on-disk file with a recovered buffer.
                        val d=Document(null,"Recovered - "+record.str("name"),text)
                        d.recovered=true
                        workspace.tabs.add(d)
                        workspace.show(d)
                        d.jump(record.num("caret"))
                    }
                    checkpoint()
                }
                JOptionPane.NO_OPTION -> Unit
                else -> continue
            }
            file.delete()
        }
    }

    suspend fun run() {
        try {
            recover { count -> JOptionPane.showConfirmDialog(workspace.parent,
                "Restore $count unsaved file(s) as separate tabs?\nChoose No to discard or Cancel to decide later.",
                "Recover unsaved changes",JOptionPane.YES_NO_CANCEL_OPTION) }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { workspace.status="Recovery failed · "+e.message }
        while(currentCoroutineContext().isActive) {
            delay(3000)
            try { checkpoint() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { workspace.status="Draft backup failed · "+e.message }
        }
    }

    @Synchronized fun finish() {
        closed=true
        journal.delete()
    }
}
