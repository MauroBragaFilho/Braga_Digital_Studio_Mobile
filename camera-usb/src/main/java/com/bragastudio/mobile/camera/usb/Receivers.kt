package com.bragastudio.mobile.camera.usb

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build

/**
 * Registra um receptor que só o próprio app (e o sistema) alcança. Android 13+: `RECEIVER_NOT_EXPORTED`.
 * Antes: protegido pela permissão de assinatura que o androidx.core declara no manifesto do app (a mesma
 * regra do `ContextCompat.registerReceiver`), sem puxar o androidx para este módulo.
 */
@SuppressLint("UnspecifiedRegisterReceiverFlag")
internal fun Context.registerNotExportedReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        registerReceiver(receiver, filter, "$packageName.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", null)
    }
}

internal fun Intent.usbDeviceExtra(): UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
} else {
    @Suppress("DEPRECATION")
    getParcelableExtra(UsbManager.EXTRA_DEVICE)
}
