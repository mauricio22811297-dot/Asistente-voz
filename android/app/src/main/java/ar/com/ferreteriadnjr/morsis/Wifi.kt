package ar.com.ferreteriadnjr.morsis

/**
 * Redes WiFi libres (sin contraseña) que el celu ve cerca. Android no deja que una app conecte el celu sola a una
 * red: Morsis las nombra por voz y abre el panel de WiFi para que el dueño se conecte con un toque.
 */
object Wifi {
    data class Red(val nombre: String, val seguridad: String, val dbm: Int)

    /** Sin WEP/WPA/PSK/EAP/SAE = abierta. OWE ("Enhanced Open") también es libre: no pide clave, pero va cifrada. */
    fun esLibre(seguridad: String): Boolean {
        val s = seguridad.uppercase()
        if (s.contains("OWE")) return true
        return listOf("WEP", "WPA", "PSK", "EAP", "SAE").none { s.contains(it) }
    }

    /** Señal en 0..100 a partir de los dBm (-90 o menos = 0, -50 o más = 100). */
    fun senal(dbm: Int): Int = (((dbm + 90).coerceIn(0, 40)) * 100) / 40

    /** Libres, sin nombre vacío ni repetidas (se queda la de mejor señal), de la más fuerte a la más débil. */
    fun libres(redes: List<Red>): List<Pair<String, Int>> =
        redes.filter { it.nombre.isNotBlank() && esLibre(it.seguridad) }
            .groupBy { it.nombre }
            .map { (nombre, rs) -> nombre to senal(rs.maxOf { it.dbm }) }
            .sortedByDescending { it.second }
}
