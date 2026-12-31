package solar

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonParser
import org.jetbrains.jewel.foundation.BorderColors
import org.jetbrains.jewel.foundation.GlobalColors
import org.jetbrains.jewel.foundation.OutlineColors
import org.jetbrains.jewel.foundation.TextColors
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.foundation.theme.ThemeIconData
import org.jetbrains.jewel.intui.standalone.styling.*
import org.jetbrains.jewel.intui.standalone.theme.*
import org.jetbrains.jewel.ui.ComponentStyling
import org.jetbrains.jewel.ui.component.styling.*

internal object Ui {
    val titleHeight=44.dp
    val headerHeight=40.dp
    val statusHeight=26.dp
    val tabHeight=30.dp
    val gap=6.dp
    val headerInset=10.dp
    const val toolbarButton=32
    const val toolButton=26
    const val closeButton=18
    const val icon=16
    val surfaceShape=RoundedCornerShape(10.dp)
    val controlShape=RoundedCornerShape(6.dp)
    val popupShape=RoundedCornerShape(8.dp)
    val popupElevation=12.dp
}

@Composable internal fun Modifier.panelHeader(inset:androidx.compose.ui.unit.Dp=Ui.headerInset)=
    fillMaxWidth().height(Ui.headerHeight).background(palette.toolWindow).padding(horizontal=inset)

@Composable internal fun Modifier.tabSurface(selected:Boolean,focused:Boolean,hovered:Boolean=false):Modifier {
    val p=palette
    val fill=when {
        selected && focused -> p.tab
        selected -> p.inactiveTab
        hovered -> p.hover
        else -> Color.Transparent
    }
    val base=height(Ui.tabHeight).clip(Ui.controlShape).background(fill)
    return if(selected && focused) base.border(1.dp,p.focusBorder,Ui.controlShape) else base
}

internal fun Modifier.popupSurface(background:Color,border:Color)=
    shadow(Ui.popupElevation,Ui.popupShape,clip=true).background(background).border(1.dp,border,Ui.popupShape)

private fun Palette.buttonColors(primary:Boolean):ButtonColors {
    val base=if(primary) accent else panel
    val text=if(primary) onAccent else fg
    val normal=SolidColor(base)
    val outline=SolidColor(if(primary) accent else line)
    val focus=SolidColor(accent)
    return ButtonColors(normal,SolidColor(active),normal,
        SolidColor(text.copy(.16f).compositeOver(base)),SolidColor(text.copy(.08f).compositeOver(base)),
        text,muted,text,text,text,outline,SolidColor(line),focus,focus,focus)
}

private fun Palette.components():ComponentStyling {
    val field=TextFieldColors(bg,active,bg,bg,bg,fg,muted,fg,fg,fg,line,line,accent,accent,muted,
        accent,muted,accent,accent,accent,muted)
    val area=TextAreaColors(bg,active,bg,bg,bg,fg,muted,fg,fg,fg,line,line,accent,accent,muted,
        accent,muted,accent,accent,accent,muted)
    val tooltip=TooltipColors(panel,fg,line,Color.Black.copy(.24f))
    val checkbox=CheckboxColors(fg,muted,accent)
    val menu=MenuColors(panel,line,Color.Black.copy(.24f),MenuItemColors(
        Color.Transparent,Color.Transparent,selection,selection,selection,
        fg,muted,fg,fg,fg,fg,muted,fg,fg,fg,muted,muted,fg,fg,fg,line))
    return if(dark) ComponentStyling.dark(
        menuStyle=MenuStyle.dark(colors=menu),
        textFieldStyle=TextFieldStyle.dark(field),textAreaStyle=TextAreaStyle.dark(area),
        defaultButtonStyle=ButtonStyle.Default.dark(buttonColors(true)),
        outlinedButtonStyle=ButtonStyle.Outlined.dark(buttonColors(false)),
        tooltipStyle=TooltipStyle.dark(tooltip),checkboxStyle=CheckboxStyle.dark(checkbox))
    else ComponentStyling.light(
        menuStyle=MenuStyle.light(colors=menu),
        textFieldStyle=TextFieldStyle.light(field),textAreaStyle=TextAreaStyle.light(area),
        defaultButtonStyle=ButtonStyle.Default.light(buttonColors(true)),
        outlinedButtonStyle=ButtonStyle.Outlined.light(buttonColors(false)),
        tooltipStyle=TooltipStyle.light(tooltip),checkboxStyle=CheckboxStyle.light(checkbox))
}

private fun Palette.definition(font:androidx.compose.ui.text.font.FontFamily,size:Int) = run {
    val colors=GlobalColors(BorderColors(line,accent,line),OutlineColors(accent,warn,red,warn,red),
        TextColors(fg,fg,muted,muted,muted,red,warn),panel,bg)
    // Jewel paints the check mark and its frame from separate SVG palette keys.
    val base=if(dark) JewelTheme.darkThemeDefinition() else JewelTheme.lightThemeDefinition()
    val text=base.defaultTextStyle.copy(fontFamily=font,fontSize=size.sp,lineHeight=(size+4).sp)
    fun Color.hex()="#%06X".format(toArgb() and 0xffffff)
    val icons=base.iconData
    val data=ThemeIconData(icons.iconOverrides,icons.colorPalette+mapOf(
        "Checkbox.Background.Default" to panel.hex(),
        "Checkbox.Border.Default" to muted.hex(),
        "Checkbox.Background.Selected" to accent.hex(),
        "Checkbox.Border.Selected" to accent.hex(),
        "Checkbox.Foreground.Selected" to onAccent.hex(),
        "Checkbox.Focus.Wide" to accent.hex()
    ),icons.selectionColorPalette)
    if(dark) JewelTheme.darkThemeDefinition(colors=colors,iconData=data,contentColor=fg,defaultTextStyle=text)
    else JewelTheme.lightThemeDefinition(colors=colors,iconData=data,contentColor=fg,defaultTextStyle=text)
}

internal val LocalUiSize=staticCompositionLocalOf {13}

@Composable fun SolarTheme(p:Palette,opts:Options,content:@Composable ()->Unit) {
    val size=opts.uiSize+3
    val font=remember(opts.uiFont) { editorFont(opts.uiFont) }
    val theme=remember(p,font,size) { p.definition(font,size) }
    val styling=remember(p) { p.components() }
    IntUiTheme(theme,styling) {
        val bars=LocalScrollbarStyle.current.copy(unhoverColor=p.fg.copy(.2f),hoverColor=p.fg.copy(.45f))
        CompositionLocalProvider(LocalPalette provides p,LocalUiSize provides size,LocalScrollbarStyle provides bars,
            LocalTextSelectionColors provides TextSelectionColors(p.accent,p.selection),content=content)
    }
}

val jetBrainsDark = Palette(JsonParser.parseString("""
{
  "name":"JetBrains Dark",
  "colors":{
    "editor_background":"191A1C","menu_background":"252629","foreground":"BCBEC4",
    "margin_foreground":"686B72","border":"35363A","accent":"7AB6FF","caret_line":"212225",
    "selection":"214283","warning":"E5B567","error":"F47477"
  },
  "styles":{
    "keyword":{"color":"CF8E6D"},"modifier":{"color":"CF8E6D"},"self":{"color":"CF8E6D"},
    "type":{"color":"C9A2EE"},"type_parameter":{"color":"B399DC"},
    "function_name":{"color":"56A8F5"},"macro_function":{"color":"D5B778"},
    "define_macro":{"color":"D5B778"},"number":{"color":"2AACB8"},
    "string":{"color":"6AAB73"},"comment":{"color":"82858B"}
  }
}""").asJsonObject)
