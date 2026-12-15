package code.name.monkey.retromusic.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Alarm / boot entry point for overnight volume-equalization scanning.
 */
class VolumeEqScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            -> VolumeEqScanScheduler.update(context)

            VolumeEqScanScheduler.ACTION_OVERNIGHT -> {
                VolumeEqScanScheduler.startOvernight(context)
                // Schedule the following night even if tonight's run is empty.
                VolumeEqScanScheduler.schedule(context)
            }

            VolumeEqScanScheduler.ACTION_SCAN_NOW ->
                VolumeEqScanScheduler.startScanNow(context)
        }
    }
}
