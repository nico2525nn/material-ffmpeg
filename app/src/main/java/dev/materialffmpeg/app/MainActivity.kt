package dev.materialffmpeg.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
        if (savedInstanceState == null) handle(intent)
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
        uri?.let(vm::open)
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

    // Ask for the progress notification permission (Android 13+) once, at the first job. Jobs run even if denied
    val context = LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val askNotifications = {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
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
                onRun = { askNotifications(); vm.runCommand() },
                onCancel = vm::cancel,
                onBack = { screen = Screen.Home },
            )
            Screen.License -> LicenseScreen(onBack = { screen = Screen.Home })
            Screen.Home -> HomeScreen(
                vm = vm,
                input = input,
                job = job,
                onPick = pickMedia,
                onCommand = { askNotifications(); screen = Screen.Command },
                onLicense = { screen = Screen.License },
            )
        }
    }
}

private enum class Screen { Home, Command, License }
