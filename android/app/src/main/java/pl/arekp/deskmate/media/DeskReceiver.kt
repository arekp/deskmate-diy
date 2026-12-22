package pl.arekp.deskmate.media

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import pl.arekp.deskmate.Privacy

internal const val BOOT = "boot"
internal const val DOCK = "dock"
internal const val RESUME = "resume"
internal const val LAST = "last"
internal fun Context.deskPrefs() = getSharedPreferences("player_desk", Context.MODE_PRIVATE)
internal fun Context.unlocked() =
    getSystemService(PowerManager::class.java)?.isInteractive == true &&
        getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

class DeskReceiver : BroadcastReceiver() {
    companion object {
        internal var visible: PlayerDesk? = null
        internal var pendingFace = false
        internal const val NOTICE = 5821
        internal const val CHANNEL = "stationary"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val option = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> BOOT
            Intent.ACTION_POWER_CONNECTED -> DOCK
            Intent.ACTION_DOCK_EVENT -> {
                if (intent.getIntExtra(Intent.EXTRA_DOCK_STATE, 0) <= 0) return
                DOCK
            }
            else -> return
        }
        val prefs = context.deskPrefs()
        val privateMode = Privacy.active(context)
        if (privateMode) prefs.edit().remove(LAST).apply()
        val launch = deskLaunch(
            prefs.getBoolean(option, false), privateMode, context.unlocked(), visible != null,
            context.getSystemService(DevicePolicyManager::class.java)
                ?.isDeviceOwnerApp(context.packageName) == true,
        )
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP) ?: return
        when (launch) {
            Launch.NONE -> return
            Launch.FACE -> {
                visible?.onReturnToFace?.invoke()
                return
            }
            Launch.START -> {
                pendingFace = true
                if (runCatching { context.startActivity(open) }.isSuccess) return
            }
            Launch.NOTIFY -> Unit
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Tryb stacjonarny", NotificationManager.IMPORTANCE_DEFAULT))
        val action = PendingIntent.getActivity(context, NOTICE, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(
            NOTICE, Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Alfred")
                .setContentText("Dotknij, aby otworzyć ekran twarzy")
                .setContentIntent(action)
                .setAutoCancel(true)
                .build(),
        )
        pendingFace = true
    }
}
