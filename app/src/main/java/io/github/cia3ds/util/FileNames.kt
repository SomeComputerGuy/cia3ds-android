package io.github.cia3ds.util

import java.util.Locale

// File-name policy for picked inputs (single files, zip entries and
// incoming intents): which names are 3DS ROMs, plain NDS/DSi ROMs or
// CIA files. Lives beside ZipEntries, the main consumer, so the
// extension list exists exactly once. Every helper accepts a plain
// file name or a zip entry path ("folder/game.cci").

// A ".cci" is the same NCSD cartridge image as a ".3ds", just under the
// other usual name, so input-name checks treat the two alike.
fun String.isThreeDsRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".cci") || lower.endsWith(".3ds")
}

// Plain NDS/DSi ROM names (a DSiWare title inside a .cia does not
// qualify; only the sniff or the TWL prefix test can tell those).
fun String.isNdsRomName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".nds") || lower.endsWith(".dsi") || lower.endsWith(".srl")
}

fun String.isCiaName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.endsWith(".cia")
}

// Every file name the single-file picker and incoming intents accept.
fun String.isSupportedInputName(): Boolean {
    val lower = substringAfterLast('/').lowercase(Locale.ROOT)
    return lower.isCiaName() || lower.isThreeDsRomName() || lower.isNdsRomName()
}

// The extension of a picked file name, a zip entry path, or a
// "<zip> / <entry>" display name: "" when the last path segment has
// no dot. Lets the already-decrypted check tell a same-extension
// output (a no-op) from a conversion (.nds -> .dsi).
fun inputExtensionOf(displayName: String): String =
    displayName.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
