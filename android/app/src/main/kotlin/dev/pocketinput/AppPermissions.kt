package dev.pocketinput

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

private const val BLUETOOTH_REQUESTED = "bluetooth_permission_requested"
private const val ADVERTISE_REQUESTED = "advertise_permission_requested"
private const val NOTIFICATION_REQUESTED = "notification_permission_requested"

private fun ComponentActivity.requiresSettings(permission: String, preference: String): Boolean =
    getPreferences(Context.MODE_PRIVATE).getBoolean(preference, false) &&
        !ActivityCompat.shouldShowRequestPermissionRationale(this, permission)

internal fun ComponentActivity.requiresBluetoothSettings(): Boolean =
    requiresSettings(Manifest.permission.BLUETOOTH_CONNECT, BLUETOOTH_REQUESTED)

internal fun ComponentActivity.needsNotificationPermission(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

private fun ComponentActivity.appSettings() =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

private fun ComponentActivity.requestAccess(
    permission: String,
    preference: String,
    openSettings: Boolean,
    settings: Intent,
    launcher: ActivityResultLauncher<String>,
) {
    if (openSettings) {
        startActivity(settings)
    } else {
        getPreferences(Context.MODE_PRIVATE).edit().putBoolean(preference, true).apply()
        launcher.launch(permission)
    }
}

internal fun ComponentActivity.requestBluetoothAccess(openSettings: Boolean, launcher: ActivityResultLauncher<String>) =
    requestAccess(Manifest.permission.BLUETOOTH_CONNECT, BLUETOOTH_REQUESTED, openSettings, appSettings(), launcher)

internal fun ComponentActivity.requestBleAdvertising(launcher: ActivityResultLauncher<String>) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val permission = Manifest.permission.BLUETOOTH_ADVERTISE
    requestAccess(permission, ADVERTISE_REQUESTED, requiresSettings(permission, ADVERTISE_REQUESTED), appSettings(), launcher)
}

internal fun ComponentActivity.requestNotificationAccess(launcher: ActivityResultLauncher<String>) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val permission = Manifest.permission.POST_NOTIFICATIONS
    val settings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    requestAccess(permission, NOTIFICATION_REQUESTED, requiresSettings(permission, NOTIFICATION_REQUESTED), settings, launcher)
}
