package com.dashphone.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dashphone.app.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val settings = AppPreferences(context).settings.first()
                if (settings.role == "CLIENT" &&
                    settings.standbyEnabled &&
                    !settings.trustedDeviceAddress.isNullOrBlank()
                ) {
                    runCatching { ClientForegroundService.start(context) }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
