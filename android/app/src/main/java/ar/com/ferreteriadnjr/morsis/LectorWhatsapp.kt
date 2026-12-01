package ar.com.ferreteriadnjr.morsis

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import android.os.Build
import android.os.Environment
import android.util.Base64
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Lee los avisos de WhatsApp que llegan a este celular (como hace un reloj inteligente o Android Auto) y deja
 * contestar desde el mismo aviso ("Responder"). Hay que darle permiso a mano: Ajustes → Acceso a notificaciones.
 * No entra a WhatsApp ni a sus archivos: ve lo mismo que se ve en la cortina de avisos.
 * Solo chats de a uno (los grupos se ignoran) y nunca contesta sola: la página pregunta antes de mandar.
 */
class LectorWhatsapp : NotificationListenerService() {

    companion object {
        @Volatile var instancia: LectorWhatsapp? = null
        private val PAQUETES = setOf("com.whatsapp", "com.whatsapp.w4b")
        /** chat → cómo contestarle (el botón "Responder" del último aviso de ese chat) y los últimos mensajes. */
        private val chats = LinkedHashMap<String, Chat>()
        private val vistos = LinkedHashSet<String>()

        class Chat(val nombre: String, var responder: Notification.Action?, val mensajes: ArrayList<String> = ArrayList(), var hora: Long = 0)

        fun tieneAcceso(ctx: Context): Boolean {
            val activos = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            return activos.contains(ComponentName(ctx, LectorWhatsapp::class.java).flattenToString())
        }

        /** Para escuchar los audios hay que leer la carpeta de notas de voz de WhatsApp ("acceso a todos los archivos"). */
        fun tieneArchivos(): Boolean = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true
        fun pedirArchivos(ctx: Context) {
            val i = if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, android.net.Uri.parse("package:" + ctx.packageName))
                    else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        private val ES_AUDIO = Regex("^\\s*(🎤|🎙)|mensaje de voz|nota de voz|^audio \\(", RegexOption.IGNORE_CASE)
        private fun carpetasDeAudios(): List<File> {
            val raiz = Environment.getExternalStorageDirectory()
            return listOf(
                "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes",
                "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Voice Notes",
                "WhatsApp/Media/WhatsApp Voice Notes"
            ).map { File(raiz, it) }.filter { it.isDirectory }
        }
        /** La nota de voz más nueva que apareció después de "desde" (espera hasta 25 s a que WhatsApp la baje). */
        fun buscarAudio(desde: Long): File? {
            repeat(25) {
                val f = carpetasDeAudios().flatMap { c -> (c.listFiles() ?: emptyArray()).flatMap { s -> if (s.isDirectory) (s.listFiles() ?: emptyArray()).toList() else listOf(s) } }
                    .filter { it.isFile && it.name.endsWith(".opus") && it.lastModified() >= desde - 5000 && it.length() > 0 }
                    .maxByOrNull { it.lastModified() }
                if (f != null) { Thread.sleep(1500); return f }   // un momento más, por si todavía se está escribiendo
                Thread.sleep(1000)
            }
            return null
        }

        /** Si Android (Honor, Xiaomi…) desconectó el lector, se le pide que lo vuelva a conectar. */
        fun reconectar(ctx: Context) {
            if (instancia == null && tieneAcceso(ctx)) try { requestRebind(ComponentName(ctx, LectorWhatsapp::class.java)) } catch (_: Exception) { }
        }

        fun abrirPermiso(ctx: Context) {
            ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        /** Últimos chats con mensajes sin contestar (para "¿qué mensajes tengo?"). */
        fun pendientes(): String = synchronized(chats) {
            JSONArray(chats.values.sortedByDescending { it.hora }.take(8).map {
                JSONObject().put("chat", it.nombre).put("mensajes", JSONArray(it.mensajes.takeLast(5))).put("se_puede_contestar", it.responder != null)
            }).toString()
        }

        /** Contesta en el chat (desde el aviso, sin abrir WhatsApp). */
        fun responder(ctx: Context, chat: String, texto: String): String {
            val c = synchronized(chats) { chats[chat] ?: chats.values.firstOrNull { Palabra.normal(it.nombre) == Palabra.normal(chat) } }
                ?: return JSONObject().put("error", "sin_chat").toString()
            val accion = c.responder ?: return JSONObject().put("error", "sin_aviso").toString()
            val entrada = accion.remoteInputs?.firstOrNull { it.allowFreeFormInput } ?: return JSONObject().put("error", "sin_aviso").toString()
            return try {
                val datos = Bundle().apply { putCharSequence(entrada.resultKey, texto) }
                val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                RemoteInput.addResultsToIntent(arrayOf(entrada), intent, datos)
                accion.actionIntent.send(ctx, 0, intent)
                synchronized(chats) { c.mensajes.clear(); c.responder = null; chats.remove(c.nombre) }
                JSONObject().put("ok", true).toString()
            } catch (e: PendingIntent.CanceledException) {
                JSONObject().put("error", "sin_aviso").toString()
            } catch (e: Exception) {
                JSONObject().put("error", "no_se_pudo").put("detalle", e.message ?: "").toString()
            }
        }
    }

    // ------------------------------------------------------------------ modo puente (celu del dueño ↔ sistema)
    @Volatile private var conectado = false
    private fun prefs() = getSharedPreferences("morsis", MODE_PRIVATE)
    private fun esPuente() = prefs().getBoolean("puenteWhatsapp", false) && sistema().isNotBlank() && prefs().getString("codigo", "").orEmpty().isNotBlank()
    private fun sistema() = prefs().getString("sistema", "").orEmpty().trimEnd('/')

    private fun pedir(metodo: String, ruta: String, cuerpo: JSONObject? = null, espera: Int = 15_000): String {
        val c = URL(sistema() + ruta).openConnection() as HttpURLConnection
        c.requestMethod = metodo; c.connectTimeout = 15_000; c.readTimeout = espera
        c.setRequestProperty("Authorization", "Bearer " + prefs().getString("codigo", ""))
        if (cuerpo != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(cuerpo.toString().toByteArray()) } }
        try { return (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "" } finally { c.disconnect() }
    }

    override fun onListenerConnected() {
        instancia = this
        conectado = true
        // Lo que ya estaba en la cortina al conectarse NO es nuevo: se marca como visto para no mandar todo de golpe
        try { activeNotifications?.forEach { marcarVisto(it) } } catch (_: Exception) { }
        // Espera respuestas del mostrador y las manda desde el aviso de WhatsApp
        thread(name = "puente-whatsapp") {
            while (conectado) {
                if (!esPuente()) { Thread.sleep(10_000); continue }
                try {
                    val r = JSONObject(pedir("GET", "/api/morsis/wa/salida", espera = 35_000))
                    val lista = r.optJSONArray("responder") ?: JSONArray()
                    for (i in 0 until lista.length()) {
                        val item = lista.getJSONObject(i)
                        val res = JSONObject(when (item.optString("tipo")) {
                            "nuevo" -> mensajeNuevo(item.optString("a"), item.optString("texto"))
                            "buscar" -> buscarParaConfirmar(item.optString("a"))
                            else -> responder(this, item.optString("chat"), item.optString("texto"))
                        })
                        val vuelta = JSONObject().put("id", item.optInt("id")).put("ok", res.optBoolean("ok"))
                            .put("error", res.optString("error")).put("contacto", res.optString("contacto"))
                        if (res.has("enviado")) vuelta.put("enviado", res.optBoolean("enviado"))
                        if (res.has("motivo")) vuelta.put("motivo", res.optString("motivo"))
                        if (res.has("parecidos")) vuelta.put("parecidos", res.optJSONArray("parecidos"))
                        pedir("POST", "/api/morsis/wa/resultado", vuelta)
                    }
                } catch (_: Exception) { try { Thread.sleep(5_000) } catch (_: Exception) { } }
            }
        }
    }
    /** El contacto que más se parece (o null) y los nombres más parecidos, para preguntar «¿quisiste decir…?». */
    private fun buscarContacto(a: String): Pair<Triple<String, String, Double>?, List<String>> {
        val q = Palabra.normal(a)
        val todos = ArrayList<Triple<String, String, Double>>()
        contentResolver.query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val nombre = c.getString(0) ?: continue; val numero = c.getString(1) ?: continue
                todos.add(Triple(nombre, numero, if (nombre.trim() == a.trim()) 1.0 else Contactos.puntaje(q, Palabra.normal(nombre))))
            }
        }
        val orden = todos.sortedByDescending { it.third }
        val mejor = orden.firstOrNull { it.third >= 0.6 }
        val parecidos = orden.filter { it.third >= 0.35 }.map { it.first }.distinct().take(3)
        return Pair(mejor, parecidos)
    }

    /** Para confirmar con el nombre real antes de mandar. */
    private fun buscarParaConfirmar(a: String): String {
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return JSONObject().put("error", "permiso_contactos").toString()
        val (m, parecidos) = buscarContacto(a)
        return if (m != null) JSONObject().put("ok", true).put("contacto", m.first).put("parecidos", JSONArray(parecidos)).toString()
               else JSONObject().put("error", "sin_contacto").put("parecidos", JSONArray(parecidos)).toString()
    }

    /**
     * Mensaje NUEVO a un contacto de este celu: WhatsApp no deja que otra app lo mande sola, así que se deja un aviso
     * "Mensaje para Nico — tocá para enviar" que abre el chat con el texto ya escrito.
     */
    private fun mensajeNuevo(a: String, texto: String): String {
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return JSONObject().put("error", "permiso_contactos").toString()
        val (m, parecidos) = buscarContacto(a)
        if (m == null) return JSONObject().put("error", "sin_contacto").put("parecidos", JSONArray(parecidos)).toString()
        val n = Contactos.internacional(m.second) ?: return JSONObject().put("error", "numero").put("contacto", m.first).toString()
        val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { try { packageManager.getPackageInfo(it, 0); true } catch (_: Exception) { false } }
        val abrir = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://wa.me/$n?text=" + android.net.Uri.encode(texto))).apply { if (pkg != null) setPackage(pkg) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Con dos WhatsApp (el personal y una copia "gemela"), Android pregunta «Abrir con». Se apunta directo a la
        // pantalla del WhatsApp personal (el de este perfil), así no aparece el cartel.
        try {
            packageManager.queryIntentActivities(abrir, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                .firstOrNull { it.activityInfo.packageName == (pkg ?: "com.whatsapp") }
                ?.let { abrir.setClassName(it.activityInfo.packageName, it.activityInfo.name) }
        } catch (_: Exception) { }
        // Con «Accesibilidad» activo, el celu desbloqueado y sin pausa: se abre el chat y Morsis toca «Enviar»
        val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        val motivo = when {
            !EnviadorWhatsapp.activo(this) -> "sin_accesibilidad"
            EnviadorWhatsapp.pausado(this) -> "pausado"
            km.isKeyguardLocked || !pm.isInteractive -> "bloqueado"
            else -> null
        }
        if (motivo == null) {
            if (EnviadorWhatsapp.enviar(Intent(abrir), texto)) return JSONObject().put("ok", true).put("contacto", m.first).put("enviado", true).toString()
        }
        val pi = PendingIntent.getActivity(this, n.hashCode(), abrir, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.createNotificationChannel(android.app.NotificationChannel("morsis_wa", "Mensajes de Morsis para enviar", android.app.NotificationManager.IMPORTANCE_HIGH))
        val aviso = Notification.Builder(this, "morsis_wa")
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setContentTitle("Mensaje para " + m.first + ": tocá para enviar")
            .setContentText(texto).setStyle(Notification.BigTextStyle().bigText(texto))
            .setContentIntent(pi).setAutoCancel(true).build()
        nm.notify(n.hashCode(), aviso)
        return JSONObject().put("ok", true).put("contacto", m.first).put("enviado", false).put("motivo", motivo ?: "no_salio").toString()
    }

    override fun onListenerDisconnected() { conectado = false; instancia = null }
    override fun onDestroy() { conectado = false; super.onDestroy() }

    private fun marcarVisto(sbn: StatusBarNotification) {
        if (sbn.packageName !in PAQUETES) return
        val ex = sbn.notification.extras
        val titulo = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim() ?: return
        val lista = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        synchronized(vistos) {
            if (lista != null) for (b in lista) { val m = b as? Bundle ?: continue; vistos.add("$titulo|${m.getLong("time")}|${m.getCharSequence("text")}") }
            else vistos.add("$titulo|${sbn.postTime}|${ex.getCharSequence(Notification.EXTRA_TEXT)}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in PAQUETES) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        // Solo mensajes de chats: los avisos propios de WhatsApp ("Sesión cerrada", copias de seguridad, llamadas…) no
        if (n.category != null && n.category != Notification.CATEGORY_MESSAGE) return
        if (n.category == null && n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) == null) return
        val ex = n.extras
        if (ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)) return
        val titulo = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim() ?: return
        if (titulo.isEmpty() || titulo.equals("WhatsApp", true) || Regex("\\(\\d+ mensajes?\\)|: ").containsMatchIn(titulo)) return
        // Mensajes del aviso: los de la conversación (MessagingStyle) o, si no hay, el texto suelto
        val textos = ArrayList<String>()
        val lista = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (lista != null) for (b in lista) {
            val m = b as? Bundle ?: continue
            val t = m.getCharSequence("text")?.toString() ?: continue
            // Lo que contestaste vos (desde el aviso o desde el celu) viene sin remitente: no es un mensaje nuevo
            @Suppress("DEPRECATION")
            if (m.getCharSequence("sender") == null && m.get("sender_person") == null) continue
            val tiempo = m.getLong("time")
            if (tiempo > 0 && System.currentTimeMillis() - tiempo > 10 * 60 * 1000) continue   // mensajes viejos (más de 10 min): no
            val clave = "$titulo|$tiempo|$t"
            if (synchronized(vistos) { vistos.add(clave) }) textos.add(t)
        } else {
            val t = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return
            val clave = "$titulo|${sbn.postTime}|$t"
            if (synchronized(vistos) { vistos.add(clave) }) textos.add(t)
        }
        synchronized(vistos) { while (vistos.size > 500) vistos.remove(vistos.first()) }
        if (textos.isEmpty()) return
        val responder = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        synchronized(chats) {
            val c = chats.getOrPut(titulo) { Chat(titulo, responder) }
            if (responder != null) c.responder = responder
            c.mensajes.addAll(textos); while (c.mensajes.size > 10) c.mensajes.removeAt(0)
            c.hora = System.currentTimeMillis()
            while (chats.size > 30) chats.remove(chats.keys.first())
        }
        if (esPuente()) thread {
            val audios = textos.filter { ES_AUDIO.containsMatchIn(it) }
            val resto = textos.filter { !ES_AUDIO.containsMatchIn(it) }
            try { if (resto.isNotEmpty()) pedir("POST", "/api/morsis/wa/entrada", JSONObject().put("chat", titulo).put("textos", JSONArray(resto)).put("puede", responder != null)) } catch (_: Exception) { }
            for (a in audios) {
                try {
                    val f = if (tieneArchivos()) buscarAudio(sbn.postTime) else null
                    if (f == null || f.length() > 2_000_000) {
                        val por = if (!tieneArchivos()) " (no lo puedo escuchar: falta el permiso de archivos en el celu puente)" else " (no lo pude escuchar)"
                        pedir("POST", "/api/morsis/wa/entrada", JSONObject().put("chat", titulo).put("textos", JSONArray(listOf(a + por))).put("puede", responder != null))
                    } else {
                        val seg = Regex("(\\d+):(\\d\\d)").find(a)?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() } ?: 0
                        pedir("POST", "/api/morsis/wa/audio", JSONObject().put("chat", titulo).put("base64", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
                            .put("segundos", seg).put("puede", responder != null), espera = 40_000)
                    }
                } catch (_: Exception) { }
            }
        } else MainActivity.actual?.puente?.emitir(JSONObject().put("tipo", "whatsapp").put("chat", titulo).put("textos", JSONArray(textos)))
    }
}
