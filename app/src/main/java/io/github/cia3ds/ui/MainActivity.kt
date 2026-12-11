package io.github.cia3ds.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.cia3ds.R
import io.github.cia3ds.prefs.rememberOutputTemplateState

val LocalIncomingUri = compositionLocalOf<MutableState<Uri?>> {
    error("LocalIncomingUri not provided")
}

val LocalOutputTemplate = compositionLocalOf<MutableState<String>> {
    error("LocalOutputTemplate not provided")
}

class MainActivity : ComponentActivity() {

    private var incomingUriState: MutableState<Uri?>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initial = extractUri(intent)
        setContent {
            val incoming = remember { mutableStateOf(initial) }
            incomingUriState = incoming
            Cia3dsApp(incoming)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractUri(intent)?.let { uri ->
            incomingUriState?.value = uri
        }
    }

    private fun extractUri(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
    }
}

@Composable
fun Cia3dsApp(incomingUri: MutableState<Uri?>) {
    val themePref = rememberThemePrefState()
    val outputTemplate = rememberOutputTemplateState()
    CompositionLocalProvider(
        LocalThemePref provides themePref,
        LocalIncomingUri provides incomingUri,
        LocalOutputTemplate provides outputTemplate,
    ) {
        Cia3dsTheme(pref = themePref.value) {
            var screen by rememberSaveable { mutableStateOf(Screen.Decrypt) }
            val appScope = rememberCoroutineScope()
            val decryptState = viewModel<DecryptUiState>()
            BackHandler(enabled = screen != Screen.Decrypt) {
                screen = Screen.Decrypt
            }
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    when (screen) {
                        Screen.Decrypt -> DecryptTopBar(
                            onSettings = { screen = Screen.Settings },
                            onAbout = { screen = Screen.About },
                        )
                        Screen.Settings -> SubScreenTopBar(
                            titleRes = R.string.settings_title,
                            onBack = { screen = Screen.Decrypt },
                        )
                        Screen.About -> SubScreenTopBar(
                            titleRes = R.string.about_title,
                            onBack = { screen = Screen.Decrypt },
                        )
                    }
                },
            ) { innerPadding ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .navigationBarsPadding(),
                ) {
                    when (screen) {
                        Screen.Decrypt -> DecryptScreen(decryptState, appScope)
                        Screen.Settings -> SettingsScreen()
                        Screen.About -> AboutScreen()
                    }
                }
            }
        }
    }
}

private enum class Screen { Decrypt, Settings, About }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DecryptTopBar(onSettings: () -> Unit, onAbout: () -> Unit) {
    TopAppBar(
        title = { Text(stringResource(R.string.app_name)) },
        actions = {
            IconButton(onClick = onSettings) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.nav_settings),
                )
            }
            IconButton(onClick = onAbout) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = stringResource(R.string.nav_about),
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubScreenTopBar(titleRes: Int, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(stringResource(titleRes)) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                )
            }
        },
    )
}
