@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")
package solar

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.styling.dark
import org.jetbrains.jewel.intui.standalone.styling.light
import org.jetbrains.jewel.ui.component.styling.IconButtonColors
import org.jetbrains.jewel.ui.component.styling.IconButtonMetrics
import org.jetbrains.jewel.ui.component.styling.IconButtonStyle
import org.jetbrains.jewel.ui.theme.iconButtonStyle
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.MenuScope
import org.jetbrains.jewel.ui.component.PopupMenu
import org.jetbrains.jewel.ui.component.TextField
import org.jetbrains.jewel.ui.component.Tooltip

val LocalPalette=staticCompositionLocalOf<Palette> { error("Missing theme") }
val palette:Palette @Composable get()=LocalPalette.current
val codeFont:FontFamily @Composable get()=LocalCodeFont.current
val LocalCodeFont=staticCompositionLocalOf<FontFamily> { FontFamily.Monospace }

enum class Glyph(val path:String) {
    Back("general/left"), Forward("general/right"), Pin("general/pin"), Pinned("general/pinSelected"),
    Menu("general/menu"), Folder("nodes/folder"), Files("toolwindows/project"),
    Search("general/search"), Find("toolwindows/find"), Bookmark("toolwindows/bookmarks"),
    Gear("general/settings"), Terminal(""), Plus("general/add"), Minus("general/remove"),
    Close("general/closeSmall"), Play("run/run"), Stop("run/stop"), Arrow("general/chevronRight"),
    Down("general/chevronDown"), Check("general/greenCheckmark"), Camera(""), Code("fileTypes/cpp"),
    Split("general/splitVertically"), Alert("toolwindows/problems"), Save("general/save"),
    File("fileTypes/text"), Tree("toolwindows/structure"), Refresh("general/refresh"),
    More("general/moreVertical"), Root("nodes/ideaProject"), Run("toolwindows/run"),
    Build("toolwindows/build"), Git("toolwindows/vcs"), Lock("general/locked"), Unlock("general/unlocked"),
    Up("general/chevronUp"), Clear("general/delete"), Locate("general/locate"), Collapse("general/collapseAll"),
    Function("nodes/function"), Lumen("fileTypes/lumen"), Json("fileTypes/json"), Markdown("fileTypes/markdown"),
    Config("fileTypes/config"), Html("fileTypes/html"), Script("fileTypes/shell")
}

// Load only the SVG resources. Loading the whole IDE on the application classpath
// would also install IntelliJ's application services and event dispatcher.
private val iconArchive by lazy { java.util.zip.ZipFile(System.getProperty("solar.icons")) }
private val iconCache=mutableMapOf<Triple<Glyph,Float,Boolean>,androidx.compose.ui.graphics.painter.Painter>()
private fun painter(g:Glyph,density:Density,dark:Boolean) = iconCache.getOrPut(Triple(g,density.density,dark)) {
    val name=if(g==Glyph.Lumen) {
        val svg=home.resolve("Solar/files_icons/lumen.svg")
        if(svg.isFile) return@getOrPut svg.inputStream().use { androidx.compose.ui.res.loadSvgPainter(it,density) }
        "expui/"+Glyph.File.path
    } else "expui/"+g.path
    val variants=if(dark) listOf("_dark.svg",".svg") else listOf(".svg","_dark.svg")
    val entry=variants.firstNotNullOf { iconArchive.getEntry(name+it) }
    iconArchive.getInputStream(entry).use { androidx.compose.ui.res.loadSvgPainter(it,density) }
}

@Composable fun IconLine(g:Glyph,tint:Color=Color.Unspecified,size:Int=Ui.icon) {
    if(g.path.isNotEmpty()) {
        val density=androidx.compose.ui.platform.LocalDensity.current
        val p=palette
        val ink=when {
            tint!=Color.Unspecified -> tint
            g==Glyph.Lumen && !p.dark -> Color(0xFFAD6000)
            // Preserve separate strokes and fills in the light/dark artwork.
            g.path.startsWith("fileTypes/") || g.path.startsWith("nodes/") || g.path.startsWith("run/") -> Color.Unspecified
            g==Glyph.Check -> p.green
            else -> p.fg
        }
        org.jetbrains.jewel.ui.component.Icon(remember(g,density,p.dark) { painter(g,density,p.dark) },null,Modifier.size(size.dp),ink)
        return
    }
    val path=remember(g) {
        val data=when(g) {
            Glyph.Camera -> "M3 7H7L9 4H15L17 7H21Q22 7 22 8V18Q22 20 20 20H4Q2 20 2 18V8Q2 7 3 7ZM16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13"
            else -> "M4 3H20Q22 3 22 5V19Q22 21 20 21H4Q2 21 2 19V5Q2 3 4 3ZM6 8L10 12L6 16M12 16H17"
        }
        PathParser().parsePathString(data).toPath()
    }
    val ink=if(tint==Color.Unspecified) palette.fg else tint
    Canvas(Modifier.size(size.dp)) {
        scale(this.size.width/24f,this.size.height/24f,pivot=androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(path,ink,style=Stroke(1.6f,cap=StrokeCap.Round,join=StrokeJoin.Round))
        }
    }
}

@Composable fun Txt(s:String,mod:Modifier=Modifier,c:Color=palette.fg,size:Int=13,bold:Boolean=false) {
    Text(s,mod,color=c,fontSize=(size+LocalUiSize.current-13).sp,fontWeight=if(bold) FontWeight.SemiBold else FontWeight.Normal,
        maxLines=1,overflow=TextOverflow.Ellipsis)
}
@Composable fun HRule()=Box(Modifier.fillMaxWidth().height(1.dp).background(palette.line))
@Composable fun VRule()=Box(Modifier.fillMaxHeight().width(1.dp).background(palette.line))

@Composable fun Modifier.pick(active:Boolean=false,action:()->Unit):Modifier {
    val interaction=remember { MutableInteractionSource() }
    val hot by interaction.collectIsHoveredAsState()
    val p=palette
    val bg by animateColorAsState(when { active -> p.listHighlight; hot -> p.hover;else -> Color.Transparent })
    return this.background(bg).hoverable(interaction).clickable(interaction,null,onClick=action)
}

internal val LocalOnBackdrop=staticCompositionLocalOf { false }

@Composable internal fun toolButtonStyle(active:Boolean=false,overBlur:Boolean=LocalOnBackdrop.current):IconButtonStyle {
    val base=JewelTheme.iconButtonStyle
    val p=palette
    if(!active && !overBlur) return base
    return remember(base,p,active,overBlur) {
        val normal=if(active) p.accent else Color.Transparent
        // Keep the acrylic visible under Jewel's hover fill without fading the glyph.
        val hover=when {
            !active -> p.fg.copy(if(p.dark) .12f else .09f)
            overBlur -> p.accent.copy(.86f)
            else -> p.onAccent.copy(.08f).compositeOver(normal)
        }
        val press=when {
            !active -> p.fg.copy(if(p.dark) .19f else .15f)
            overBlur -> p.accent.copy(.76f)
            else -> p.onAccent.copy(.14f).compositeOver(normal)
        }
        val hoverBorder=if(overBlur) Color.Transparent else base.colors.borderHovered
        val pressBorder=if(overBlur) Color.Transparent else base.colors.borderPressed
        val colors=if(p.dark) IconButtonColors.dark(background=normal,backgroundFocused=normal,
            backgroundHovered=hover,backgroundPressed=press,borderHovered=hoverBorder,borderPressed=pressBorder)
        else IconButtonColors.light(background=normal,backgroundFocused=normal,
            backgroundHovered=hover,backgroundPressed=press,borderHovered=hoverBorder,borderPressed=pressBorder)
        IconButtonStyle(colors,base.metrics)
    }
}

@Composable internal fun HeaderTool(g:Glyph,label:String,action:()->Unit) {
    Tool(g,label,style=toolButtonStyle(overBlur=true),action=action)
}

@Composable internal fun TabCloseButton(label:String,action:()->Unit) {
    val base=toolButtonStyle(overBlur=true)
    val style=remember(base) {
        val metrics=base.metrics
        IconButtonStyle(base.colors,IconButtonMetrics(CornerSize(50),metrics.borderWidth,metrics.padding,metrics.minSize))
    }
    Tool(Glyph.Close,label,dim=Ui.closeButton,color=palette.muted,hoverColor=palette.accent,style=style,action=action)
}

@Composable fun Tool(g:Glyph,label:String,active:Boolean=false,dim:Int=Ui.toolButton,color:Color=Color.Unspecified,
                     hoverColor:Color=Color.Unspecified,style:IconButtonStyle=toolButtonStyle(active),action:()->Unit) {
    val p=palette
    Tooltip(tooltip={ Text(label) }) {
        org.jetbrains.jewel.ui.component.IconButton(onClick=action,focusable=false,style=style,
            modifier=Modifier.size(dim.dp).clip(Ui.controlShape)
                .semantics { contentDescription=label }) { state ->
            val ink=when {
                active -> p.onAccent
                hoverColor!=Color.Unspecified && (state.isHovered || state.isPressed) -> hoverColor
                else -> color
            }
            IconLine(g,ink,when { dim>=Ui.toolbarButton -> 20;dim<Ui.toolButton -> 14;else -> Ui.icon })
        }
    }
}

@Composable fun Field(value:String,hint:String,mod:Modifier=Modifier,change:(String)->Unit) {
    var state by remember { mutableStateOf(TextFieldValue(value)) }
    val v=if(state.text==value) state else TextFieldValue(value,TextRange(value.length))
    TextField(value=v,onValueChange={ state=it;change(it.text) },modifier=mod,
        placeholder={ Text(hint,color=palette.muted) })
}
@Composable fun CardPanel(mod:Modifier,background:Color=palette.panel,border:Color=palette.line,
                          content:@Composable ColumnScope.()->Unit) {
    Column(mod.popupSurface(background,border).padding(Ui.gap),content=content)
}
@Composable fun MenuList(close:()->Unit,content:MenuScope.()->Unit) {
    PopupMenu(onDismissRequest={ close();true },horizontalAlignment=Alignment.Start,content=content)
}

fun MenuScope.command(label:String,shortcut:String="",action:()->Unit) {
    selectableItem(selected=false,keybinding=if(shortcut.isEmpty()) emptySet() else setOf(shortcut),
        onClick=action) { Text(label) }
}

@Composable fun Option(label:String,shortcut:String="",action:()->Unit) {
    Row(Modifier.fillMaxWidth().height(31.dp).clip(RoundedCornerShape(5.dp)).pick(action=action)
        .padding(horizontal=10.dp),verticalAlignment=Alignment.CenterVertically) {
        Txt(label,Modifier.weight(1f))
        Txt(shortcut,c=palette.muted,size=12)
    }
}
@Composable fun FileBadge(name:String) {
    val icon=when(name.substringAfterLast('.',"").lowercase()) {
        "md" -> Glyph.Markdown
        "cpp","hpp","h","c","cc" -> Glyph.Code
        "json" -> Glyph.Json
        "html" -> Glyph.Html
        "ini","toml","yaml" -> Glyph.Config
        "cmd","ps1","sh","bat" -> Glyph.Script
        "lm" -> Glyph.Lumen
        "kt","kts","py" -> null
        else -> Glyph.File
    }
    if(icon!=null) { IconLine(icon);return }
    val (word,color)=when(name.substringAfterLast('.',"").lowercase()) {
        "kt","kts" -> "K" to palette.terminal("magenta",palette.style("type"))
        "py" -> "Py" to palette.terminal("blue")
        else -> "" to palette.muted
    }
    Box(Modifier.size(17.dp).clip(RoundedCornerShape(4.dp)).background(color.copy(.13f)),contentAlignment=Alignment.Center) {
        if(word.isNotEmpty()) Txt(word,c=color,size=10,bold=true) else IconLine(Glyph.File,color,13)
    }
}
