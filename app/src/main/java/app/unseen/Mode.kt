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
    PULSE("Pulse", "Prop the phone and frame a face, or cover the lens with a fingertip and turn the light on.", "Strength", .4f, lockExposure = true),
    TREMOR("Tremor", "Prop the phone. Tiny vibrations, breathing and swaying get magnified.", "Magnify", .4f, lockExposure = true, fast = true),
    MOTION("Motion", "Prop the phone. Only what moves is lit, with a fading trail.", "Sensitivity", .5f, lockExposure = true),
    VANISH("Vanish", "Prop the phone. People and cars that keep moving disappear.", "Speed", .35f, lockExposure = true),
    SLICE("Time slice", "The bottom of the picture is now, the top is the past. Move something sideways.", "Time span", .7f, history = true),
    ECHO("Echo", "Three moments at once, one per colour. Still things look normal.", "Time gap", .35f, history = true),
    HIDDEN("Hidden", "Point at faded ink, stains, skin or old walls. Near-identical colours get pulled apart.", "Strength", .8f),
    DARK("Dark", "Hold still in the dark. Dozens of frames build up live. Tap to start again.", "Brightness", .35f),
    DOG("Dog", "The world with a dog's two colour receptors and softer eyesight.", "Blur", .35f),
}
