package ar.com.ferreteriadnjr.morsis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiTest {
    @Test fun abiertasYCerradas() {
        assertTrue(Wifi.esLibre("[ESS]"))
        assertTrue(Wifi.esLibre(""))
        assertTrue(Wifi.esLibre("[OWE][ESS]"))
        assertFalse(Wifi.esLibre("[WPA2-PSK-CCMP][ESS]"))
        assertFalse(Wifi.esLibre("[WPA3-SAE-CCMP][ESS]"))
        assertFalse(Wifi.esLibre("[WEP][ESS]"))
        assertFalse(Wifi.esLibre("[WPA2-EAP-CCMP][ESS]"))
    }

    @Test fun listaOrdenadaSinRepetidas() {
        val r = Wifi.libres(listOf(
            Wifi.Red("Cafe", "[ESS]", -80),
            Wifi.Red("Muni", "[ESS]", -60),
            Wifi.Red("Cafe", "[ESS]", -55),
            Wifi.Red("Casa", "[WPA2-PSK-CCMP][ESS]", -40),
            Wifi.Red("", "[ESS]", -30)
        ))
        assertEquals(listOf("Cafe" to 87, "Muni" to 75), r)
    }
}
