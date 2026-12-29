package solar

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.util.regex.Pattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val includeHead=Pattern.compile("""[ \t]*#(cpp)?include[ \t]*"([^"\r\n]*)""")
private val cppExtensions=setOf("h","hh","hpp","hxx","c","cc","cpp","cxx","inl")
internal const val FILE_KIND=17
internal const val FOLDER_KIND=19

internal data class IncludePrefix(val directory:String,val name:String,val cpp:Boolean)

internal fun Document.includeAt(offset:Int):String? {
    if(!isLumen) return null
    val match=includeHead.matcher(text).region(offsets[offsets.line(offset)],text.length)
    if(!match.lookingAt() || offset !in match.start(2)..match.end(2) || text.getOrNull(match.end())!='"') return null
    return match.group(2).replace('\\','/').takeIf { it.isNotBlank() && !it.startsWith("//") }
}

internal fun Document.includePrefix():IncludePrefix? {
    if(!isLumen || !value.selection.collapsed) return null
    val match=includeHead.matcher(text).region(offsets[row],value.selection.end)
    if(!match.matches()) return null
    val path=match.group(2).replace('\\','/')
    val split=path.lastIndexOf('/')+1
    return IncludePrefix(path.substring(0,split),path.substring(split),match.group(1)!=null)
}

// Both lumenc and lumen-lsp run in the workspace directory, including for nested sources.
internal suspend fun IncludePrefix.entries(root:File):List<Suggestion> = withContext(Dispatchers.IO) {
    val items=mutableListOf<Suggestion>()
    // Typing in a document should never initiate a connection to a UNC share.
    if(directory.startsWith("//")) return@withContext emptyList()
    try {
        val folder=root.toPath().resolve(directory).normalize()
        Files.newDirectoryStream(folder).use { paths ->
            for(path in paths) {
                ensureActive()
                val file=path.fileName.toString()
                if(!file.startsWith(name,ignoreCase=true) || file.startsWith('.') && !name.startsWith('.')) continue
                if(Files.isDirectory(path)) items.add(Suggestion("$file/","folder",FOLDER_KIND))
                else if(Files.isRegularFile(path)) items.add(Suggestion(file,"file",FILE_KIND))
                if(items.size>=256) break
            }
        }
    } catch(_:IOException) { return@withContext emptyList() }
      catch(_:java.nio.file.DirectoryIteratorException) { return@withContext emptyList() }
      catch(_:InvalidPathException) { return@withContext emptyList() }
      catch(_:SecurityException) { return@withContext emptyList() }
    val preferred=if(cpp) cppExtensions else setOf("lm")
    items.sortedWith(compareBy<Suggestion> {
        when {
            it.kind==FOLDER_KIND -> 0
            it.name.substringAfterLast('.',"").lowercase() in preferred -> 1
            else -> 2
        }
    }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}
