package ar.com.ferreteriadnjr.morsis

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Toca "Enviar" en WhatsApp por el dueño, SOLO para los mensajes nuevos que confirmó por voz en Morsis.
 *  - Android solo le pasa eventos de WhatsApp (res/xml/accesibilidad.xml → packageNames). No mira ni toca otras apps.
 *  - Solo actúa durante 15 segundos después de que Morsis abrió ese chat, y solo si el texto escrito en el chat es
 *    exactamente el que se confirmó. Fuera de eso no hace nada.
 *  - Se puede pausar desde Morsis (Ajustes → WhatsApp) sin desactivar el permiso.
 */
class EnviadorWhatsapp : AccessibilityService() {

    companion object {
        @Volatile var instancia: EnviadorWhatsapp? = null
        @Volatile private var armadoHasta = 0L
        @Volatile private var esperado = ""
        @Volatile private var listo: CountDownLatch? = null
        @Volatile private var salio = false

        fun activo(ctx: Context): Boolean {
            val s = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return instancia != null && s.contains(ctx.packageName + "/")
        }
        fun pausado(ctx: Context) = ctx.getSharedPreferences("morsis", Context.MODE_PRIVATE).getBoolean("envioPausado", false)
        fun pausar(ctx: Context, si: Boolean) { ctx.getSharedPreferences("morsis", Context.MODE_PRIVATE).edit().putBoolean("envioPausado", si).apply() }
        fun abrirPermiso(ctx: Context) { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }

        /** Abre el chat con el texto y espera hasta 15 s a que se toque "Enviar". true si salió. */
        fun enviar(abrir: Intent, texto: String): Boolean {
            val s = instancia ?: return false
            esperado = texto.trim(); salio = false
            val l = CountDownLatch(1); listo = l
            armadoHasta = System.currentTimeMillis() + 15_000
            try { s.startActivity(abrir.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { armadoHasta = 0; return false }
            l.await(16, TimeUnit.SECONDS)
            armadoHasta = 0
            return salio
        }
    }

    override fun onServiceConnected() { instancia = this }
    override fun onDestroy() { instancia = null; super.onDestroy() }
    override fun onInterrupt() { }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (System.currentTimeMillis() > armadoHasta) return
        val pkg = e?.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return
        val raiz = rootInActiveWindow ?: return
        // El texto del cuadro de escribir tiene que ser exactamente el confirmado (si no, no se toca nada)
        val entrada = raiz.findAccessibilityNodeInfosByViewId("$pkg:id/entry").firstOrNull()
        val escrito = entrada?.text?.toString()?.trim() ?: return
        if (escrito != esperado) return
        val boton = raiz.findAccessibilityNodeInfosByViewId("$pkg:id/send").firstOrNull()
            ?: buscarPorDescripcion(raiz, setOf("enviar", "send"))
            ?: return
        if (boton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            armadoHasta = 0; salio = true
            listo?.countDown()
            performGlobalAction(GLOBAL_ACTION_HOME)   // deja el celu en la pantalla de inicio
        }
    }

    private fun buscarPorDescripcion(n: AccessibilityNodeInfo, que: Set<String>): AccessibilityNodeInfo? {
        if (n.contentDescription?.toString()?.lowercase()?.trim() in que && n.isClickable) return n
        for (i in 0 until n.childCount) { val h = n.getChild(i) ?: continue; buscarPorDescripcion(h, que)?.let { return it } }
        return null
    }
}
