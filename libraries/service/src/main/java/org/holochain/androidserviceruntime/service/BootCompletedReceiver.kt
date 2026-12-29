package org.holochain.androidserviceruntime.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.holochain.androidserviceruntime.client.HolochainServiceIntentActions

/**
 * BroadcastReceiver that starts the HolochainService when the device has finished booting,
 * and after the app was updated.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    private val logTag = "HolochainService BootCompletedReceiver"

    /**
     * Called when the device has completed booting, or the app was updated.
     *
     * An update stops the service, and Android does not restart it. For ACTION_BOOT_COMPLETED
     * and ACTION_MY_PACKAGE_REPLACED, if autostart is enabled, this starts the HolochainService
     * with the ACTION_BOOT_COMPLETED action.
     *
     * @param context The Context in which the receiver is running
     * @param intent The Intent being received
     */
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        Log.d(logTag, "onReceive ${intent.action}")

        // A service started with startForegroundService must enter the foreground, so only
        // start it when it will: a user who switched it off has autostart disabled
        try {
            if (AutostartConfigManagerFfi(context.filesDir.toString()).getEnabledConfig() == null) {
                Log.d(logTag, "Autostart is disabled, not starting")
                return
            }
        } catch (e: Exception) {
            Log.w(logTag, "Failed to read the autostart config, starting anyway", e)
        }

        val intent =
            Intent(context, HolochainService::class.java).apply {
                action = HolochainServiceIntentActions.ACTION_BOOT_COMPLETED
            }
        context.startForegroundService(intent)
    }
}
