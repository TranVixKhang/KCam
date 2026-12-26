package com.kcam.app

enum class FilterPreset(
    val id: Int,
    val displayName: String,
    val shortName: String
) {
    ORIGINAL(0, "Original", "ORIGINAL"),
    LEICA_AUTHENTIC(1, "Leica Authentic", "LEICA AUTHENTIC"),
    LEICA_VIBRANT(2, "Leica Vibrant", "LEICA VIBRANT"),
    TOKYO_AIRY(3, "Tokyo Airy", "TOKYO AIRY");

    fun next(): FilterPreset {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    fun prev(): FilterPreset {
        val all = entries
        return all[(ordinal - 1 + all.size) % all.size]
    }
}
