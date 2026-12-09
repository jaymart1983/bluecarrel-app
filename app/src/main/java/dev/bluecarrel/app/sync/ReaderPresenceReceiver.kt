package dev.bluecarrel.app.sync

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.bluecarrel.app.BluecarrelApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The reader turned up. Start the background service, which connects.
 *
 * Delivered by the Bluetooth stack from the scan [ReaderPresence] registers, so
 * it needs no running process: Android starts one to deliver it.
 */
class ReaderPresenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        // Already connected: the service is running for the link and there is
        // nothing to connect. (A controller that could not take FIRST_MATCH
        // reports every advertisement.)
        if ((app as? BluecarrelApp)?.engine?.isReaderConnected() == true) return
        // Deliberately not inspecting the scan results. The only decision they
        // support is "worth connecting now", and the engine re-checks the rest.
        if (!ReaderSyncService.start(app)) {
            // Android refused a background service start (Android 12+ with
            // battery optimisation on). Try anyway in whatever time the process
            // is given; the next foreground open catches up regardless.
            (app as? BluecarrelApp)?.engine?.onReaderNearby()
        }
    }
}

/** Re-arms the reader scan after a reboot, app update, or Bluetooth toggle. */
class ReaderScanRegistrar : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val shouldRegister = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> true
            BluetoothAdapter.ACTION_STATE_CHANGED ->
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
            else -> false
        }
        if (!shouldRegister) return
        // The paired address is in DataStore, which is read off the main thread.
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ReaderPresence.register(context)
            } finally {
                pending.finish()
            }
        }
    }
}
