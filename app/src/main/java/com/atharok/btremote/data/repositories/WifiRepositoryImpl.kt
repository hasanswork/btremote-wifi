package com.atharok.btremote.data.repositories

import android.content.Context
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.atharok.btremote.R
import com.atharok.btremote.data.wifi.WifiRemoteCore
import com.atharok.btremote.domain.entities.DeviceEntity
import com.atharok.btremote.domain.entities.DeviceHidConnectionState
import com.atharok.btremote.domain.entities.remoteInput.keyboard.virtualKeyboard.VirtualKeyboardLayout
import com.atharok.btremote.domain.repositories.BluetoothRepository
import com.atharok.btremote.domain.resources.Result
import kotlinx.coroutines.flow.StateFlow

/** The app's device repository, backed by the Wi-Fi link instead of Bluetooth. */
class WifiRepositoryImpl(
    private val context: Context,
    private val core: WifiRemoteCore
) : BluetoothRepository {

    override fun isBluetoothSupported(): Boolean = true
    override fun isBluetoothEnabled(): Boolean = true

    override fun getScannedDevices(): SnapshotStateList<DeviceEntity> = core.scannedDevices
    override fun registerBluetoothScannerReceiver() {}
    override fun unregisterBluetoothScannerReceiver() {}
    override fun startDiscovery(): Boolean = core.startDiscovery()
    override fun cancelDiscovery(): Boolean = core.cancelDiscovery()

    override fun getLocalDeviceName(): String = core.localDeviceName()
    override fun getBondedDevices(): List<DeviceEntity> = core.pairedDevices()
    override fun unpairDevice(address: String?): Result<Boolean> {
        val done = core.forget(address)
        return Result(
            value = done,
            message = context.getString(if (done) R.string.unpair_device_successful else R.string.unpair_device_failure)
        )
    }

    override fun startHidProfile(autoConnectDeviceAddress: String) = core.start(autoConnectDeviceAddress)
    override fun stopHidProfile() = core.stop()
    override fun isBluetoothServiceRunning(): StateFlow<Boolean> = core.serviceRunning
    override fun isBluetoothHidProfileRegistered(): StateFlow<Boolean> = core.registered
    override fun connectDevice(deviceAddress: String): Boolean = core.connect(deviceAddress)
    override fun disconnectDevice(): Boolean = core.disconnect()
    override fun getDeviceHidConnectionState(): StateFlow<DeviceHidConnectionState> = core.state
    override fun sendReport(id: Int, bytes: ByteArray): Boolean = core.sendReport(id, bytes)

    override suspend fun sendTextReport(
        text: String,
        virtualKeyboardLayout: VirtualKeyboardLayout,
        shouldSendEnter: Boolean
    ): Boolean = core.sendText(text, shouldSendEnter)
}
