package com.atharok.btremote.common.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat

// The Wi-Fi link needs no Bluetooth permission: only the (optional) notification permission is asked.
val bluetoothConnectPermissions: Array<String> by lazy {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        arrayOf(Manifest.permission.POST_NOTIFICATIONS) // Not mandatory
    else
        arrayOf()
}

val bluetoothScanPermissions: Array<String> by lazy { arrayOf() }

fun arePermissionsGranted(context: Context, permissions: Array<String>): Boolean {
    return permissions.all {
        if(it == Manifest.permission.POST_NOTIFICATIONS) // Not mandatory
            true
        else
            ActivityCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
}

fun arePermissionsGranted(permissions: Map<String, Boolean>): Boolean {
    return permissions.all {
        if(it.key == Manifest.permission.POST_NOTIFICATIONS) // Not mandatory
            true
        else it.value
    }
}

fun checkBluetoothConnectPermission(context: Context): Boolean = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    else -> ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
}

fun checkBluetoothScanPermission(context: Context): Boolean = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    else -> ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADMIN) == PackageManager.PERMISSION_GRANTED && ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
}