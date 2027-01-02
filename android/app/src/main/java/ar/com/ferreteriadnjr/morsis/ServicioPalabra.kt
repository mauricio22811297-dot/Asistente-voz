package ar.com.ferreteriadnjr.morsis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Escucha "Morsis" TODO EL TIEMPO, aunque la pantalla esté apagada (servicio en primer plano, con el aviso fijo
 * "Morsis escuchando"). Usa Vosk, un reconocedor que funciona sin internet y no hace pitidos. Al oír la palabra,
 * prende la pantalla, abre Morsis y le avisa a la página para que tome el pedido.
 */
class ServicioPalabra : Service(), RecognitionListener {

    companion object {
        @Volatile var instancia: ServicioPalabra? = null
        private const val CANAL = "morsis_escucha"
        private const val CANAL_DESPERTAR = "morsis_despertar"
        private const val ID_FIJA = 1
        private const val ID_DESPERTAR = 2
        private val MODELOS = listOf(
            "https://alphacephei.com/vosk/models/vosk-model-small-es-0.42.zip",
            "https://huggingface.co/localstack/vosk-models/resolve/main/vosk-model-small-es-0.42.zip"
        )
        private const val MODELO_VOCES = "https://alphacephei.com/vosk/models/vosk-model-spk-0.4.zip"
    }

    private val main = Handler(Looper.getMainLooper())
    private var modelo: Model? = null
    private var reconocedor: Recognizer? = null
    private var escucha: SpeechService? = null
    private var usos = 0               // dictado o voz en curso: el micrófono lo usa otro
    private var pausaHasta = 0L        // después de despertar, hasta que la página tome el pedido
    private var pausadoPorUsuario = false
    private var palabra = Palabra("Morsis", emptyList())
    private var estadoTexto = "Preparando…"
    private var ultimoParcial = ""
    private var ultimoDespertar = 0L
    private var frases: List<String> = emptyList()   // modo estricto: solo estas frases (vacío = modo aproximado)
    // Modo "tu voz" (MFCC + DTW): con 3 o más muestras grabadas se usa este en vez de Vosk.
    private var muestras: List<Array<DoubleArray>> = emptyList()
    private var umbralVoz = 0.0
    private var grabandoHasta = 0L
    private var detectorVoz: DetectorVozPropia? = null
    @Volatile private var escuchaDesde = 0L   // cuándo arrancó el micrófono (lo primero suele ser el pitido de fin del dictado)
    // «Solo mi voz» (ver VozDueno): huella de la persona con el modelo de voces de Vosk
    private var modeloVoces: SpeakerModel? = null
    private var recDueno: Recognizer? = null
    private val lockDueno = Any()
    @Volatile private var huellasDueno: List<DoubleArray> = emptyList()
    @Volatile private var umbralDueno = 0.0
    @Volatile private var preparandoVoces = false
    // Detector entrenado a medida para «Morsis» (desde 1.41): si carga, es el que escucha (ver DetectorEntrenado).
    @Volatile private var entrenado: DetectorEntrenado? = null
    private var cargoEntrenado = false
    private var picoEntrenado = 0f
    private var ultimoPicoAviso = 0L
    private var ultimaDeteccion = 0L
    private fun usarEntrenado() = entrenado != null && Palabra.normal(palabra.palabra) == "morsis" && palabra.detector != "anterior"
    private fun usarVozPropia() = muestras.size >= 3
    private fun grabando() = System.currentTimeMillis() < grabandoHasta

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instancia = this
        crearCanales()
        palabra = Palabra.leer(this)
        recargarMuestras()
        val n = notificacion("Preparando el detector…")
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID_FIJA, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(ID_FIJA, n)
        thread { prepararModelo() }
        thread {
            val d = DetectorEntrenado.cargar(this)
            // Prueba con las grabaciones de «Enseñarle cómo digo Morsis» (tu voz real, con este micrófono)
            val prueba = try {
                val audios = VozPropia.leerAudios(filesDir).take(8)
                if (d == null || audios.isEmpty()) "" else audios.joinToString(", ") { a ->
                    var pico = 0; for (v in a) { val q = if (v < 0) -v.toInt() else v.toInt(); if (q > pico) pico = q }
                    Math.round(d.puntajeDe(a) * 100).toString() + "%" + (if (pico in 1..7999) "(x4:" + Math.round(d.puntajeDe(a, 4f) * 100) + "%)" else "") + " pico " + pico
                }
            } catch (e: Throwable) { "error " + e.javaClass.simpleName }
            main.post {
                if (prueba.isNotEmpty()) oido("🎯 prueba con tus grabaciones de «Morsis»: $prueba", false)
                entrenado = d; cargoEntrenado = true
                oido(if (d != null) "🎯 detector entrenado de «Morsis» listo" + (if (usarEntrenado()) "" else " (pero está elegido el de antes, o la palabra no es Morsis)")
                     else "⚠️ no pude cargar el detector entrenado (" + DetectorEntrenado.ultimoError + "): sigo con el de antes", false)
                detenerEscucha(); aplicar()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "pausar" -> { pausadoPorUsuario = true; aplicar() }
            "seguir" -> { pausadoPorUsuario = false; aplicar() }
            "detener" -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instancia = null
        detenerEscucha()
        try { entrenado?.cerrar() } catch (_: Exception) { }
        try { synchronized(lockDueno) { recDueno?.close(); recDueno = null } } catch (_: Exception) { }
        try { synchronized(lockVerifica) { recVerifica?.close(); recVerifica = null } } catch (_: Exception) { }
        try { modelo?.close() } catch (_: Exception) { }
        super.onDestroy()
    }

    /** Cambió la palabra o la sensibilidad: se rearma el reconocedor con la gramática nueva. */
    fun recargarPalabra() { main.post { palabra = Palabra.leer(this); synchronized(lockVerifica) { try { recVerifica?.close() } catch (_: Exception) { }; recVerifica = null }; recargarMuestras(); detenerEscucha(); aplicar() } }

    fun cuantasMuestras() = muestras.size

    private fun recargarMuestras() {
        muestras = VozPropia.leer(filesDir)
        umbralVoz = VozPropia.umbral(muestras, palabra.sensibilidad)
        if (palabra.soloMiVoz) thread { prepararDueno() } else huellasDueno = emptyList()
    }

    // ------------------------------------------------------------------ «Solo mi voz»
    private fun avisarDueno(texto: String) {
        MainActivity.actual?.puente?.emitir(JSONObject().put("tipo", "dueno").put("texto", texto))
        if (!texto.contains("%")) oido("👤 " + texto, false)   // también queda en el diagnóstico
    }

    /** Baja (una vez) el modelo de voces y arma las huellas del dueño con el audio de las muestras. */
    private fun prepararDueno() {
        if (preparandoVoces) return
        preparandoVoces = true
        try {
            if (modeloVoces == null) {
                val dir = File(filesDir, "modelo-voces")
                if (!File(dir, "listo").exists()) {
                    dir.deleteRecursively(); dir.mkdirs()
                    bajar(MODELO_VOCES, dir, "Bajando el reconocedor de tu voz", { File(it, "final.ext.raw").exists() || File(it, "mfcc.conf").exists() }) { avisarDueno(it) }
                    File(dir, "listo").writeText("1")
                }
                modeloVoces = SpeakerModel(dir.absolutePath)
            }
            var espera = 0
            while (modelo == null && espera < 120) { Thread.sleep(1000); espera++ }
            val m = modelo ?: throw Exception("falta el detector")
            synchronized(lockDueno) { if (recDueno == null) recDueno = Recognizer(m, VozPropia.TASA.toFloat(), modeloVoces) }
            val audios = VozPropia.leerAudios(filesDir)
            val huellas = audios.mapNotNull { huellaPersona(it) }
            huellasDueno = huellas
            umbralDueno = VozDueno.umbral(huellas, palabra.sensibilidad)
            avisarDueno(when {
                huellas.size >= 3 -> "✅ Solo tu voz: activo (" + huellas.size + " muestras)."
                audios.size < 3 -> "Para «Solo mi voz» tocá «Borrar mis grabaciones» y grabá la palabra 5 veces (las grabaciones de antes de activarlo no sirven). Con sonido: ${audios.size}."
                else -> "Tenés ${audios.size} grabaciones pero solo de ${huellas.size} pude sacar la huella de la voz. Grabá de nuevo, más cerca y un poco más fuerte."
            })
            main.post { aplicar() }
        } catch (e: Exception) {
            avisarDueno("No pude preparar «Solo mi voz» (" + (e.message ?: "error") + "). Reintento en un minuto.")
            main.postDelayed({ thread { prepararDueno() } }, 60_000)
        } finally { preparandoVoces = false }
    }

    /** Huella de la persona de un pedazo de audio (null si Vosk no la pudo sacar). */
    private fun huellaPersona(audio: ShortArray): DoubleArray? = synchronized(lockDueno) {
        val r = recDueno ?: return null
        try {
            try { r.reset() } catch (_: Exception) { }
            // El modelo de voces necesita varios segundos de voz y «Morsis» dura medio segundo: se repite la palabra
            // (sin el silencio de las puntas) hasta unos 6 s.
            val voz = VozPropia.recortar(audio)
            if (voz.size < VozPropia.TASA / 5) { oido("👤 (huella: muy poca voz, " + voz.size + " muestras)", false); return null }
            val largo = maxOf(voz.size, VozPropia.TASA * 6)
            val repetido = ShortArray(largo) { voz[it % voz.size] }
            // Se entrega de a medio segundo y se juntan TODAS las huellas que vaya dando: si Vosk cortaba la frase a la
            // mitad, la huella quedaba en el pedazo de antes y se perdía («solo de 1 pude sacar la huella»).
            val huellas = ArrayList<DoubleArray>()
            val paso = VozPropia.TASA / 2
            var i = 0
            while (i < repetido.size) {
                val n = minOf(paso, repetido.size - i)
                if (r.acceptWaveForm(repetido.copyOfRange(i, i + n), n)) VozDueno.deJson(r.result)?.let { huellas.add(it) }
                i += n
            }
            VozDueno.deJson(r.finalResult)?.let { huellas.add(it) }
            if (huellas.isEmpty()) { oido("👤 (huella: el modelo de voces no devolvió nada con " + String.format(java.util.Locale.US, "%.2f", voz.size.toDouble() / VozPropia.TASA) + " s de voz)", false); null }
            else VozDueno.promedio(huellas)
        } catch (_: Exception) { null }
    }

    /** true = puede despertar (es el dueño, o «Solo mi voz» está apagado o todavía no está listo). */
    private fun esElDueno(audio: ShortArray, estricto: Boolean = false): Boolean {
        if (!palabra.soloMiVoz) return true
        val propias = huellasDueno
        if (propias.size < 3) { oido("👤 «Solo mi voz» todavía no está listo: despierto igual", false); return true }
        val h = huellaPersona(audio) ?: run {
            if (estricto) { oido("👤 no pude sacar la huella de la voz y no entendí «" + palabraVisible() + "»: no despierto", false); return false }
            oido("👤 no pude sacar la huella de la voz: despierto igual", false); return true
        }
        val p = VozDueno.parecido(h, propias)
        val ok = p >= umbralDueno
        oido((if (ok) "👤 tu voz " else "🚫 no es tu voz ") + Math.round(p * 100) + "% (mínimo " + Math.round(umbralDueno * 100) + "%)", false)
        return ok
    }

    /** La próxima vez que hables (en 15 s) se guarda como muestra de tu palabra. */
    fun grabarMuestra() {
        main.post {
            grabandoHasta = System.currentTimeMillis() + 15_000
            detenerEscucha(); aplicar()
            avisarMuestra(false, "Decí «" + palabraVisible() + "» ahora…", grabando = true)
            main.postDelayed({ if (grabandoHasta != 0L && !grabando()) { grabandoHasta = 0L; avisarMuestra(false, "No te escuché. Probá de nuevo, más cerca."); detenerEscucha(); aplicar() } }, 15_200)
        }
    }

    fun borrarMuestras() { main.post { VozPropia.borrar(filesDir); recargarMuestras(); detenerEscucha(); aplicar() } }

    private fun avisarMuestra(ok: Boolean, texto: String, grabando: Boolean = false) {
        MainActivity.actual?.puente?.emitir(JSONObject().put("tipo", "muestra").put("ok", ok).put("texto", texto)
            .put("total", muestras.size).put("grabando", grabando))
    }

    /** Pedazo de voz del modo "tu voz" (llega desde el hilo del micrófono). */
    private fun alPedazo(audio: ShortArray) {
        val limpio = VozPropia.recortar(audio)
        val seg = VozPropia.duracion(limpio)
        if (grabando()) {
            if (seg < 0.3 || seg > 1.8) {
                avisarMuestra(false, if (seg < 0.3) "Muy corto: decí la palabra completa." else "Muy largo: decí solo «" + palabraVisible() + "», sin nada más.", grabando = true)
                return
            }
            VozPropia.guardar(filesDir, VozPropia.mfcc(limpio), limpio)
            main.post {
                grabandoHasta = 0L
                recargarMuestras()
                val faltan = maxOf(0, 5 - muestras.size)
                avisarMuestra(true, if (faltan > 0) "Grabada (" + muestras.size + "). " + (if (muestras.size >= 3) "Ya funciona; con $faltan más anda mejor." else "Faltan $faltan.") else "¡Listo! Ya reconoce tu voz.")
                detenerEscucha(); aplicar()
            }
            return
        }
        if (!usarVozPropia() || seg < 0.25) return
        // Lo que se oye en los primeros 2 segundos después de volver a escuchar es el pitido o el final del dictado:
        // en el diagnóstico, varias activaciones falsas pasaban justo 1 segundo después de terminar un pedido.
        if (System.currentTimeMillis() - escuchaDesde < 2000) { oido("🔇 ignorado (recién volvía a escuchar)", false); return }
        val huella = VozPropia.mfcc(limpio, restarMedia = false)
        // Se compara con TODAS las muestras: para despertar, lo oído tiene que parecerse a por lo menos 2
        // (un ruido o una charla a veces se parece a una sola muestra; tu «Morsis» se parece a varias).
        val distancias = muestras.map { VozPropia.dtw(it, huella, prefijo = true) }.sorted()
        val mejor = distancias.first()
        val segunda = if (distancias.size > 1) distancias[1] else mejor
        val pct = { d: Double -> if (d <= 0.0 || d >= 1e6 || !umbralVoz.isFinite()) 0 else Math.round(umbralVoz / d * 100).toInt().coerceIn(0, 999) }
        if (!umbralVoz.isFinite() || umbralVoz <= 0.0) { oido("⚠️ las muestras grabadas no sirven: borralas y grabalas de nuevo", false); return }
        oido("🔊 parecido " + pct(mejor) + "% / 2ª " + pct(segunda) + "%", false)
        if (!VozPropia.esLaPalabra(distancias, umbralVoz)) return
        // Ruidos (silla, estornudo, golpe, perro) no tienen tono de voz: no despiertan aunque se "parezcan"
        val tono = VozPropia.sonoridad(limpio)
        if (tono < 0.25) { oido("🔇 no es voz (tono " + Math.round(tono * 100) + "%)", false); return }
        // Segunda opinión: el reconocedor de palabras escucha el mismo pedazo y tiene que entender algo parecido a
        // «Morsis». Una charla se parece en el sonido, pero se transcribe como otras palabras ("y entonces le dije").
        // Muy parecida a TODAS tus grabaciones (las charlas del diagnóstico nunca pasaron de ~160 %): no hace falta.
        // Con la radio sonando no hay atajo: el locutor puede sonar parecido, así que siempre se exige entender la palabra.
        // Desde 1.40 no hay atajo de «clarísimo»: el control nuevo deja pasar un Morsis suelto y frena las frases.
        if (!dijoLaPalabra(audio)) return
        // Con la radio sonando, si no sale la huella de la voz no se despierta (el locutor podría parecerse).
        if (esElDueno(limpio, estricto = Radio.sonando)) main.post { despertar() }
    }

    /** Umbral del detector entrenado según la sensibilidad elegida (openWakeWord usa 0,5 por defecto). */
    private fun umbralEntrenado() = when (palabra.sensibilidad) { "alta" -> 0.3f; "baja" -> 0.7f; else -> 0.5f }

    /** Cada 80 ms, desde el hilo del micrófono: probabilidad de que se dijo «Morsis». */
    /** Cambia el detector por el modelo nuevo (bajado del sistema). */
    fun recargarDetector() {
        main.post {
            detenerEscucha()
            val viejo = entrenado; entrenado = null
            thread {
                try { viejo?.cerrar() } catch (_: Exception) { }
                val d = DetectorEntrenado.cargar(this)
                main.post { entrenado = d; oido(if (d != null) "🎯 detector nuevo (entrenado con tu voz) cargado" else "⚠️ no pude cargar el detector nuevo", false); aplicar() }
            }
        }
    }

    @Volatile private var ultimoAudio: (() -> ShortArray)? = null
    @Volatile private var ultimaVoz = 0L

    /**
     * Se llama cuando tocás el micrófono a mano. Si hubo voz en los últimos 4 s y Morsis no se despertó,
     * es casi seguro que dijiste «Morsis» y no te oyó: ese audio se guarda para volver a entrenar el detector.
     */
    fun guardarPerdida() {
        val ahora = System.currentTimeMillis()
        val a = ultimoAudio ?: return
        if (!usarEntrenado() || ahora - ultimaVoz > 4000 || ahora - ultimoDespertar < 6000) return
        thread {
            try {
                val voz = VozPropia.recortar(a())
                val d = VozPropia.duracion(voz)
                if (d in 0.3..2.5) {
                    VozPropia.guardarParaEntrenar(filesDir, voz, "perdida_" + ahora)
                    main.post { oido("💾 no te oí: guardé ese audio (" + String.format("%.1f", d) + " s) para entrenar el detector", false) }
                }
            } catch (_: Exception) { }
        }
    }

    private var ventanaDesde = 0L
    private var ventanaMax = 0f
    private var ventanaVoz = 0
    private var ventanaPasos = 0

    private fun alPuntaje(p: Float, audio: () -> ShortArray, nivel: Int) {
        val ahora = System.currentTimeMillis()
        // Cada 3 s, si hubo sonido fuerte: cuánto le dio el detector (para ver en el diagnóstico si oye y cuánto le falta)
        if (ventanaDesde == 0L) ventanaDesde = ahora
        if (p > ventanaMax) ventanaMax = p
        if (nivel > 600) { ventanaVoz++; ultimaVoz = ahora }
        ultimoAudio = audio
        ventanaPasos++
        if (ahora - ventanaDesde >= 3000) {
            if (ventanaVoz >= 3) oido("🎯 oí sonido (" + ventanaVoz * 80 + " ms): puntaje máx " + Math.round(ventanaMax * 100) + "% · necesita " + Math.round(umbralEntrenado() * 100) + "%", false)
            else if (ventanaPasos < 20) oido("⚠️ el detector va lento: " + ventanaPasos + " pasos en 3 s", false)
            ventanaDesde = ahora; ventanaMax = 0f; ventanaVoz = 0; ventanaPasos = 0
        }
        // Para el diagnóstico: el pico de cada «casi» (sin llenar la pantalla cada 80 ms)
        if (p > picoEntrenado) picoEntrenado = p
        val u = umbralEntrenado()
        if (p < u) {
            if (picoEntrenado >= 0.15f && p < 0.1f && ahora - ultimoPicoAviso > 1500) {
                oido("🎯 casi: " + Math.round(picoEntrenado * 100) + "% (hace falta " + Math.round(u * 100) + "%)", false)
                ultimoPicoAviso = ahora; picoEntrenado = 0f
            } else if (p < 0.1f) picoEntrenado = 0f
            return
        }
        if (ahora - escuchaDesde < 2000) return                 // pitido o final del dictado
        if (ahora - ultimoDespertar < 2500 || ahora - ultimaDeteccion < 2500) return
        ultimaDeteccion = ahora
        oido("🎯 «Morsis» " + Math.round(p * 100) + "% (mínimo " + Math.round(u * 100) + "%)", false)
        picoEntrenado = 0f; ultimoPicoAviso = ahora
        if (palabra.soloMiVoz) {
            val a = VozPropia.recortar(audio())
            thread { if (esElDueno(a, estricto = Radio.sonando)) main.post { despertar() } }
        } else main.post { despertar() }
    }

    private val lockVerifica = Any()
    private var recVerifica: Recognizer? = null

    /**
     * Segunda opinión con el reconocedor de palabras (diccionario completo). Desde 1.40:
     * - entiende la palabra (o algo parecido)  → sí
     * - no entiende NINGUNA palabra            → sí («Morsis» no está en el diccionario: un Morsis suelto sale vacío)
     * - una sola palabra que arranca con m/b/n/p (así sale Morsis mal entendido: «mas», «boris», «norris») → sí
     * - dos o más palabras, u otra palabra      → no (una charla o la radio se transcriben como frases)
     * Antes (1.36–1.39) escuchaba con una lista corta y en el celu del mostrador devolvía vacío SIEMPRE, así que
     * frenaba casi todos los «Morsis» de verdad (diagnóstico del 29/12: ni uno entendido en una hora).
     */
    private fun dijoLaPalabra(audio: ShortArray): Boolean = synchronized(lockVerifica) {
        val m = modelo ?: return true
        try {
            val r = recVerifica ?: Recognizer(m, VozPropia.TASA.toFloat()).also { recVerifica = it }
            try { r.reset() } catch (_: Exception) { }
            // Con un poco de silencio antes y después, para que tome la palabra entera y cierre la frase.
            val pausa = VozPropia.TASA / 5
            val conBordes = ShortArray(audio.size + pausa * 2)
            System.arraycopy(audio, 0, conBordes, pausa, audio.size)
            r.acceptWaveForm(conBordes, conBordes.size)
            val t = texto(r.finalResult, "text").replace("[unk]", "").trim()
            val palabras = t.split(" ").filter { it.isNotBlank() }
            when {
                t.isNotEmpty() && palabra.detecta(t) -> { oido("✅ entendí «$t»", false); true }
                palabras.isEmpty() -> { oido("✅ no son palabras del diccionario (como «" + palabraVisible() + "»)", false); true }
                palabras.size == 1 && palabras[0].first().lowercaseChar() in "mbnp" && palabras[0].length <= 7 -> { oido("✅ entendí «$t» (parecido)", false); true }
                else -> { oido("🔇 era una frase o otra palabra: «$t»", false); false }
            }
        } catch (_: Exception) { true }
    }


    /** Dictado o voz en curso (true) o terminado (false): mientras tanto se suelta el micrófono. */
    fun enUso(si: Boolean) {
        main.post {
            usos = if (si) usos + 1 else maxOf(0, usos - 1)
            Radio.bajar(usos > 0)
            if (!si) pausaHasta = 0L
            aplicar()
        }
    }

    // ------------------------------------------------------------------ modelo (se baja una sola vez)
    private fun prepararModelo() {
        val dir = File(filesDir, "modelo-es")
        try {
            if (!File(dir, "listo").exists()) {
                var error: Exception? = null
                var ok = false
                for (u in MODELOS) {
                    try {
                        dir.deleteRecursively(); dir.mkdirs()
                        bajar(u, dir)
                        ok = true; break
                    } catch (e: Exception) { error = e }
                }
                if (!ok) throw error ?: Exception("no se pudo bajar")
                File(dir, "listo").writeText("1")
            }
            avisar("Cargando el detector…")
            val m = Model(dir.absolutePath)
            main.post { modelo = m; aplicar() }
        } catch (e: Exception) {
            avisar("No pude preparar el detector (" + (e.message ?: "error") + "). Reintento en un minuto.")
            main.postDelayed({ thread { prepararModelo() } }, 60_000)
        }
    }

    private fun bajar(url: String, dir: File, que: String = "Bajando el detector", valido: (File) -> Boolean = { File(it, "am").exists() || File(it, "conf").exists() }, aviso: (String) -> Unit = { avisar(it) }) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 60_000; c.instanceFollowRedirects = true
        val total = c.contentLengthLong
        var leido = 0L
        var ultimoAviso = -1
        val contando = object : FilterInputStream(BufferedInputStream(c.inputStream)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) {
                    leido += n
                    val pct = if (total > 0) (leido * 100 / total).toInt() else -1
                    if (pct != ultimoAviso && (pct % 5 == 0 || pct < 0)) {
                        ultimoAviso = pct
                        aviso(if (pct >= 0) "$que: $pct% (una sola vez)" else "$que… " + (leido / 1_000_000) + " MB")
                    }
                }
                return n
            }
        }
        val raiz = dir.canonicalPath
        ZipInputStream(contando as InputStream).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val nombre = e.name.substringAfter('/', "")   // "vosk-model-small-es-0.42/am/final.mdl" → "am/final.mdl"
                if (nombre.isNotEmpty()) {
                    val f = File(dir, nombre)
                    if (!f.canonicalPath.startsWith(raiz)) throw SecurityException("ruta inválida en el zip")
                    if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } }
                }
                e = z.nextEntry
            }
        }
        if (!valido(dir)) throw Exception("el archivo bajado no es el modelo")
    }

    // ------------------------------------------------------------------ escucha
    private fun permiso() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun aplicar() {
        val ahora = System.currentTimeMillis()
        val debe = (modelo != null || usarEntrenado() || usarVozPropia() || grabando()) && usos == 0 && !pausadoPorUsuario && ahora >= pausaHasta && permiso()
        if (debe) iniciarEscucha() else detenerEscucha()
        when {
            grabando() -> {}
            debe && usarEntrenado() -> avisar("Escuchando «Morsis» con el detector entrenado (sensibilidad " + palabra.sensibilidad + ")" + (if (palabra.soloMiVoz && huellasDueno.size >= 3) " · solo tu voz" else ""))
            debe && usarVozPropia() -> avisar("Escuchando «" + palabraVisible() + "» con tu voz (" + muestras.size + " muestras)" + (if (palabra.soloMiVoz && huellasDueno.size >= 3) " · solo tu voz" else ""))
            modelo == null -> {}
            !permiso() -> avisar("Falta el permiso del micrófono: abrí Morsis.")
            pausadoPorUsuario -> avisar("En pausa. Tocá «Seguir» para que vuelva a escuchar.")
            debe && escucha != null -> avisar(if (frases.isNotEmpty()) "Escuchando «" + palabraVisible() + "» (modo estricto)"
                else "Escuchando «" + palabraVisible() + "» (modo aproximado: el detector no conoce esa palabra, elegí otra en Ajustes)")
        }
        if (ahora < pausaHasta) main.postDelayed({ aplicar() }, pausaHasta - ahora + 50)
    }

    /** Palabras que conoce el detector (graph/words.txt del modelo). null si no se puede leer: modo aproximado. */
    private var vocabularioCache: Set<String>? = null
    private fun vocabulario(): Set<String>? {
        vocabularioCache?.let { return it }
        return try {
            val f = File(File(filesDir, "modelo-es"), "graph/words.txt")
            if (!f.exists()) return null
            val set = HashSet<String>(60000)
            f.forEachLine { linea -> val w = linea.substringBefore(' ').trim(); if (w.isNotEmpty()) set.add(w) }
            vocabularioCache = set
            set
        } catch (_: Exception) { null }
    }

    private fun palabraVisible() = getSharedPreferences("morsis", MODE_PRIVATE).getString("palabra", "Morsis") ?: "Morsis"

    private fun iniciarEscucha() {
        val ent = entrenado
        if (ent != null && usarEntrenado() && !grabando()) {
            if (escucha != null) detenerVosk()
            detectorVoz?.let { d -> detectorVoz = null; d.detener() }
            if (!ent.activo) {
                escuchaDesde = System.currentTimeMillis()
                ent.iniciar({ p, audio, nivel -> alPuntaje(p, audio, nivel) }, { e -> avisar("No pude escuchar: $e. Reintento…"); main.postDelayed({ detenerEscucha(); aplicar() }, 5000) })
            }
            return
        }
        entrenado?.let { if (it.activo) it.detener() }
        if (usarVozPropia() || grabando()) {
            if (escucha != null) detenerVosk()
            if (detectorVoz == null) {
                val d = DetectorVozPropia({ alPedazo(it) }, { e -> avisar("No pude escuchar: $e. Reintento…"); main.postDelayed({ detenerEscucha(); aplicar() }, 5000) })
                detectorVoz = d
                escuchaDesde = System.currentTimeMillis()
                d.iniciar()
            }
            return
        }
        if (escucha != null) return
        val m = modelo ?: return
        try {
            // Modo estricto: el detector solo puede "oír" la palabra elegida (o "[unk]" para todo lo demás).
            // Así casi no se equivoca con otras palabras y la reconoce mejor. Si la palabra no está en su
            // diccionario, se usa el modo aproximado (escucha todo y compara).
            val voc = vocabulario()
            frases = if (voc == null) emptyList() else palabra.frasesEstrictas { w -> voc.contains(w) }
            val r = if (frases.isNotEmpty()) Recognizer(m, 16000.0f, JSONArray(frases + "[unk]").toString()) else Recognizer(m, 16000.0f)
            r.setWords(true)
            val s = SpeechService(r, 16000.0f)
            s.startListening(this)
            reconocedor = r; escucha = s
        } catch (e: Exception) {
            avisar("No pude abrir el micrófono. Reintento…")
            main.postDelayed({ aplicar() }, 5000)
        }
    }

    private fun detenerEscucha() {
        entrenado?.let { if (it.activo) it.detener() }
        detectorVoz?.let { d -> detectorVoz = null; d.detener() }
        detenerVosk()
    }

    private fun detenerVosk() {
        val s = escucha ?: return
        escucha = null
        try { s.stop(); s.shutdown() } catch (_: Exception) { }
        try { reconocedor?.close() } catch (_: Exception) { }
        reconocedor = null
        ultimoParcial = ""
    }

    private fun texto(json: String?, campo: String): String = try { JSONObject(json ?: "{}").optString(campo, "") } catch (_: Exception) { "" }

    override fun onPartialResult(hypothesis: String?) {
        val t = texto(hypothesis, "partial")
        if (t.isEmpty() || t == ultimoParcial) return
        ultimoParcial = t
        oido(t, false)
        // En modo estricto se espera el resultado final (trae la confianza); en el aproximado, se reacciona ya.
        if (frases.isEmpty() && palabra.detecta(t)) despertar()
    }

    override fun onResult(hypothesis: String?) {
        val t = texto(hypothesis, "text"); ultimoParcial = ""
        if (t.isEmpty() || t == "[unk]") return
        oido(t, true)
        if (frases.isEmpty()) { if (palabra.detecta(t)) despertar(); return }
        if (!palabra.esFrase(t, frases)) return
        // Confianza de las palabras de la frase: si es baja, era otra cosa parecida.
        val conf = confianza(hypothesis)
        if (conf < 0 || conf >= palabra.confianzaMinima) despertar()
        else oido("$t (no estoy seguro: " + Math.round(conf * 100) + "%)", false)
    }

    /** Confianza promedio de las palabras que no son "[unk]" (-1 si no viene). */
    private fun confianza(json: String?): Double {
        return try {
            val a = JSONObject(json ?: "{}").optJSONArray("result") ?: return -1.0
            var suma = 0.0; var n = 0
            for (i in 0 until a.length()) {
                val w = a.getJSONObject(i)
                if (w.optString("word") == "[unk]") continue
                suma += w.optDouble("conf", 1.0); n++
            }
            if (n == 0) -1.0 else suma / n
        } catch (_: Exception) { -1.0 }
    }

    override fun onFinalResult(hypothesis: String?) { onResult(hypothesis) }
    override fun onError(exception: Exception?) { main.post { detenerEscucha(); main.postDelayed({ aplicar() }, 2000) } }
    override fun onTimeout() { main.post { detenerEscucha(); aplicar() } }

    /** Lo que va oyendo se muestra en la página ("Escuché: …") y sirve para "Enseñarle cómo digo Morsis". */
    private fun oido(t: String, final: Boolean) {
        MainActivity.actual?.puente?.emitir(JSONObject().put("tipo", "oido").put("texto", t).put("final", final))
    }

    private fun despertar() {
        Radio.bajar(true)
        main.postDelayed({ if (usos == 0) Radio.bajar(false) }, 16_000)   // si al final no hubo pedido, la radio vuelve
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoDespertar < 2500) return
        ultimoDespertar = ahora
        // Se suelta el micrófono para el dictado; si la página no lo toma en 15 s, se vuelve a escuchar.
        pausaHasta = ahora + 15_000
        main.post { aplicar() }
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "morsis:despertar")
                .acquire(10_000)
        } catch (_: Exception) { }
        val act = MainActivity.actual
        if (act != null) act.puente?.emitir(JSONObject().put("tipo", "despertar"))
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        if (act == null) i.putExtra("despertar", true)
        // Con la pantalla apagada Android solo deja abrir la app con un aviso de "pantalla completa" (como una llamada).
        val pi = PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CANAL_DESPERTAR)
            .setSmallIcon(R.drawable.ic_mic).setContentTitle("Morsis").setContentText("Te escucho…")
            .setCategory(Notification.CATEGORY_CALL).setFullScreenIntent(pi, true).setAutoCancel(true)
            .setTimeoutAfter(8000).build()
        try { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID_DESPERTAR, n) } catch (_: Exception) { }
        try { startActivity(i) } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ avisos
    fun avisarEstado() { avisar(estadoTexto) }

    private fun avisar(t: String) {
        estadoTexto = t
        main.post {
            try { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID_FIJA, notificacion(t)) } catch (_: Exception) { }
            MainActivity.actual?.puente?.emitir(JSONObject().put("tipo", "estado").put("texto", t))
        }
    }

    private fun crearCanales() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CANAL, "Morsis escuchando", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CANAL_DESPERTAR, "Morsis te escucha", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
    }

    private fun notificacion(texto: String): Notification {
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val accion = if (pausadoPorUsuario) "seguir" else "pausar"
        val pi = PendingIntent.getService(this, 1, Intent(this, ServicioPalabra::class.java).setAction(accion),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_mic).setContentTitle("Morsis").setContentText(texto)
            .setOngoing(true).setContentIntent(abrir)
            .addAction(Notification.Action.Builder(null, if (pausadoPorUsuario) "Seguir" else "Pausar", pi).build())
            .build()
    }
}
