package com.template.app.anova

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemperaturesTest {

    @Test fun `conversions round-trip`() {
        assertEquals(212f, Temperatures.cToF(100f), 0.001f)
        assertEquals(60f, Temperatures.fToC(140f), 0.001f)
        assertEquals(56.5f, Temperatures.fToC(Temperatures.cToF(56.5f)), 0.001f)
        assertEquals(56.5f, Temperatures.convert(56.5f, TempUnit.CELSIUS, TempUnit.CELSIUS), 0f)
        assertEquals(133.7f, Temperatures.convert(56.5f, TempUnit.CELSIUS, TempUnit.FAHRENHEIT), 0.001f)
        assertEquals(56.5f, Temperatures.toCelsius(133.7f, TempUnit.FAHRENHEIT), 0.001f)
    }

    @Test fun `parse accepts decimal comma and rejects junk`() {
        assertEquals(62.5f, Temperatures.parse("62,5")!!, 0f)
        assertEquals(62.5f, Temperatures.parse(" 62.5 ")!!, 0f)
        assertNull(Temperatures.parse(""))
        assertNull(Temperatures.parse("abc"))
        assertNull(Temperatures.parse("NaN"))
        assertNull(Temperatures.parse("Infinity"))
    }

    @Test fun `parseTarget converts fahrenheit input to celsius`() {
        val r = Temperatures.parseTarget("140", celsius = false)
        assertTrue(r is Temperatures.Parsed.Ok)
        assertEquals(60f, (r as Temperatures.Parsed.Ok).celsius, 0.001f)
    }

    @Test fun `parseTarget enforces the cooker range`() {
        assertTrue(Temperatures.parseTarget("96", celsius = true) is Temperatures.Parsed.Error)
        assertTrue(Temperatures.parseTarget("-1", celsius = true) is Temperatures.Parsed.Error)
        assertTrue(Temperatures.parseTarget("204", celsius = false) is Temperatures.Parsed.Error)
        assertTrue(Temperatures.parseTarget("", celsius = true) is Temperatures.Parsed.Error)
        assertTrue(Temperatures.parseTarget("95", celsius = true) is Temperatures.Parsed.Ok)
        // 203 °F is exactly 95 °C — must not be rejected by float rounding.
        assertTrue(Temperatures.parseTarget("203", celsius = false) is Temperatures.Parsed.Ok)
    }

    @Test fun `stored unit accepts legacy and short forms`() {
        assertEquals(TempUnit.FAHRENHEIT, Temperatures.unitFromStored("F"))
        assertEquals(TempUnit.FAHRENHEIT, Temperatures.unitFromStored("FAHRENHEIT"))
        assertEquals(TempUnit.CELSIUS, Temperatures.unitFromStored("C"))
        assertEquals(TempUnit.CELSIUS, Temperatures.unitFromStored("CELSIUS"))
    }
}
