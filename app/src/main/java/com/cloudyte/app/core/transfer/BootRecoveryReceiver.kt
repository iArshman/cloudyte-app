package com.cloudyte.app.core.transfer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager != null && !userManager.isUserUnlocked) return
        WorkMaintenanceScheduler.scheduleBootRecovery(context)
        WorkMaintenanceScheduler.scheduleMaintenance(context)
        com.cloudyte.app.sync.AutoSyncManager.requestReschedule(context)
    }
}
