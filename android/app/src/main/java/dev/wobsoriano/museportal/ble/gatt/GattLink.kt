package dev.wobsoriano.museportal.ble.gatt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.IBinder
import java.util.UUID

/** Common transport operations for pairing, independent of the Android Bluetooth API version. */
internal interface GattLink {
  fun registerServer(events: DirectGatt.ServerEvents)
  fun unregisterServer(serverIf: Int)
  fun serverDisconnect(serverIf: Int, address: String)
  fun addService(serverIf: Int, service: BluetoothGattService): Boolean
  fun sendResponse(serverIf: Int, address: String, requestId: Int, status: Int, offset: Int, value: ByteArray?)
  fun sendNotification(serverIf: Int, address: String, handle: Int, confirm: Boolean, value: ByteArray): Boolean
  fun startAdvertisingSet(
      parameters: AdvertisingSetParameters,
      data: AdvertiseData,
      scanResponse: AdvertiseData?,
      events: DirectGatt.AdvertisingEvents,
  )
  fun stopAdvertisingSet()
  fun close()
}

internal fun connectGatt(context: Context): GattLink? =
    when (Build.VERSION.SDK_INT) {
      Build.VERSION_CODES.P -> DirectGatt.connect(context)?.let(::LegacyGattLink)
      Build.VERSION_CODES.Q -> context.getSystemService(BluetoothManager::class.java)?.let { PublicGattLink(context, it) }
      else -> null
    }

/** Keep the Android 9 implementation and its binder protocol as-is. */
private class LegacyGattLink(private val gatt: DirectGatt) : GattLink {
  private var advertising: IBinder? = null

  override fun registerServer(events: DirectGatt.ServerEvents) =
      gatt.registerServer(UUID.randomUUID(), DirectGatt.serverCallback(events))

  override fun unregisterServer(serverIf: Int) = gatt.unregisterServer(serverIf)
  override fun serverDisconnect(serverIf: Int, address: String) = gatt.serverDisconnect(serverIf, address)
  override fun addService(serverIf: Int, service: BluetoothGattService): Boolean {
    gatt.addService(serverIf, service)
    return true
  }
  override fun sendResponse(serverIf: Int, address: String, requestId: Int, status: Int, offset: Int, value: ByteArray?) =
      gatt.sendResponse(serverIf, address, requestId, status, offset, value)
  override fun sendNotification(serverIf: Int, address: String, handle: Int, confirm: Boolean, value: ByteArray): Boolean {
    gatt.sendNotification(serverIf, address, handle, confirm, value)
    return true
  }
  override fun startAdvertisingSet(
      parameters: AdvertisingSetParameters,
      data: AdvertiseData,
      scanResponse: AdvertiseData?,
      events: DirectGatt.AdvertisingEvents,
  ) {
    val callback = DirectGatt.advertisingCallback(events)
    advertising = callback
    gatt.startAdvertisingSet(parameters, data, scanResponse, callback)
  }
  override fun stopAdvertisingSet() {
    advertising?.let(gatt::stopAdvertisingSet)
    advertising = null
  }
  override fun close() = gatt.close()
}

/** Android 10 Portal models expose BLE through the standard framework GATT server and advertiser. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private class PublicGattLink(private val context: Context, private val manager: BluetoothManager) : GattLink {
  private val adapter = manager.adapter
  private var server: BluetoothGattServer? = null
  private var advertiser: BluetoothLeAdvertiser? = null
  private var advertising: AdvertisingSetCallback? = null

  override fun registerServer(events: DirectGatt.ServerEvents) {
    val callback = object : BluetoothGattServerCallback() {
      override fun onServiceAdded(status: Int, service: BluetoothGattService) =
          events.onServiceAdded(status, service)

      override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
        events.onConnectionState(status, SERVER, newState == BluetoothProfile.STATE_CONNECTED, device.address)
      }

      override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = events.onMtuChanged(device.address, mtu)

      override fun onCharacteristicReadRequest(
          device: BluetoothDevice,
          requestId: Int,
          offset: Int,
          characteristic: BluetoothGattCharacteristic,
      ) = events.onReadRequest(device.address, requestId, offset, characteristic.instanceId)

      // The common peripheral treats TX's sole CCCD as the next handle after TX.
      override fun onDescriptorReadRequest(
          device: BluetoothDevice,
          requestId: Int,
          offset: Int,
          descriptor: BluetoothGattDescriptor,
      ) = events.onReadRequest(device.address, requestId, offset, descriptor.characteristic.instanceId + 1)

      override fun onCharacteristicWriteRequest(
          device: BluetoothDevice,
          requestId: Int,
          characteristic: BluetoothGattCharacteristic,
          preparedWrite: Boolean,
          responseNeeded: Boolean,
          offset: Int,
          value: ByteArray,
      ) = events.onWriteRequest(device.address, requestId, offset, preparedWrite, responseNeeded, characteristic.instanceId, value)

      override fun onDescriptorWriteRequest(
          device: BluetoothDevice,
          requestId: Int,
          descriptor: BluetoothGattDescriptor,
          preparedWrite: Boolean,
          responseNeeded: Boolean,
          offset: Int,
          value: ByteArray,
      ) = events.onWriteRequest(
          device.address, requestId, offset, preparedWrite, responseNeeded, descriptor.characteristic.instanceId + 1, value)

      override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) =
          events.onExecuteWrite(device.address, requestId, execute)

      override fun onNotificationSent(device: BluetoothDevice, status: Int) =
          events.onNotificationSent(device.address, status)
    }
    server = manager.openGattServer(context, callback)
    events.onServerRegistered(if (server != null) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, SERVER)
  }

  override fun unregisterServer(serverIf: Int) = closeServer()

  override fun serverDisconnect(serverIf: Int, address: String) {
    server?.cancelConnection(adapter.getRemoteDevice(address))
  }

  override fun addService(serverIf: Int, service: BluetoothGattService): Boolean =
      server?.addService(service) == true

  override fun sendResponse(serverIf: Int, address: String, requestId: Int, status: Int, offset: Int, value: ByteArray?) {
    server?.sendResponse(adapter.getRemoteDevice(address), requestId, status, offset, value)
  }

  override fun sendNotification(serverIf: Int, address: String, handle: Int, confirm: Boolean, value: ByteArray): Boolean {
    val server = server ?: return false
    val characteristic = server.services.asSequence()
        .flatMap { it.characteristics.asSequence() }
        .firstOrNull { it.instanceId == handle } ?: return false
    characteristic.value = value
    return server.notifyCharacteristicChanged(adapter.getRemoteDevice(address), characteristic, confirm)
  }

  override fun startAdvertisingSet(
      parameters: AdvertisingSetParameters,
      data: AdvertiseData,
      scanResponse: AdvertiseData?,
      events: DirectGatt.AdvertisingEvents,
  ) {
    val advertiser = adapter.bluetoothLeAdvertiser ?: throw IllegalStateException("Bluetooth LE advertiser unavailable")
    val callback = object : AdvertisingSetCallback() {
      override fun onAdvertisingSetStarted(advertisingSet: AdvertisingSet?, txPower: Int, status: Int) =
          events.onStarted(0, txPower, status)
    }
    this.advertiser = advertiser
    advertising = callback
    advertiser.startAdvertisingSet(parameters, data, scanResponse, null, null, callback)
  }

  override fun stopAdvertisingSet() {
    advertising?.let { advertiser?.stopAdvertisingSet(it) }
    advertising = null
    advertiser = null
  }

  private fun closeServer() {
    server?.close()
    server = null
  }

  override fun close() {
    stopAdvertisingSet()
    closeServer()
  }

  companion object {
    private const val SERVER = 0
  }
}
