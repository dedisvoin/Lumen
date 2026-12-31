package solar

import androidx.compose.runtime.*
import androidx.compose.ui.awt.ComposeWindow
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinUser.GWL_EXSTYLE
import com.sun.jna.platform.win32.WinUser.SM_CYVIRTUALSCREEN
import com.sun.jna.platform.win32.WinUser.WS_EX_TRANSPARENT
import com.sun.jna.platform.win32.WinDef.*
import com.sun.jna.win32.StdCallLibrary
import org.jetbrains.skiko.GraphicsApi
import org.jetbrains.skiko.SkiaLayer
import java.awt.AWTEvent
import java.awt.Canvas
import java.awt.Color
import java.awt.Container
import java.awt.EventQueue
import java.awt.Rectangle
import java.awt.event.AWTEventListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.PaintEvent
import java.awt.event.WindowEvent

private interface Dwm : StdCallLibrary {
    fun DwmSetWindowAttribute(hwnd:HWND,attribute:Int,value:Pointer,size:Int):Int
    fun DwmExtendFrameIntoClientArea(hwnd:HWND,margins:Pointer):Int
}

private interface Gdi : StdCallLibrary {
    fun PatBlt(dc:HDC,x:Int,y:Int,width:Int,height:Int,operation:Int):Boolean
}

private const val IMMERSIVE_DARK_MODE=20
private const val SYSTEM_BACKDROP_TYPE=38
private const val TRANSIENT_WINDOW=3
private const val BLACKNESS=0x00000042
private const val BOTTOM_MARGIN_OFFSET=12L // MARGINS.cyBottomHeight

private fun Container.skiaLayer():SkiaLayer? {
    if(this is SkiaLayer) return this
    return components.filterIsInstance<Container>().firstNotNullOfOrNull { it.skiaLayer() }
}

// The DirectComposition surface must be created with alpha, before addNotify.
// Keep the decorated JFrame and the JBR title bar for native dragging and Snap.
fun ComposeWindow.prepareBackdrop() {
    if(!System.getProperty("os.name").startsWith("Windows 11") ||
        System.getenv("SOLAR_BLUR")=="0") return
    val layer=skiaLayer() ?: return
    if(layer.renderApi!=GraphicsApi.DIRECT3D || layer.components.none { it is Canvas }) return
    // Ensure native input routing is available before creating an alpha surface.
    try {
        User32.INSTANCE
    } catch(e:LinkageError) {
        System.err.println("Windows backdrop unavailable: "+e.message)
        return
    }
    layer.transparency=true
    layer.background=Color(0,0,0,0)
}

private class Acrylic(private val window:ComposeWindow,private val canvas:Canvas) : ComponentAdapter(), AWTEventListener {
    private val dwm by lazy { Native.load("dwmapi",Dwm::class.java) }
    private val gdi by lazy { Native.load("gdi32",Gdi::class.java) }
    private val user=User32.INSTANCE
    private var queued=false
    private var dirty:Rectangle?=null
    private var frameHeight=0

    // Skiko enables WS_EX_TRANSPARENT on its Direct3D child. Keep the alpha
    // surface, but let JBR route title bar events to the Compose canvas.
    private fun inputCanvas():HWND {
        val child=HWND(Native.getComponentPointer(canvas))
        val style=user.GetWindowLong(child,GWL_EXSTYLE)
        if(style and WS_EX_TRANSPARENT!=0)
            user.SetWindowLong(child,GWL_EXSTYLE,style and WS_EX_TRANSPARENT.inv())
        return child
    }

    fun enable(dark:Boolean,customTitleBar:Boolean):Boolean {
        inputCanvas()
        val hwnd=HWND(Native.getWindowPointer(window))
        Memory(16).use { value ->
            value.setInt(0,if(dark) 1 else 0)
            dwm.DwmSetWindowAttribute(hwnd,IMMERSIVE_DARK_MODE,value,4)
            value.setInt(0,TRANSIENT_WINDOW)
            if(dwm.DwmSetWindowAttribute(hwnd,SYSTEM_BACKDROP_TYPE,value,4)!=0) return false
            if(!customTitleBar) {
                value.setMemory(0,16,(-1).toByte())
                if(dwm.DwmExtendFrameIntoClientArea(hwnd,value)!=0) return false
                frameHeight=Int.MAX_VALUE
            }
        }
        return clearUnderlay()
    }

    // Keep WS_CAPTION intact for native maximize/restore animations. Extending
    // glass from the bottom leaves the top margin at zero, so only JBR draws
    // caption buttons. Cover the desktop up front, including during maximize.
    private fun extendFromBottom(height:Int):Boolean {
        val extent=maxOf(height,user.GetSystemMetrics(SM_CYVIRTUALSCREEN))
        Memory(16).use { margins ->
            margins.clear()
            margins.setInt(BOTTOM_MARGIN_OFFSET,extent)
            val hwnd=HWND(Native.getWindowPointer(window))
            if(dwm.DwmExtendFrameIntoClientArea(hwnd,margins)!=0) return false
        }
        frameHeight=extent
        return true
    }

    // The AWT canvas has its own GDI backing below Skia. A zeroed backing lets
    // DWM show through the transparent areas even after the canvas is resized.
    private fun clearUnderlay(area:Rectangle?=null):Boolean {
        if(!canvas.isShowing) return false
        val child=inputCanvas()
        val bounds=RECT()
        if(!user.GetClientRect(child,bounds)) return false
        if(bounds.bottom>frameHeight && !extendFromBottom(bounds.bottom)) return false
        val pixels=Rectangle(bounds.right,bounds.bottom)
        if(area!=null) {
            // AWT reports logical units. Round outwards to cover fractional DPI edges.
            val rect=canvas.graphicsConfiguration.defaultTransform.createTransformedShape(area).bounds
            rect.grow(1,1)
            Rectangle.intersect(pixels,rect,pixels)
            if(pixels.isEmpty) return true
        }
        val dc=user.GetDC(child) ?: return false
        return try { gdi.PatBlt(dc,pixels.x,pixels.y,pixels.width,pixels.height,BLACKNESS) }
        finally { user.ReleaseDC(child,dc) }
    }

    override fun componentShown(e:ComponentEvent) = refresh()
    override fun componentResized(e:ComponentEvent) = refresh()
    // Swing leaves its previous pixels under the transparent Skia surface when
    // a terminal moves or shrinks. Clear each exposed strip after native paint.
    override fun eventDispatched(event:AWTEvent) {
        when(event.id) {
            PaintEvent.PAINT -> if(event.source===canvas) refresh((event as PaintEvent).updateRect)
            WindowEvent.WINDOW_ACTIVATED,WindowEvent.WINDOW_DEACTIVATED -> if(event.source===window) refresh()
        }
    }

    fun refresh(area:Rectangle?=null) {
        if(queued) {
            // A full refresh takes precedence over pending partial repaints.
            dirty=if(area==null) null else dirty?.union(area)
            return
        }
        dirty=area?.let { Rectangle(it) }
        queued=true
        EventQueue.invokeLater {
            queued=false
            if(canvas.isShowing) clearUnderlay(dirty)
        }
    }
}

@Composable fun rememberBackdrop(window:ComposeWindow,dark:Boolean,customTitleBar:Boolean):Boolean {
    var enabled by remember(window,dark,customTitleBar) { mutableStateOf(false) }
    DisposableEffect(window,dark,customTitleBar) {
        val layer=window.skiaLayer()
        val canvas=layer?.components?.filterIsInstance<Canvas>()?.firstOrNull()
        var acrylic:Acrylic?=null
        fun install() {
            if(layer?.transparency!=true || canvas==null || !canvas.isShowing ||
                acrylic!=null || layer.renderApi!=GraphicsApi.DIRECT3D) return
            try {
                val effect=Acrylic(window,canvas)
                if(effect.enable(dark,customTitleBar)) {
                    acrylic=effect
                    enabled=true
                    canvas.addComponentListener(effect)
                    window.toolkit.addAWTEventListener(effect,AWTEvent.PAINT_EVENT_MASK or AWTEvent.WINDOW_EVENT_MASK)
                    effect.refresh()
                }
            } catch(e:LinkageError) {
                System.err.println("Windows backdrop unavailable: "+e.message)
            } catch(e:Exception) {
                System.err.println("Windows backdrop unavailable: "+e.message)
            }
        }
        val listener=object:ComponentAdapter() {
            override fun componentShown(e:ComponentEvent) = install()
        }
        window.addComponentListener(listener)
        install()
        onDispose {
            window.removeComponentListener(listener)
            acrylic?.let {
                window.toolkit.removeAWTEventListener(it)
                canvas?.removeComponentListener(it)
            }
        }
    }
    return enabled
}
