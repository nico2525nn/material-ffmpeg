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
    private val jobs get() = (application as MaterialFfmpegApp).jobs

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

    // 画面が見えている間はエンジンを温めておく (起動の約 1 秒を隠す)
    override fun onStart() {
        super.onStart()
        jobs.prewarm()
        jobs.selfTestHardware()
    }

    override fun onStop() {
        jobs.releasePrewarm()
        super.onStop()
    }

    /** 他のアプリからの共有 (ACTION_SEND) / 開く (ACTION_VIEW) */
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
    var commandMode by rememberSaveable { mutableStateOf(false) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::open) }
    val pickMedia = { pick.launch(arrayOf("video/*", "audio/*", "image/*", "application/octet-stream")) }

    // 実行中の通知 (Android 13+) は最初のジョブの時に 1 回だけ許可を求める。拒否されてもジョブは動く
    val context = LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val askNotifications = {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    AnimatedContent(targetState = commandMode, label = "screen") { command_ ->
        if (command_) {
            CommandScreen(
                command = command,
                onCommandChange = { vm.command.value = it },
                input = input,
                job = job,
                log = log,
                onPick = pickMedia,
                onRun = { askNotifications(); vm.runCommand() },
                onCancel = vm::cancel,
                onBack = { commandMode = false },
            )
        } else {
            HomeScreen(
                vm = vm,
                input = input,
                job = job,
                onPick = pickMedia,
                onCommand = { askNotifications(); commandMode = true },
            )
        }
    }
}
