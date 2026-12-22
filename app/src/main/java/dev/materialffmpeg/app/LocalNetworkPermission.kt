package dev.materialffmpeg.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.materialffmpeg.command.LocalNetwork

/** Android 17+ blocks the local network for apps without this permission. FFmpeg only sees connections that fail */
object LocalNetworkPermission {
    const val NAME = Manifest.permission.ACCESS_LOCAL_NETWORK

    /** The command with these arguments needs the permission, and it is not granted */
    fun isMissingFor(context: Context, args: List<String>): Boolean = Build.VERSION.SDK_INT >= 37 &&
        ContextCompat.checkSelfPermission(context, NAME) != PackageManager.PERMISSION_GRANTED && LocalNetwork.isUsed(args)
}
