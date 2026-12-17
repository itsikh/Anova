package com.template.app.anova

/**
 * Temperature helpers. Internally the app works in Celsius (the cloud pushes both units and
 * commands are sent in C); conversion to the user's preferred unit happens only for display
 * and input. Pure Kotlin so it can be unit-tested.
 */
object Temperatures {
    /** Sous-vide setpoint range accepted by Anova's cloud (official client caps at 95 °C). */
    const val MIN_TARGET_C = 0f
    const val MAX_TARGET_C = 95f

    fun cToF(c: Float): Float = c * 9f / 5f + 32f
    fun fToC(f: Float): Float = (f - 32f) * 5f / 9f

    /** Converts [value] in [unit] to Celsius. */
    fun toCelsius(value: Float, unit: TempUnit): Float =
        if (unit == TempUnit.FAHRENHEIT) fToC(value) else value

    /** Converts a Celsius value to the display unit. */
    fun fromCelsius(c: Float, celsius: Boolean): Float = if (celsius) c else cToF(c)

    /** Converts between two units. */
    fun convert(value: Float, from: TempUnit, to: TempUnit): Float = when {
        from == to -> value
        to == TempUnit.FAHRENHEIT -> cToF(value)
        else -> fToC(value)
    }

    /** Parses a user-typed number, accepting a decimal comma ("62,5"). Null if not a number. */
    fun parse(text: String): Float? =
        text.trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }

    sealed interface Parsed {
        data class Ok(val celsius: Float) : Parsed
        data class Error(val message: String) : Parsed
    }

    /**
     * Parses a target temperature typed in the display unit and validates it against the
     * cooker's range. Returns the value in Celsius or a user-facing error.
     */
    fun parseTarget(text: String, celsius: Boolean): Parsed {
        val v = parse(text) ?: return Parsed.Error("Enter a number")
        val c = if (celsius) v else fToC(v)
        if (c < MIN_TARGET_C - 0.05f || c > MAX_TARGET_C + 0.05f) {
            val lo = fromCelsius(MIN_TARGET_C, celsius)
            val hi = fromCelsius(MAX_TARGET_C, celsius)
            val sym = if (celsius) "°C" else "°F"
            return Parsed.Error("Must be between %.0f and %.0f%s".format(lo, hi, sym))
        }
        return Parsed.Ok(c.coerceIn(MIN_TARGET_C, MAX_TARGET_C))
    }

    /** Unit stored in history rows: older rows used "CELSIUS"/"FAHRENHEIT", spec says "C"/"F". */
    fun unitFromStored(stored: String): TempUnit =
        if (stored.equals("F", true) || stored.equals("FAHRENHEIT", true)) TempUnit.FAHRENHEIT
        else TempUnit.CELSIUS
}
