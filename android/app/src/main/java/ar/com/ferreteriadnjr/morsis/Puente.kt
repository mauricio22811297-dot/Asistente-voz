package ar.com.ferreteriadnjr.morsis

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * Lo que la página de Morsis puede pedirle a la app (window.MorsisNativo) y cómo la app le avisa cosas a la página
 * (window.__morsisNativo(evento)). Solo la página de Morsis se carga en la app (ver MainActivity).
 */
class Puente(private val act: MainActivity, private val web: WebView) {
    val main = Handler(Looper.getMainLooper())
    val dictado = Dictado(act, this)
    val voz = Voz(act, this)
    @Volatile var paginaLista = false
    private val pendientes = mutableListOf<String>()

    fun emitir(o: JSONObject) {
        val t = o.toString()
        main.post {
            if (!paginaLista) { pendientes.add(t); return@post }
            web.evaluateJavascript("window.__morsisNativo&&window.__morsisNativo($t)", null)
        }
    }

    fun paginaEmpezo() { paginaLista = false }

    @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME

    @JavascriptInterface fun listo() {
        main.post {
            paginaLista = true
            val lista = pendientes.toList(); pendientes.clear()
            lista.forEach { web.evaluateJavascript("window.__morsisNativo&&window.__morsisNativo($it)", null) }
            ServicioPalabra.instancia?.avisarEstado()
        }
    }

    @JavascriptInterface fun dictar(id: String, lang: String) {
        try { ServicioPalabra.instancia?.guardarPerdida() } catch (_: Exception) { }
        main.post { dictado.empezar(id, lang) }
    }
    @JavascriptInterface fun pararDictado() { main.post { dictado.parar() } }
    @JavascriptInterface fun cancelarDictado() { main.post { dictado.cancelar() } }
    @JavascriptInterface fun hablar(id: String, texto: String, lang: String) { main.post { voz.hablar(id, texto, lang) } }
    @JavascriptInterface fun callar() { main.post { voz.callar() } }
    @JavascriptInterface fun escucharPalabra(activo: Boolean) { main.post { act.escucharPalabra(activo) } }
    @JavascriptInterface fun configurar(json: String) { Palabra.guardar(act, json); ServicioPalabra.instancia?.recargarPalabra() }
    @JavascriptInterface fun pantallaEncendida(si: Boolean) { main.post { act.pantallaEncendida(si) } }
    @JavascriptInterface fun grabarMuestra() {
        val sv = ServicioPalabra.instancia
        if (sv == null) emitir(JSONObject().put("tipo", "muestra").put("ok", false).put("texto", "Primero activá «Manos libres».").put("total", 0))
        else sv.grabarMuestra()
    }
    /** Las muestras que ya estaban (antes de 1.44) también van a la carpeta de entrenar. */
    private fun juntarGrabaciones() {
        val dir = act.filesDir
        (VozPropia.carpeta(dir).listFiles() ?: emptyArray()).filter { it.name.endsWith(".pcm") }.forEach { f ->
            try {
                val n = (f.length() / 2).toInt()
                val a = java.io.DataInputStream(f.inputStream().buffered()).use { i -> ShortArray(n) { i.readShort() } }
                VozPropia.guardarParaEntrenar(dir, a, f.nameWithoutExtension)
            } catch (_: Exception) { }
        }
    }

    /** Junta las grabaciones de «Morsis» en un zip y abre «Compartir» (para subirlas al entrenamiento de Kaggle). Devuelve cuántas. */
    @JavascriptInterface fun exportarGrabaciones(): Int {
        return try {
            juntarGrabaciones()
            val dir = act.filesDir
            val wavs = (VozPropia.carpetaEntrenar(dir).listFiles() ?: emptyArray()).filter { it.name.endsWith(".wav") }
            if (wavs.isEmpty()) return 0
            val salida = java.io.File(act.cacheDir, "fotos").apply { mkdirs() }
            val zip = java.io.File(salida, "morsis-grabaciones.zip")
            java.util.zip.ZipOutputStream(zip.outputStream().buffered()).use { z ->
                for (w in wavs) { z.putNextEntry(java.util.zip.ZipEntry(w.name)); w.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(act, act.packageName + ".fotos", zip)
            val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("application/zip")
                .putExtra(android.content.Intent.EXTRA_STREAM, uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            main.post { act.startActivity(android.content.Intent.createChooser(i, "Mandar mis grabaciones de «Morsis»")) }
            wavs.size
        } catch (_: Exception) { -1 }
    }
    /** Grabaciones para subir al sistema: JSON [{nombre, wav_b64}] (de a tandas). */
    @JavascriptInterface fun grabacionesB64(desde: Int, cuantas: Int): String {
        juntarGrabaciones()
        val wavs = (VozPropia.carpetaEntrenar(act.filesDir).listFiles() ?: emptyArray()).filter { it.name.endsWith(".wav") }.sortedBy { it.name }
        val arr = org.json.JSONArray()
        for (w in wavs.drop(desde).take(cuantas)) arr.put(JSONObject().put("nombre", w.name).put("wav_b64", android.util.Base64.encodeToString(w.readBytes(), android.util.Base64.NO_WRAP)))
        return arr.toString()
    }
    @JavascriptInterface fun versionModelo(): Int = act.getSharedPreferences("detector", 0).getInt("version", 0)
    @JavascriptInterface fun instalarModelo(b64: String, version: Int): Boolean = try {
        val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        val dir = java.io.File(act.filesDir, "detector").apply { mkdirs() }
        val tmp = java.io.File(dir, "nuevo.onnx"); tmp.writeBytes(bytes)
        tmp.renameTo(java.io.File(dir, "morsis.onnx"))
        act.getSharedPreferences("detector", 0).edit().putInt("version", version).apply()
        ServicioPalabra.instancia?.recargarDetector()
        true
    } catch (_: Exception) { false }
    @JavascriptInterface fun cuantasGrabaciones(): Int = (VozPropia.carpetaEntrenar(act.filesDir).listFiles() ?: emptyArray()).count { it.name.endsWith(".wav") }
    @JavascriptInterface fun borrarMuestras() { ServicioPalabra.instancia?.borrarMuestras() ?: VozPropia.borrar(act.filesDir) }
    @JavascriptInterface fun cuantasMuestras(): Int = ServicioPalabra.instancia?.cuantasMuestras() ?: VozPropia.leer(act.filesDir).size
    @JavascriptInterface fun bateria() { main.post { act.pedirBateria(true) } }

    // Cosas del celular (ver Acciones.kt). Devuelven JSON.
    private val acciones = Acciones(act)
    @JavascriptInterface fun musica(que: String): String = acciones.musica(que)
    @JavascriptInterface fun media(accion: String): String = acciones.media(accion)
    @JavascriptInterface fun contactos(nombre: String): String = acciones.contactos(nombre)
    @JavascriptInterface fun llamar(numero: String): String = acciones.llamar(numero)
    @JavascriptInterface fun wifiLibres(): String = acciones.wifiLibres()
    @JavascriptInterface fun abrirWifi(): String = acciones.abrirWifi()
    @JavascriptInterface fun whatsapp(numero: String, texto: String): String = acciones.whatsapp(numero, texto)
    @JavascriptInterface fun eventos(desde: String, hasta: String): String = acciones.eventos(desde.toLong(), hasta.toLong())
    @JavascriptInterface fun radio(url: String, nombre: String) {
        Radio.poner(url, nombre) { r -> emitir(JSONObject().put("tipo", "radio").put("nombre", nombre).put("ok", r == "ok").put("detalle", r)) }
    }
    @JavascriptInterface fun pararRadio() { Radio.parar() }
    @JavascriptInterface fun radioSonando(): String = if (Radio.sonando) Radio.nombre else ""
    // WhatsApp (ver LectorWhatsapp.kt)
    @JavascriptInterface fun whatsappAcceso(): Boolean = LectorWhatsapp.tieneAcceso(act)
    @JavascriptInterface fun whatsappPermiso() { main.post { LectorWhatsapp.abrirPermiso(act) } }
    @JavascriptInterface fun whatsappArchivos(): Boolean = LectorWhatsapp.tieneArchivos()
    @JavascriptInterface fun whatsappPedirArchivos() { main.post { LectorWhatsapp.pedirArchivos(act) } }
    @JavascriptInterface fun envioActivo(): Boolean = EnviadorWhatsapp.activo(act)
    @JavascriptInterface fun envioPausado(): Boolean = EnviadorWhatsapp.pausado(act)
    @JavascriptInterface fun envioPausar(si: Boolean) { EnviadorWhatsapp.pausar(act, si) }
    @JavascriptInterface fun envioPermiso() { main.post { EnviadorWhatsapp.abrirPermiso(act) } }
    @JavascriptInterface fun whatsappPendientes(): String = LectorWhatsapp.pendientes()
    @JavascriptInterface fun whatsappResponder(chat: String, texto: String): String = LectorWhatsapp.responder(act, chat, texto)
    @JavascriptInterface fun crearEvento(titulo: String, inicio: String, fin: String): String = acciones.crearEvento(titulo, inicio.toLong(), fin.toLong())
}
