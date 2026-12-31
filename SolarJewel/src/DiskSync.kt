package solar

import androidx.compose.runtime.snapshotFlow
import java.io.File
import java.nio.file.*
import java.nio.file.StandardWatchEventKinds.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

private fun Workspace.applyDiskChange(d:Document,raw:String?):Boolean {
    if(raw==null) {
        status=d.name+" is missing or unreadable on disk"
        return false
    }
    if(raw==d.diskText()) return true
    if(d.dirty) {
        status=d.name+" changed on disk · local edits kept"
        return false
    }
    d.reload(Document.fromRaw(checkNotNull(d.path),raw))
    status="Reloaded "+d.name
    return true
}

internal fun Workspace.refreshFile(d:Document):Boolean {
    val f=d.path ?: return true
    return applyDiskChange(d,runCatching { Document.readRaw(f) }.getOrNull())
}

// Watch only the parents of open files. Atomic replacement can generate a delete/create pair.
internal suspend fun Workspace.watchFiles() {
    snapshotFlow { tabs.mapNotNull { d -> d.path?.let { it to d } }.toMap() }.collectLatest { open ->
        if(open.isEmpty()) return@collectLatest
        val main=currentCoroutineContext().minusKey(Job)
        withContext(Dispatchers.IO) {
            FileSystems.getDefault().newWatchService().use { watcher ->
                val dirs=open.keys.map { it.toPath().parent }.distinct()
                for(dir in dirs) runCatching { dir.register(watcher,ENTRY_CREATE,ENTRY_DELETE,ENTRY_MODIFY) }
                val changed=open.keys.toMutableSet()
                while(isActive) {
                    if(changed.isNotEmpty()) {
                        for(file in changed) {
                            ensureActive()
                            val doc=open[file] ?: continue
                            val stamp=doc.diskGeneration
                            val fresh=runCatching { Document.readRaw(file) }.getOrNull()
                            withContext(main) {
                                if(doc in tabs && doc.path==file && doc.diskGeneration==stamp) applyDiskChange(doc,fresh)
                            }
                        }
                        changed.clear()
                    }
                    val event=watcher.poll(350,TimeUnit.MILLISECONDS) ?: continue
                    delay(100)
                    var key:WatchKey?=event
                    while(key!=null) {
                        val dir=key.watchable() as Path
                        for(e in key.pollEvents()) {
                            if(e.kind()==OVERFLOW) changed.addAll(open.keys)
                            else changed.add(dir.resolve(e.context() as Path).toFile())
                        }
                        key.reset()
                        key=watcher.poll()
                    }
                }
            }
        }
    }
}

// Lumen resolves both include forms from the workspace. Skip strings and comments.
internal fun Workspace.prepareRun(d:Document):Boolean {
    if(!d.dirty && d.path!=null && !refreshFile(d)) return false
    if((d.dirty || d.path==null) && !save(d)) return false
    if(!d.isLumen) return true
    val buffers=tabs.mapNotNull { doc -> doc.path?.let { it to doc } }.toMap()
    if(buffers.values.none { it.dirty }) return true
    val seen=mutableSetOf<File>()
    val pending=ArrayDeque<File>()
    pending.add(checkNotNull(d.path))
    while(pending.isNotEmpty()) {
        val path=pending.removeFirst()
        if(!seen.add(path)) continue
        val doc=buffers[path]
        if(doc!=null && doc.dirty && !save(doc)) return false
        if(!path.extension.equals("lm",true)) continue
        val text=if(doc===d) d.text else runCatching { Document.read(path).text }.getOrNull() ?: continue
        for(mark in lexical(text)) {
            if(mark.kind!="macro_function") continue
            val directive=text.substring(mark.from,mark.until)
            if(directive!="#include" && directive!="#cppinclude") continue
            var i=mark.until
            while(text.getOrNull(i)?.isWhitespace()==true) i++
            if(text.getOrNull(i)!='"') continue
            val end=text.indexOf('"',i+1)
            if(end<0) continue
            val file=runCatching { dir.resolve(text.substring(i+1,end)).canonicalFile }.getOrNull() ?: continue
            pending.add(file)
        }
    }
    return true
}
