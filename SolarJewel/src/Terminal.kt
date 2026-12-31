package solar

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.jediterm.core.Color as TermColor
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.ProcessTtyConnector
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.emulator.ColorPalette
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.TerminalActionProvider
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.JediTermSearchComponent
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import com.jediterm.terminal.ui.settings.SettingsProvider
import com.pty4j.PtyProcess
import com.pty4j.PtyProcessBuilder
import com.pty4j.WinSize
import kotlinx.coroutines.*
import java.awt.Dimension
import java.awt.Font
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.*
import javax.swing.plaf.basic.BasicScrollBarUI

enum class ShellProfile(val label:String) {
    PowerShell("PowerShell"), Cmd("CMD");

    fun command():List<String> {
        val system=File(System.getenv("SystemRoot") ?: "C:\\Windows","System32")
        return when(this) {
            PowerShell -> {
                val pwsh=System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                    .filter { it.isNotBlank() }.map { File(it.trim('"'),"pwsh.exe") }
                    .firstOrNull { it.isAbsolute && it.isFile }
                listOf((pwsh ?: system.resolve("WindowsPowerShell/v1.0/powershell.exe")).path,"-NoLogo","-NoProfile")
            }
            Cmd -> listOf(system.resolve("cmd.exe").path,"/D","/K","chcp 65001>nul")
        }
    }
}

class TerminalTabs(private val w:Workspace) {
    // Initial placement and subsequent reparenting can both recreate Swing hosts.
    // Only the last requested terminal may reclaim focus when several remount.
    var focusTarget by mutableStateOf<TerminalSession?>(null)
    val items=mutableStateListOf<TerminalSession>()
    // A shell has one presentation at a time. Moving it never recreates its PTY.
    val docked get()=items.filter { w.panes.owner(it)==null }
    var selected by mutableStateOf<TerminalSession?>(null)
        private set

    fun open(profile:ShellProfile=ShellProfile.PowerShell,group:TabGroup?=null) {
        val name=generateSequence(1) { it+1 }.map { if(it==1) profile.label else profile.label+" "+it }
            .first { name -> items.none { it.title==name } }
        val tab=TerminalSession(w,name,profile::command)
        items+=tab
        if(group==null) select(tab) else w.dropTab(tab,group,null)
    }
    fun select(tab:TerminalSession) {
        if(tab !in items) return
        val group=w.panes.owner(tab)
        if(group!=null) {
            group.select(tab)
            w.focusGroup(group)
        } else selected=tab
        tab.focus()
    }
    fun leaveDock(tab:TerminalSession) {
        if(selected!==tab) return
        selected=docked.firstOrNull()
        if(selected==null && w.bottom==Bottom.Terminal) w.bottom=null
    }
    fun openInEditor(tab:TerminalSession) {
        if(tab in docked) w.dropTab(tab,w.panes.current,null)
    }
    fun dock(tab:TerminalSession) {
        if(tab !in items) return
        w.panes.remove(tab)
        w.bottom=Bottom.Terminal
        select(tab)
    }
    fun restart(tab:TerminalSession) {
        val index=items.indexOf(tab)
        if(index<0) return
        val group=w.panes.owner(tab)
        tab.dispose()
        val fresh=TerminalSession(w,tab.title,tab.command)
        items[index]=fresh
        if(group!=null) group.items[group.items.indexOf(tab)]=fresh
        select(fresh)
    }
    fun close(tab:TerminalSession) {
        if(!items.remove(tab)) return
        val current=w.panes.current.selected===tab
        w.panes.remove(tab)
        tab.dispose()
        if(current) w.activateCurrent()
        if(selected===tab) {
            leaveDock(tab)
            if(selected==null) w.activateCurrent() else selected?.focus()
        }
    }
    fun dispose() {
        items.forEach { it.dispose() }
        items.clear()
        selected=null
    }
}

private class SolarConnector(private val pty:PtyProcess,cmd:List<String>):
    ProcessTtyConnector(pty,Charsets.UTF_8,cmd) {
    private val name=cmd.first()
    override fun getName()=name
    // Both the emulator reaching EOF and a user closing the tab can close this connector.
    private val closed=AtomicBoolean()
    override fun close() {
        if(closed.compareAndSet(false,true)) super.close()
    }
    override fun resize(size:TermSize) {
        if(pty.isAlive && size.columns>0 && size.rows>0) {
            // A resize can race with the process exiting.
            runCatching { pty.winSize=WinSize(size.columns,size.rows) }
        }
    }
}

// The session owns the PTY and widget. A SwingPanel is only a temporary view of them.
class TerminalSession(private val w:Workspace,val title:String,val command:()->List<String>):EditorTab {
    override val name get()=title
    var widget by mutableStateOf<JediTermWidget?>(null)
        private set
    var exitCode by mutableStateOf<Int?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var stopped by mutableStateOf(false)
        private set
    val running get()=!stopped && error==null && exitCode==null
    private var connector:SolarConnector?=null
    private var disposed=false

    init {
        val dir=w.dir.absolutePath
        w.scope.launch {
            if(stopped || disposed) return@launch
            var pending:PtyProcess?=null
            try {
                val (child,cmd)=withContext(Dispatchers.IO) {
                    // Shell resolution may touch network drives listed in PATH.
                    val args=command()
                    val pty=PtyProcessBuilder(args.toTypedArray())
                        .setEnvironment(System.getenv()+mapOf("TERM" to "xterm-256color","COLORTERM" to "truecolor",
                            "TERM_PROGRAM" to "Solar","PYTHONUTF8" to "1"))
                        .setDirectory(dir).setInitialColumns(100).setInitialRows(24)
                        .setUseWinConPty(true).start()
                    pending=pty
                    pty to args
                }
                if(disposed || stopped) return@launch
                val view=SolarTerminal(TerminalSettings(w.prefs.colors,w.prefs.font,w.prefs.terminalSize))
                widget=view
                val tty=SolarConnector(child,cmd)
                connector=tty
                pending=null
                view.addListener {
                    // JediTerm notifies after draining the PTY, including the last line of short programs.
                    w.scope.launch {
                        val code=withContext(Dispatchers.IO) { child.waitFor() }
                        if(!disposed) {
                            exitCode=code
                            view.terminalPanel.setCursorVisible(false)
                            connector=null
                        }
                    }
                }
                view.createTerminalSession(tty)
                view.start()
            } catch(e:CancellationException) {
                throw e
            } catch(e:Throwable) {
                if(e !is Exception && e !is LinkageError) throw e
                connector?.close()
                connector=null
                widget?.close()
                widget=null
                error="Could not start "+title+"\n"+(e.message ?: e.javaClass.simpleName)
            } finally {
                // Cancellation can occur after start() but before the EDT receives its result.
                pending?.destroy()
            }
        }
    }

    fun applyAppearance(p:Palette,family:String,size:Int,dim:Int) {
        (widget as? SolarTerminal)?.apply {
            appearance(p,family,size)
            if(dimming!=dim) {dimming=dim;repaint()}
        }
    }
    fun focus() {
        w.terminal.focusTarget=this
        SwingUtilities.invokeLater { applyFocus() }
    }
    fun applyFocus() {
        if(w.terminal.focusTarget===this)
            widget?.terminalPanel?.takeIf { it.isShowing && !it.hasFocus() }?.requestFocusInWindow()
    }
    fun stop() {
        if(!running) return
        stopped=true
        connector?.close()
    }
    fun dispose() {
        if(disposed) return
        disposed=true
        if(w.terminal.focusTarget===this) w.terminal.focusTarget=null
        stop()
        widget?.close()
        widget=null
    }
}

private class TerminalSettings(@Volatile var colors:Palette,var family:String,var size:Int):DefaultSettingsProvider() {
    private val foreground=TerminalColor { TermColor(colors.fg.toArgb()) }
    private val background=TerminalColor { TermColor(colors.bg.toArgb()) }
    @Suppress("OVERRIDE_DEPRECATION") // JediTermWidget.createDefaultStyle still calls this API.
    override fun getDefaultStyle()=TextStyle(foreground,background)
    override fun getSelectionColor()=TextStyle(foreground,TerminalColor(TermColor(colors.selection.toArgb())))
    override fun getFoundPatternColor()=TextStyle(TerminalColor(TermColor(colors.onAccent.toArgb())),
        TerminalColor(TermColor(colors.accent.toArgb())))
    override fun getTerminalFont()=Font(family,Font.PLAIN,size).let {
        if(it.family=="Dialog") Font(Font.MONOSPACED,Font.PLAIN,size) else it
    }
    override fun getTerminalFontSize()=size.toFloat()
    override fun getBufferMaxLinesCount()=10000
    override fun audibleBell()=false
    override fun useInverseSelectionColor()=false
    override fun copyOnSelect()=false
    override fun pasteOnMiddleMouseClick()=false

    private val ansi=object:ColorPalette() {
        override fun getForegroundByColorIndex(index:Int)=swatches[index]
        override fun getBackgroundByColorIndex(index:Int)=swatches[index]
    }
    @Volatile var swatches=swatches(colors)
    override fun getTerminalColorPalette():ColorPalette=ansi

    fun swatches(p:Palette):Array<TermColor> {
        val names=listOf("black","red","green","yellow","blue","magenta","cyan","white")
        val defaults=listOf(p.bg,p.red,p.green,p.warn,p.accent,Color(0xffc77dce),Color(0xff48b7c4),p.fg)
        return Array(16) { i ->
            val key=names[i%8]
            val normal=if(i%8==0) p.bg else p.terminal(key,defaults[i%8])
            val color=if(i<8) normal else p.terminal("bright_"+key,if(i==8) p.muted else normal)
            TermColor(color.toArgb())
        }
    }
}

private fun JComponent.applyTerminalColors(p:Palette) {
    foreground=java.awt.Color(p.fg.toArgb())
    background=java.awt.Color(p.panel.toArgb())
    if(this is JTextField) {
        caretColor=foreground
        selectionColor=java.awt.Color(p.selection.toArgb())
        selectedTextColor=foreground
    }
    components.filterIsInstance<JComponent>().forEach { it.applyTerminalColors(p) }
}

private class SolarTerminal(private val settings:TerminalSettings):JediTermWidget(100,24,settings) {
    private inner class Panel(provider:SettingsProvider,buffer:TerminalTextBuffer,style:StyleState):
        TerminalPanel(provider,buffer,style) {
        fun updateFont()=reinitFontAndResize()
        override fun createPopupMenu(provider:TerminalActionProvider)=super.createPopupMenu(provider).apply {
            applyTerminalColors(settings.colors)
        }
    }
    override fun createTerminalPanel(provider:SettingsProvider,style:StyleState,buffer:TerminalTextBuffer):TerminalPanel =
        Panel(provider,buffer,style)

    override fun createSearchComponent():JediTermSearchComponent=super.createSearchComponent().also {
        it.component.applyTerminalColors(settings.colors)
    }

    override fun createScrollBar()=JScrollBar().apply {
        preferredSize=Dimension(10,0)
        setUI(object:BasicScrollBarUI() {
            override fun createIncreaseButton(orientation:Int)=JButton().apply { preferredSize=Dimension() }
            override fun createDecreaseButton(orientation:Int)=createIncreaseButton(orientation)
            override fun paintTrack(g:java.awt.Graphics,c:JComponent,r:java.awt.Rectangle) {
                g.color=c.background
                g.fillRect(r.x,r.y,r.width,r.height)
            }
            override fun paintThumb(g:java.awt.Graphics,c:JComponent,r:java.awt.Rectangle) {
                if(scrollbar.visibleAmount>=scrollbar.maximum-scrollbar.minimum) return
                g.color=c.foreground
                g.fillRoundRect(r.x+1,r.y,r.width-2,r.height,8,8)
            }
        })
    }

    var dimming=0
    override fun paintChildren(g:java.awt.Graphics) {
        super.paintChildren(g)
        if(dimming!=0) {
            g.color=java.awt.Color(background.red,background.green,background.blue,dimming)
            g.fillRect(0,0,width,height)
        }
    }
    override fun paintComponent(g:java.awt.Graphics) {
        // The native cutout and the Swing clip round independently at HiDPI.
        // Cover the narrow rim they can leave exposed, without moving the text.
        val rim=g.create()
        try {
            rim.setClip(-1,-1,width+2,height+2)
            rim.color=background
            rim.fillRect(-1,-1,width+2,1)
            rim.fillRect(-1,height,width+2,1)
            rim.fillRect(-1,0,1,height)
            rim.fillRect(width,0,1,height)
        } finally { rim.dispose() }
        super.paintComponent(g)
    }

    private var applied:Palette?=null
    override fun addNotify() {
        super.addNotify()
        parent.background=background
    }
    fun appearance(p:Palette,family:String,size:Int) {
        if(applied!==p) {
            applied=p
            settings.colors=p
            settings.swatches=settings.swatches(p)
            background=java.awt.Color(p.bg.toArgb())
            parent?.background=background
            terminalPanel.parent.components.filterIsInstance<JScrollBar>().forEach {
                it.background=background
                it.foreground=java.awt.Color(p.muted.toArgb() and 0xffffff or 0x66000000,true)
            }
            terminalPanel.repaint()
        }
        if(settings.family!=family || settings.size!=size) {
            settings.family=family
            settings.size=size
            (terminalPanel as Panel).updateFont()
        }
    }
}
