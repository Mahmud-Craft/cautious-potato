package com.aura.live.live

/** The 30 prebuilt Gemini Live voices documented by Google. */
data class Voice(
    val name: String,
    val style: String
) {
    val initial: String get() = name.take(1).uppercase()
    val label: String get() = "$name · $style"
}

object VoiceCatalog {

    const val DEFAULT = "Zephyr"

    val voices = listOf(
        Voice("Zephyr", "Bright"),
        Voice("Puck", "Upbeat"),
        Voice("Charon", "Informative"),
        Voice("Kore", "Firm"),
        Voice("Fenrir", "Excitable"),
        Voice("Leda", "Youthful"),
        Voice("Orus", "Firm"),
        Voice("Aoede", "Breezy"),
        Voice("Callirrhoe", "Easy-going"),
        Voice("Autonoe", "Bright"),
        Voice("Enceladus", "Breathy"),
        Voice("Iapetus", "Clear"),
        Voice("Umbriel", "Easy-going"),
        Voice("Algieba", "Smooth"),
        Voice("Despina", "Smooth"),
        Voice("Erinome", "Clear"),
        Voice("Algenib", "Gravelly"),
        Voice("Rasalgethi", "Informative"),
        Voice("Laomedeia", "Upbeat"),
        Voice("Achernar", "Soft"),
        Voice("Alnilam", "Firm"),
        Voice("Schedar", "Even"),
        Voice("Gacrux", "Mature"),
        Voice("Pulcherrima", "Forward"),
        Voice("Achird", "Friendly"),
        Voice("Zubenelgenubi", "Casual"),
        Voice("Vindemiatrix", "Gentle"),
        Voice("Sadachbia", "Lively"),
        Voice("Sadaltager", "Knowledgeable"),
        Voice("Sulafat", "Warm")
    )

    fun find(name: String): Voice =
        voices.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: voices.first()

    fun isKnown(name: String): Boolean =
        voices.any { it.name.equals(name, ignoreCase = true) }
}
