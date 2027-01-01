package solar

import java.awt.Desktop
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun Workspace.checkProjectItem(file:File,allowRoot:Boolean=false) {
    val root=dir.toPath().toRealPath()
    val path=file.toPath().toRealPath()
    require(path.startsWith(root) && (allowRoot || path!=root) && !Files.isSymbolicLink(file.toPath())) {
        "Choose an item inside the project."
    }
}

private fun File.childNamed(name:String):File {
    require(name.isNotBlank() && name!="." && name!=".." &&
        name.none { it in "\\/:*?\"<>|" || it.isISOControl() }) { "Enter a single file or folder name." }
    require(!name.endsWith('.') && !name.endsWith(' ')) { "Names cannot end in a space or period." }
    return resolve(name)
}

internal fun Workspace.createProjectItem(folder:File,name:String,directory:Boolean):File {
    checkProjectItem(folder,allowRoot=true)
    val file=folder.childNamed(name)
    if(directory) Files.createDirectory(file.toPath()) else Files.createFile(file.toPath())
    refresh++
    if(!directory) open(file)
    return file
}

internal fun File.under(parent:File)=toPath().startsWith(parent.toPath())
internal fun File.rebased(from:File,to:File):File =
    to.toPath().resolve(from.toPath().relativize(toPath())).toFile()

private fun Workspace.rebind(doc:Document,path:File?) {
    service(doc).forget(doc)
    doc.path=path
    doc.analysis=Analysis()
    doc.lispIssue=null
    doc.tip=null
    doc.dismissCompletion()
}

internal fun Workspace.renameProjectItem(file:File,name:String):File {
    checkProjectItem(file)
    val target=file.parentFile.childNamed(name)
    if(file.name==name) return file
    val paths=tabs.mapNotNull { doc ->
        val old=doc.path?.takeIf { it.under(file) } ?: return@mapNotNull null
        doc to old.rebased(file,target)
    }
    require(paths.none { (doc,path) -> tabs.any { it!==doc && it.path==path } }) {
        "The destination is already open in another tab."
    }
    if(file==target && Files.exists(target.toPath(),LinkOption.NOFOLLOW_LINKS)) {
        // Windows treats differently cased paths as equal even for case-sensitive
        // directories. Only use the native atomic rename for the same disk entry.
        fun File.diskName()=toPath().toRealPath(LinkOption.NOFOLLOW_LINKS).toString()
        require(file.diskName()==target.diskName()) { "An item with that name already exists." }
        Files.move(file.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE)
    } else Files.move(file.toPath(),target.toPath())
    for((doc,path) in paths) rebind(doc,path)
    refresh++
    return target
}

internal suspend fun Workspace.trashProjectItem(file:File,trash:(File)->Boolean={ item ->
    val desktop=Desktop.getDesktop()
    check(desktop.isSupported(Desktop.Action.MOVE_TO_TRASH)) { "The Recycle Bin is unavailable." }
    desktop.moveToTrash(item)
}) {
    val root=dir
    withContext(Dispatchers.IO) {
        checkProjectItem(file)
        check(trash(file)) { "Could not move this item to the Recycle Bin." }
    }
    if(dir!=root) return
    for(doc in tabs.filter { it.path?.under(file)==true }) {
        if(doc.dirty) {
            // Keep the buffer but detach autosave from the deleted path.
            doc.label=doc.name
            doc.recovered=true
            rebind(doc,null)
        } else closeTab(doc)
    }
    refresh++
}

internal fun revealProjectItem(file:File) {
    val desktop=Desktop.getDesktop()
    when {
        file.isDirectory -> desktop.open(file)
        desktop.isSupported(Desktop.Action.BROWSE_FILE_DIR) -> desktop.browseFileDirectory(file)
        System.getProperty("os.name").startsWith("Windows") ->
            ProcessBuilder("explorer.exe","/select,",file.absolutePath).start()
        else -> desktop.open(file.parentFile)
    }
}
