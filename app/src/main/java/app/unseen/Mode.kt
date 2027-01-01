package app.unseen

/** What each way of seeing needs from the camera, and how it explains itself. */
enum class Mode(
    val label: String,
    val tip: String,
    val slider: String,
    val start: Float,
    val lockExposure: Boolean = false,
    val fast: Boolean = false,
    val history: Boolean = false,
) {
    PHOTO("Photo", "", "", 0f),
    PULSE("Pulse", "Prop the phone and frame a face, or cover the lens with a fingertip and turn the torch on.", "Strength", .4f, lockExposure = true),
    TREMOR("Tremor", "Prop the phone. Tiny vibrations, breathing and swaying get magnified.", "Magnify", .4f, lockExposure = true, fast = true),
    MOTION("Motion", "Prop the phone. Only what moves is lit, with a fading trail.", "Sensitivity", .5f, lockExposure = true),
    VANISH("Vanish", "Prop the phone. People and cars that keep moving disappear.", "Speed", .35f, lockExposure = true),
    SLICE("Time slice", "The bottom of the picture is now, the top is the past. Move something sideways.", "Time span", .7f, history = true),
    ECHO("Echo", "Three moments at once, one per colour. Still things look normal.", "Time gap", .35f, history = true),
    HIDDEN("Hidden", "Point at faded ink, stains, skin or old walls. Near-identical colours get pulled apart.", "Strength", .8f),
    DARK("Dark", "Hold still in the dark. Dozens of frames build up live. Tap to start again.", "Brightness", .35f),
    DOG("Dog", "The world with a dog's two colour receptors and softer eyesight.", "Blur", .35f),
}

/** Colour character. Values feed look.glsl. */
enum class Look(val label: String, val a: FloatArray, val mono: Boolean = false) {
    NATURAL("Natural", floatArrayOf(.12f, 1.02f, 0f, 0f)),
    RICH("Rich", floatArrayOf(.38f, 1.16f, .15f, 0f)),
    SOFT("Soft", floatArrayOf(.04f, .94f, .35f, .035f)),
    CINEMA("Cinema", floatArrayOf(.26f, .90f, .8f, .015f)),
    MONO("Mono", floatArrayOf(.36f, 0f, 0f, 0f), true),
}

/** Long side over short side. */
enum class Frame(val label: String, val ratio: Float) {
    FULL("4:3", 4f / 3), CLASSIC("3:2", 1.5f), WIDE("16:9", 16f / 9), PAN("65:24", 65f / 24), SQUARE("1:1", 1f)
}
