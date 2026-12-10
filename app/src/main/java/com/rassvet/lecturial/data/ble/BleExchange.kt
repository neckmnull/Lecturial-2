package com.rassvet.lecturial.data.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.rassvet.lecturial.BuildConfig
import com.rassvet.lecturial.data.ScheduleRepository
import com.rassvet.lecturial.data.supabase.SharedSchedule
import com.rassvet.lecturial.data.supabase.SignedWeek
import com.rassvet.lecturial.data.supabase.toScheduleWeek
import com.rassvet.lecturial.model.ScheduleTarget
import com.rassvet.lecturial.model.UniversityZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Passes the group's signed current week between phones over Bluetooth LE, only while the app is open:
 * a phone with a signed week advertises it (a daily-changing tag of the group and when the site was loaded);
 * a phone whose week is over an hour old looks for 12 seconds for a newer one, reads it in parts over GATT
 * and keeps it only if the app's key signed it and it is its group's week (see docs/SECURITY.md).
 */
@SuppressLint("MissingPermission") // start() runs only with permissions()
class BleExchange(
    private val context: Context,
    private val shared: SharedSchedule,
    private val repository: ScheduleRepository,
) {
    private val manager get() = context.getSystemService(BluetoothManager::class.java)
    private var job: Job? = null
    private var server: BluetoothGattServer? = null
    private var advertising: AdvertiseCallback? = null
    private var lastScan = 0L

    /** Starts for [group] (on the app coming to the foreground); [onWeek] runs when a newer week was cached. */
    fun start(scope: CoroutineScope, group: String, onWeek: () -> Unit) {
        stop()
        if (!shared.enabled || !ScheduleTarget.isGroup(group) || !granted(context) || manager?.adapter?.isEnabled != true) return
        job = scope.launch {
            val weekStart = LocalDate.now(UniversityZone).with(DayOfWeek.MONDAY)
            val kept = shared.kept(group, weekStart)
            kept?.let { serve(it) }
            val mine = listOfNotNull(
                runCatching { repository.cachedWeek(group, weekStart) }.getOrNull()?.updatedAtMillis,
                kept?.fetchedAt?.toEpochMilli(),
            ).maxOrNull()
            val now = System.currentTimeMillis()
            if (mine != null && now - mine < STALE_MILLIS || now - lastScan < RESCAN_MILLIS) return@launch
            lastScan = now
            val week = withTimeoutOrNull(WINDOW_MILLIS) { fetch(group, weekStart, mine) } ?: return@launch
            shared.keep(week)
            serve(week)
            if (repository.offerWeek(week.toScheduleWeek(), week.fetchedAt.toEpochMilli())) onWeek()
        }
    }

    /** Stops everything (on the app leaving the foreground). */
    fun stop() {
        job?.cancel()
        job = null
        stopServing()
    }

    private fun tag(week: SignedWeek) = BleWire.tag(week.group, LocalDate.now(ZoneOffset.UTC), week.weekStart)

    private fun serve(week: SignedWeek) {
        stopServing()
        val parts = BleWire.split(BleWire.pack(week)) ?: return
        val advertiser = manager?.adapter?.bluetoothLeAdvertiser ?: return
        val asked = ConcurrentHashMap<String, Int>()
        server = manager?.openGattServer(context, object : BluetoothGattServerCallback() {
            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
            ) {
                val index = BleWire.index(value)?.takeIf { it in parts.indices }
                // a few nearby phones at most; a flood of new addresses must not grow the map forever
                if (index != null && (asked.containsKey(device.address) || asked.size < 64)) asked[device.address] = index
                if (responseNeeded) server?.sendResponse(device, requestId, if (index != null) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            }

            override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
                val part = parts[asked[device.address] ?: 0]
                if (offset !in 0..part.size) server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                else server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, part.copyOfRange(offset, part.size))
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) asked.remove(device.address)
            }
        })?.apply {
            addService(BluetoothGattService(BleWire.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(BluetoothGattCharacteristic(
                    BleWire.WEEK,
                    BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
                ))
            })
        } ?: return
        val callback = object : AdvertiseCallback() {}
        // Low power (about once a second), low range (a room), no device name: the scan side does the hurrying.
        runCatching {
            advertiser.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                    .setConnectable(true)
                    .build(),
                AdvertiseData.Builder().setIncludeDeviceName(false)
                    .addManufacturerData(BleWire.COMPANY, BleWire.advert(tag(week), week.fetchedAt)).build(),
                callback,
            )
            advertising = callback
        }
    }

    private fun stopServing() {
        advertising?.let { callback -> runCatching { manager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(callback) } }
        advertising = null
        runCatching { server?.close() }
        server = null
    }

    private suspend fun fetch(group: String, weekStart: LocalDate, mine: Long?): SignedWeek? {
        val tag = BleWire.tag(group, LocalDate.now(ZoneOffset.UTC), weekStart)
        val peer = newerPeer(tag, mine) ?: return null
        val parts = download(peer) ?: return null
        return BleWire.join(parts)?.let { BleWire.unpack(it, group, weekStart, BuildConfig.SNAPSHOT_PUBLIC_KEY) }
    }

    /** The first phone advertising [tag] with a week loaded later than [mine]; scans until found or cancelled. */
    private suspend fun newerPeer(tag: ByteArray, mine: Long?): BluetoothDevice? = suspendCancellableCoroutine { done ->
        val scanner = manager?.adapter?.bluetoothLeScanner ?: return@suspendCancellableCoroutine done.resume(null)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val theirs = BleWire.fetchedAt(result.scanRecord?.getManufacturerSpecificData(BleWire.COMPANY), tag) ?: return
                if (!BleWire.isNewer(theirs, mine) || !done.isActive) return
                runCatching { scanner.stopScan(this) }
                done.resume(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                if (done.isActive) done.resume(null)
            }
        }
        val prefix = BleWire.MAGIC + tag
        // The filter runs in the Bluetooth chip where it can: other devices around don't wake the app.
        val filter = ScanFilter.Builder().setManufacturerData(BleWire.COMPANY, prefix, ByteArray(prefix.size) { -1 }).build()
        // Full speed, but for the 12-second window only.
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        done.invokeOnCancellation { runCatching { scanner.stopScan(callback) } }
    }

    private class Event(val kind: Int, val status: Int = BluetoothGatt.GATT_SUCCESS, val value: ByteArray? = null)

    /** All parts of the peer's week, read one by one: write the part's index, read the part. */
    @Suppress("DEPRECATION") // the calls and callbacks before Android 13
    private suspend fun download(device: BluetoothDevice): List<ByteArray>? {
        val events = Channel<Event>(Channel.UNLIMITED)
        val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                events.trySend(Event(if (newState == BluetoothProfile.STATE_CONNECTED) CONNECTED else LOST, status))
            }
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) { events.trySend(Event(MTU, status)) }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) { events.trySend(Event(SERVICES, status)) }
            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                events.trySend(Event(WRITTEN, status))
            }
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                events.trySend(Event(READ, status, value))
            }
            @Deprecated("Before Android 13")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (Build.VERSION.SDK_INT < 33) events.trySend(Event(READ, status, characteristic.value))
            }
        }, BluetoothDevice.TRANSPORT_LE) ?: return null
        suspend fun await(kind: Int): Event? {
            while (true) {
                val event = events.receive()
                if (event.kind == LOST) return null
                if (event.kind == kind) return event.takeIf { it.status == BluetoothGatt.GATT_SUCCESS }
            }
        }
        try {
            await(CONNECTED) ?: return null
            gatt.requestMtu(517) // fewer round trips per part; works without it too
            await(MTU)
            gatt.discoverServices()
            await(SERVICES) ?: return null
            val characteristic = gatt.getService(BleWire.SERVICE)?.getCharacteristic(BleWire.WEEK) ?: return null
            val parts = mutableListOf<ByteArray>()
            var count = 1
            while (parts.size < count) {
                val index = BleWire.index(parts.size)
                if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(characteristic, index, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                else { characteristic.value = index; gatt.writeCharacteristic(characteristic) }
                await(WRITTEN) ?: return null
                gatt.readCharacteristic(characteristic)
                val part = await(READ)?.value ?: return null
                if (parts.isEmpty()) count = BleWire.count(part) ?: return null
                parts += part
            }
            return parts
        } finally {
            runCatching { gatt.disconnect(); gatt.close() }
        }
    }

    companion object {
        private const val CONNECTED = 0
        private const val LOST = 1
        private const val MTU = 2
        private const val SERVICES = 3
        private const val WRITTEN = 4
        private const val READ = 5

        /** A week younger than this isn't looked for. */
        private const val STALE_MILLIS = 60 * 60 * 1000L
        /** At most one search per this, however often the app is opened. */
        private const val RESCAN_MILLIS = 5 * 60 * 1000L
        /** The whole search: scan, connect, read. */
        private const val WINDOW_MILLIS = 12_000L

        /** Android 12 and later: the Nearby devices permissions, scanning never used for location. Before: location for scans. */
        val permissions: Array<String> =
            if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

        fun granted(context: Context): Boolean =
            permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
}
