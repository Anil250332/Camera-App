package com.remotestream.camera.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action in BOOT_ACTIONS && context.getSystemService(UserManager::class.java)?.isUserUnlocked == true) {
            Log.i(TAG, "[${System.currentTimeMillis()}] Boot/update broadcast received: $action — starting standby service")
            CameraStreamingService.startStandby(context, fromBoot = true)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
