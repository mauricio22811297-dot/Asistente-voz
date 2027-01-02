package ar.com.ferreteriadnjr.morsis

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import java.nio.FloatBuffer
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Detector de «Morsis» entrenado a medida (openWakeWord, entrenado en Kaggle con 12.000 «Morsis» de voces sintéticas
 * y 2000 horas de charla). Son tres modelos ONNX que corren en el celu, sin internet:
 *   1) melspectrogram.onnx: audio → espectrograma (32 bandas, un cuadro cada 10 ms)
 *   2) embedding_model.onnx: 76 cuadros → 96 números (el "resumen" del sonido, uno cada 80 ms)
 *   3) morsis.onnx: los últimos 16 resúmenes (1,28 s) → probabilidad de que se dijo «Morsis» (0 a 1)
 * Es la misma cuenta que hace openWakeWord en Python (utils.AudioFeatures._streaming_features).
 */
class DetectorEntrenado private constructor(
    private val env: OrtEnvironment,
    private val mel: OrtSession,
    private val emb: OrtSession,
    private val ww: OrtSession,
) {
    companion object {
        const val TASA = 16000
        private const val PASO = 1280          // 80 ms
        private const val VENTANA_MEL = 76
        private const val N_EMB = 16

        /** null si no se pudieron cargar los modelos (se sigue con el detector de antes). */
        fun cargar(ctx: Context): DetectorEntrenado? = try {
            val env = OrtEnvironment.getEnvironment()
            val op = OrtSession.SessionOptions().apply { setIntraOpNumThreads(1); setInterOpNumThreads(1) }
            fun abrir(n: String) = env.createSession(ctx.assets.open(n).use { it.readBytes() }, op)
            // El modelo entrenado con tu voz (bajado del sistema) va primero; si falla, el que vino con la app
            val propio = java.io.File(ctx.filesDir, "detector/morsis.onnx")
            val ww = if (propio.exists()) try { env.createSession(propio.readBytes(), op) } catch (_: Throwable) { abrir("morsis.onnx") } else abrir("morsis.onnx")
            DetectorEntrenado(env, abrir("melspectrogram.onnx"), abrir("embedding_model.onnx"), ww)
        } catch (e: Throwable) { ultimoError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(200); null }

        @Volatile var ultimoError = ""
    }

    private val nombreMel = mel.inputNames.first()
    private val nombreEmb = emb.inputNames.first()
    private val nombreWw = ww.inputNames.first()

    // Búferes como en openWakeWord
    private val crudo = ShortArray(PASO + 160 * 3)          // último paso + 30 ms de antes (para el espectrograma)
    private val melBuf = ArrayDeque<FloatArray>()            // cuadros de 32 bandas
    private val embBuf = ArrayDeque<FloatArray>()            // resúmenes de 96
    private var predicciones = 0

    init { repeat(VENTANA_MEL) { melBuf.addLast(FloatArray(32) { 1f }) } }

    fun reiniciar() {
        crudo.fill(0); melBuf.clear(); repeat(VENTANA_MEL) { melBuf.addLast(FloatArray(32) { 1f }) }
        embBuf.clear(); predicciones = 0
    }

    /** Procesa exactamente 1280 muestras (80 ms) y devuelve la probabilidad de «Morsis» (0 a 1). */
    fun procesar(paso: ShortArray): Float {
        // Correr el búfer crudo: los 480 de antes + los 1280 nuevos
        System.arraycopy(crudo, PASO, crudo, 0, crudo.size - PASO)
        System.arraycopy(paso, 0, crudo, crudo.size - PASO, PASO)

        // 1) espectrograma
        val entrada = FloatArray(crudo.size) { crudo[it].toFloat() }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(entrada), longArrayOf(1, entrada.size.toLong())).use { t ->
            mel.run(mapOf(nombreMel to t)).use { r ->
                // salida [1, 1, cuadros, 32]: se aplana y se corta de a 32
                val todo = aplanar(r[0].value, Int.MAX_VALUE)
                var k = 0
                while (k + 32 <= todo.size) { melBuf.addLast(FloatArray(32) { todo[k + it] / 10f + 2f }); k += 32 }
            }
        }
        while (melBuf.size > 970) melBuf.removeFirst()

        // 2) resumen de los últimos 76 cuadros
        val ventana = FloatArray(VENTANA_MEL * 32)
        val desde = melBuf.size - VENTANA_MEL
        for (i in 0 until VENTANA_MEL) System.arraycopy(melBuf[desde + i], 0, ventana, i * 32, 32)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(ventana), longArrayOf(1, VENTANA_MEL.toLong(), 32, 1)).use { t ->
            emb.run(mapOf(nombreEmb to t)).use { r ->
                embBuf.addLast(aplanar(r[0].value, 96))
            }
        }
        while (embBuf.size > N_EMB) embBuf.removeFirst()
        if (embBuf.size < N_EMB) return 0f

        // 3) ¿es «Morsis»?
        val feats = FloatArray(N_EMB * 96)
        for (i in 0 until N_EMB) System.arraycopy(embBuf[i], 0, feats, i * 96, 96)
        val p = OnnxTensor.createTensor(env, FloatBuffer.wrap(feats), longArrayOf(1, N_EMB.toLong(), 96)).use { t ->
            ww.run(mapOf(nombreWw to t)).use { r -> aplanar(r[0].value, 1)[0] }
        }
        predicciones++
        return if (predicciones <= 5) 0f else p   // openWakeWord ignora las primeras 5 (búferes a medio llenar)
    }

    /** Aplana la salida de ONNX (float[][]…) en un solo arreglo; con [n] se corta o se completa a ese largo. */
    private fun aplanar(v: Any?, n: Int): FloatArray {
        val lista = ArrayList<Float>()
        fun ir(x: Any?) {
            when (x) {
                is FloatArray -> for (f in x) lista.add(f)
                is Array<*> -> for (y in x) ir(y)
                is Float -> lista.add(x)
            }
        }
        ir(v)
        val largo = if (n == Int.MAX_VALUE) lista.size else n
        return FloatArray(largo) { if (it < lista.size) lista[it] else 0f }
    }

    /** Puntaje máximo que le da a un audio entero (con 1 s de silencio antes y después). Solo con el micrófono parado. */
    fun puntajeDe(audio: ShortArray, ganancia: Float = 1f): Float {
        reiniciar()
        val x = ShortArray(TASA + audio.size + TASA)
        for (i in audio.indices) x[TASA + i] = (audio[i] * ganancia).coerceIn(-32768f, 32767f).toInt().toShort()
        var mejor = 0f
        var i = 0
        while (i + PASO <= x.size) { mejor = max(mejor, procesar(x.copyOfRange(i, i + PASO))); i += PASO }
        reiniciar()
        return mejor
    }

    fun cerrar() { try { mel.close(); emb.close(); ww.close() } catch (_: Exception) { } }

    // ------------------------------------------------------------------ escucha continua
    @Volatile private var corriendo = false
    private var hilo: Thread? = null

    /**
     * Abre el micrófono y llama a [alPuntaje] cada 80 ms con la probabilidad y los últimos ~2 s de audio
     * (para la huella de «Solo mi voz»).
     */
    @SuppressLint("MissingPermission")
    fun iniciar(alPuntaje: (Float, () -> ShortArray, Int) -> Unit, alError: (String) -> Unit) {
        if (corriendo) return
        corriendo = true
        reiniciar()
        hilo = thread(name = "morsis-entrenado") {
            val min = AudioRecord.getMinBufferSize(TASA, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, TASA, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, max(min, TASA))
            } catch (e: Exception) { alError("no pude abrir el micrófono"); corriendo = false; return@thread }
            if (rec.state != AudioRecord.STATE_INITIALIZED) { alError("el micrófono está ocupado"); rec.release(); corriendo = false; return@thread }
            // Sin supresor de ruido: el detector se entrenó con ruido y el supresor le borra parte de la voz de lejos.
            val eco = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true } else null } catch (_: Exception) { null }
            rec.startRecording()
            val paso = ShortArray(PASO)
            val historia = ShortArray(TASA * 4)      // últimos 4 s
            var pos = 0
            try {
                while (corriendo) {
                    var leidos = 0
                    while (leidos < PASO && corriendo) { val n = rec.read(paso, leidos, PASO - leidos); if (n <= 0) break; leidos += n }
                    if (!corriendo || leidos < PASO) break
                    for (x in paso) { historia[pos] = x; pos = (pos + 1) % historia.size }
                    val p = try { procesar(paso) } catch (e: Throwable) { alError("falló el detector: " + e.javaClass.simpleName + " " + (e.message ?: "").take(150)); break }
                    val foto = pos
                    var pico = 0
                    for (x in paso) { val a = if (x < 0) -x.toInt() else x.toInt(); if (a > pico) pico = a }
                    alPuntaje(p, { ShortArray(historia.size) { historia[(foto + it) % historia.size] } }, pico)
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) { }
                try { eco?.release() } catch (_: Exception) { }
                rec.release()
                corriendo = false
            }
        }
    }

    fun detener() {
        corriendo = false
        try { hilo?.join(500) } catch (_: Exception) { }
        hilo = null
    }

    val activo get() = corriendo
}
