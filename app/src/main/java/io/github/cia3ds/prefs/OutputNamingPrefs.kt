package io.github.cia3ds.prefs

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat

const val DEFAULT_OUTPUT_TEMPLATE = "{name}-decrypted"

private const val PREFS_NAME = "cia3ds-prefs"
private const val KEY_TEMPLATE = "output_template"

private fun Context.outputPrefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

fun loadOutputTemplate(ctx: Context): String =
    ctx.outputPrefs().getString(KEY_TEMPLATE, null)?.takeIf { it.isNotBlank() }
        ?: DEFAULT_OUTPUT_TEMPLATE

fun saveOutputTemplate(ctx: Context, template: String) {
    ctx.outputPrefs().edit().putString(KEY_TEMPLATE, template).apply()
}

fun applyTemplate(template: String, name: String, format: OutputFormat): String =
    applyTemplate(template, name, format.extension, format.extension)

fun applyTemplate(template: String, name: String, format: NdsOutputFormat): String =
    applyTemplate(template, name, format.token(), format.extension)

private fun applyTemplate(template: String, name: String, token: String, extension: String): String {
    val raw = template.takeIf { it.isNotBlank() } ?: DEFAULT_OUTPUT_TEMPLATE
    // Single pass over the template: substituted text is appended
    // verbatim and never re-scanned, so a file actually named
    // "{format}.cia" keeps its name ("{format}-decrypted.cia")
    // instead of having the "{format}" inside its name substituted
    // as if it were template.
    val body = StringBuilder(raw.length + name.length + token.length)
    var i = 0
    while (i < raw.length) {
        when {
            raw.startsWith("{name}", i) -> {
                body.append(name)
                i += "{name}".length
            }
            raw.startsWith("{format}", i) -> {
                body.append(token)
                i += "{format}".length
            }
            else -> {
                body.append(raw[i])
                i += 1
            }
        }
    }
    var result = body.toString()
    val trailingToken = ".$token"
    val trailingExtension = ".$extension"
    when {
        result.endsWith(trailingToken, ignoreCase = true) ->
            result = result.dropLast(trailingToken.length)
        result.endsWith(trailingExtension, ignoreCase = true) ->
            result = result.dropLast(trailingExtension.length)
    }
    return "$result.$extension"
}

@Composable
fun rememberOutputTemplateState(): MutableState<String> {
    val ctx = LocalContext.current
    return remember { mutableStateOf(loadOutputTemplate(ctx)) }
}
