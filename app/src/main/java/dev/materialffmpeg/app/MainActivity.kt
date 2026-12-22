package dev.materialffmpeg.app

import android.Manifest
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()
    private val app get() = application as MaterialFfmpegApp

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Opened again from the recent apps, the activity gets its old intent; the file may be long gone
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromRecents) handle(intent)
        setContent { AppTheme { App(vm) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    // Keep the engine warm while visible (hides the ~1 s startup)
    override fun onStart() {
        super.onStart()
        app.prewarm()
        app.selfTest.start()
    }

    override fun onStop() {
        app.selfTest.stop()
        app.releasePrewarm()
        super.onStop()
    }

    /** Share (ACTION_SEND) / open (ACTION_VIEW) from other apps */
    private fun handle(intent: Intent?) {
        val uri = when (intent?.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        when (uri?.scheme) {
            null -> Unit
            ContentResolver.SCHEME_CONTENT -> vm.open(uri)
            // Any app can send an intent, and FFmpeg would open http: and files private to this app as well
            else -> Toast.makeText(this, R.string.error_unsupported_link, Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
private fun App(vm: MainViewModel) {
    val input by vm.input.collectAsStateWithLifecycle()
    val job by vm.job.collectAsStateWithLifecycle()
    val log by vm.log.collectAsStateWithLifecycle()
    val command by vm.command.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(Screen.Home) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::open) }
    val pickMedia = { pick.launch(arrayOf("video/*", "audio/*", "image/*", "application/octet-stream")) }

    // Asks for the progress notification permission (Android 13+) when a job starts. Jobs run even if denied
    val context = LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val notificationsMissing = {
        Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    }
    val askNotifications = { if (notificationsMissing()) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
    // This one has to be answered first. When it is denied, the command runs anyway and says why it may fail.
    // An empty result is no answer: Android returns it for a second request while the first one is open
    val localNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { if (it.isNotEmpty()) vm.runCommand() }
    val runCommand = {
        if (LocalNetworkPermission.isMissingFor(context, vm.commandArguments())) {
            localNetwork.launch(listOfNotNull(LocalNetworkPermission.NAME, Manifest.permission.POST_NOTIFICATIONS.takeIf { notificationsMissing() }).toTypedArray())
        } else {
            askNotifications()
            vm.runCommand()
        }
    }

    AnimatedContent(targetState = screen, label = "screen") { target ->
        when (target) {
            Screen.Command -> CommandScreen(
                command = command,
                onCommandChange = { vm.command.value = it },
                input = input,
                job = job,
                log = log,
                onPick = pickMedia,
                onRun = runCommand,
                onCancel = vm::cancel,
                onBack = { screen = Screen.Home },
            )
            Screen.License -> LicenseScreen(onBack = { screen = Screen.Home })
            Screen.Home -> HomeScreen(
                vm = vm,
                input = input,
                job = job,
                onPick = pickMedia,
                onRun = { askNotifications(); vm.run() },
                onRetry = { askNotifications(); vm.retryWithSoftware(it) },
                onCommand = { screen = Screen.Command },
                onLicense = { screen = Screen.License },
            )
        }
    }
}

private enum class Screen { Home, Command, License }
