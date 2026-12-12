package io.github.cia3ds.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.R
import io.github.cia3ds.jni.Cia3ds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AboutScreen() {
    val ctx = LocalContext.current
    val engineVersion = Cia3ds.version()
    var fullLicenseShown by rememberSaveable { mutableStateOf(false) }
    // The full texts are generated assets (see app/build.gradle.kts:
    // COPYING and LICENSE from the repo root, the archive libraries'
    // LICENSE-* assets beside them), read off the composition thread
    // only while the section is shown. A null text after loading
    // means the asset could not be read; the section then shows a
    // fallback instead of silently omitting it. Order: GPL, MIT,
    // then the four archive licences (labels beside extraLicenses).
    val licenseTexts = produceState<List<String?>?>(null, fullLicenseShown) {
        if (!fullLicenseShown) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            // Trimmed here, once, when the load lands -- never in
            // composition, where every recomposition would re-trim
            // the full COPYING text on the main thread.
            listOf(
                "COPYING", "LICENSE",
                "LICENSE-libarchive", "LICENSE-xz", "LICENSE-zstd", "LICENSE-bzip2",
            ).map { name -> readLicenseAsset(ctx, name)?.trim() }
        }
    }
    val scroll = rememberScrollState()
    val gplScroll = rememberScrollState()
    val mitScroll = rememberScrollState()
    val extraLicenseScrolls = remember { List(EXTRA_LICENSE_COUNT) { ScrollState(0) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(R.drawable.app_logo),
                    contentDescription = null,
                    modifier = Modifier.size(144.dp).clip(RoundedCornerShape(28.dp)),
                )
                Spacer(Modifier.width(20.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_version, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "${stringResource(R.string.about_engine_label)}: $engineVersion",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.about_blurb),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.about_license_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_license_summary),
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { fullLicenseShown = !fullLicenseShown }) {
                    Text(
                        if (fullLicenseShown)
                            stringResource(R.string.about_license_hide)
                        else
                            stringResource(R.string.about_license_show)
                    )
                }
                if (fullLicenseShown) {
                    // Null list: still loading. Loaded list with a null
                    // entry: that asset could not be read.
                    val texts = licenseTexts.value
                    val loadFailed = stringResource(R.string.about_license_load_failed)
                    Text(
                        stringResource(R.string.about_license_gpl),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    // Each license gets its own height-capped
                    // scrolling box: the full texts are tens of KB,
                    // and in the page's own scroll column they would
                    // stretch the page by their full height and lose
                    // the reader's place. Only the capped viewport
                    // is shown at once.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(240.dp)
                            .verticalScroll(gplScroll),
                    ) {
                        Text(
                            texts?.getOrNull(0) ?: if (texts != null) loadFailed else "",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(
                        stringResource(R.string.about_license_mit),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(240.dp)
                            .verticalScroll(mitScroll),
                    ) {
                        Text(
                            texts?.getOrNull(1) ?: if (texts != null) loadFailed else "",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    // The archive libraries' texts, each in its own
                    // capped scrolling box like the two above. An
                    // asset a build did not bundle reads null (the
                    // load-failed fallback), never a crash.
                    extraLicenses.forEachIndexed { index, labelRes ->
                        Text(
                            stringResource(labelRes),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp)
                                .verticalScroll(extraLicenseScrolls[index]),
                        ) {
                            Text(
                                texts?.getOrNull(2 + index) ?: if (texts != null) loadFailed else "",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.about_contributors_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_contributors),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.about_license_third_party_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_attribution),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.about_license_third_party),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

// The archive libraries whose full licence texts ride along as
// LICENSE-* assets (libarchive, liblzma, zstd, bzip2), in load
// order after COPYING and LICENSE above.
private val extraLicenses = listOf(
    R.string.about_license_libarchive,
    R.string.about_license_liblzma,
    R.string.about_license_zstd,
    R.string.about_license_bzip2,
)

private const val EXTRA_LICENSE_COUNT = 4

// Null when the asset cannot be read, so the caller can say so instead
// of showing nothing. Call off the main thread.
private fun readLicenseAsset(ctx: Context, name: String): String? =
    runCatching {
        ctx.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()
