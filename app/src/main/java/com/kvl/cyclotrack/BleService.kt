package com.kvl.cyclotrack

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.coroutineScope
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.logEvent
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.kvl.cyclotrack.events.BluetoothActionEvent
import com.kvl.cyclotrack.events.ConnectedBikeEvent
import com.kvl.cyclotrack.util.SystemUtils
import com.kvl.cyclotrack.util.getIntValue
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import javax.inject.Inject

data class HrmData(
    val batteryLevel: Byte?,
    val bpm: Short?,
    val energyExpended: Short? = null,
    val rrIntervals: String? = null,
    val timestamp: Long? = null,
)

data class SpeedData(
    val batteryLevel: Byte?,
    val revolutionCount: Int?,
    val lastEvent: Int?,
    val rpm: Float?,
    val timestamp: Long? = null,
)

data class CadenceData(
    val batteryLevel: Byte?,
    val revolutionCount: Int?,
    val lastEvent: Int?,
    val rpm: Float?,
    val timestamp: Long? = null,
)

@AndroidEntryPoint
class BleService @Inject constructor(
    private val context: Application,
    private val externalSensorRepository: ExternalSensorRepository,
    private val bikeRepository: BikeRepository,
) : LifecycleService() {
    private var connectedBike: Bike? = null
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val addresses = object {
        var hrm: String? = null
        var speed: String? = null
        var cadence: String? = null
        var radar: String? = null
    }
    private val logTag = "BleService"
    private val scanCallbacks = linkedMapOf<String, ScanCallback>()
    private val gatts = linkedMapOf<String, BluetoothGatt>()
    private val connectionStates = mutableMapOf<String, Int>()
    private val reconnectLimiter = BleReconnectLimiter()
    private val reconnectJobs = mutableMapOf<String, Job>()
    private var connectionsEnabled = false
    private val bluetoothOperations = BleOperationQueue(lifecycle.coroutineScope) { error ->
        Log.e(logTag, "Bluetooth operation failed", error)
        FirebaseCrashlytics.getInstance().recordException(error)
    }

    private var hrmSensor = HrmData(null, null)
    private var cadenceSensor = CadenceData(null, null, null, null)
    private var speedSensor = SpeedData(null, null, null, null)

    private fun getFitnessMachineFeatures(gatt: BluetoothGatt) {
        val featureChar = gatt
            .getService(getGattUuid(fitnessMachineServiceId))
            ?.getCharacteristic(getGattUuid(fitnessMachineFeatureCharacteristicId))
        Log.v(logTag, "read supported fitness machine features: ${featureChar?.uuid}")
        try {
            featureChar?.let { gatt.readCharacteristic(it) }
        } catch (e: SecurityException) {
            Log.w(logTag, "Bluetooth permissions have not been granted", e)
        }
    }

    private val receiveBluetoothStateChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.ERROR
                    )) {
                        BluetoothAdapter.STATE_ON -> {
                            Log.d(logTag, "Detected Bluetooth ON")
                            initialize()
                        }

                        BluetoothAdapter.STATE_OFF -> {
                            Log.d(logTag, "Detected Bluetooth OFF")
                            disconnect()
                        }
                    }
                }
            }
        }
    }

    init {
        context.registerReceiver(
            receiveBluetoothStateChanges,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        )
    }

    // Various callback methods defined by the BLE API.
    private val genericGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int,
        ) {
            bluetoothOperations.submit {
                val address = gatt.device.address
                if (!connectionsEnabled || gatts[address] !== gatt) return@submit
                connectionStates[address] = newState
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        reconnectJobs.remove(address)?.cancel()
                        Log.i(logTag, "Connected to GATT server $address.")
                        try {
                            Log.i(
                                logTag,
                                "Attempting to start service discovery: ${gatt.discoverServices()}"
                            )
                        } catch (e: SecurityException) {
                            Log.w(logTag, "Bluetooth permissions have not been granted", e)
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        Log.i(logTag, "Disconnected $address from GATT server.")
                        reconnect(gatt)
                    }
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int,
        ) {
            Log.d(logTag, "Write descriptor finished")
            super.onDescriptorWrite(gatt, descriptor, status)
            if (gatt != null && descriptor != null) {
                try {
                    gatt.setCharacteristicNotification(descriptor.characteristic, true)
                } catch (e: SecurityException) {
                    Log.w(logTag, "Bluetooth permissions have not been granted", e)
                }
                //TODO: Trigger next stage in pipeline here that would allow setup of
                // other notifications or reads like battery level below
                // Be careful you can cause an infinite loop!
            }
        }

        // New services discovered
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            with(gatt) {
                Log.d(logTag, "Discovered services: $status")
                printGattTable()
                when {
                    hasCharacteristic(
                        heartRateServiceUuid,
                        hrmCharacteristicUuid
                    ) -> enableNotifications(
                        gatt,
                        gatt.getService(heartRateServiceUuid)
                            .getCharacteristic(hrmCharacteristicUuid)
                    )

                    hasCharacteristic(
                        cadenceSpeedServiceUuid,
                        cscMeasurementCharacteristicUuid
                    ) -> enableNotifications(
                        gatt,
                        gatt.getService(
                            cadenceSpeedServiceUuid
                        )
                            .getCharacteristic(cscMeasurementCharacteristicUuid)
                    )

                    hasCharacteristic(
                        getGattUuid(fitnessMachineServiceId),
                        getGattUuid(indoorBikeDataCharacteristicId)
                    ) ->
                        enableNotifications(
                            gatt,
                            gatt.getService(
                                getGattUuid(fitnessMachineServiceId)
                            )
                                .getCharacteristic(getGattUuid(indoorBikeDataCharacteristicId))
                        )

                    hasCharacteristic(
                        variaRadarServiceUuid,
                        variaRadarCharacteristicUuid
                    ) ->
                        enableNotifications(
                            gatt,
                            gatt.getService(variaRadarServiceUuid)
                                .getCharacteristic(variaRadarCharacteristicUuid)
                        )

                    else
                    -> Log.d(logTag, "No supported characteristics")
                }
            }
        }

        // Result of a characteristic read operation
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            Log.v(logTag, "DEPRECATED -- onCharacteristicRead")
            when (status) {
                BluetoothGatt.GATT_SUCCESS -> {
                    broadcastUpdate(gatt, characteristic, characteristic.value)
                }
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            byteArray: ByteArray,
            status: Int,
        ) {
            Log.v(logTag, "onCharacteristicRead")
            when (status) {
                BluetoothGatt.GATT_SUCCESS -> {
                    broadcastUpdate(gatt, characteristic, byteArray)
                }
            }
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            Log.v(logTag, "DEPRECATED -- onCharacteristicChanged")
            broadcastUpdate(gatt, characteristic, characteristic.value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            byteArray: ByteArray
        ) {
            Log.v(logTag, "onCharacteristicChanged")
            broadcastUpdate(gatt, characteristic, byteArray)
        }
    }

    // Device scan callback.
    private fun scanForDevice(mac: String): ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (result.device.address != mac) return
            val callback = this
            bluetoothOperations.submit {
                try {
                    if (connectionsEnabled && scanCallbacks[mac] === callback &&
                        result.device.address == mac
                    ) {
                        if (gatts[mac] == null) openGatt(result.device)
                        bluetoothManager.adapter?.bluetoothLeScanner?.stopScan(callback)
                        scanCallbacks.remove(mac)
                    }
                } catch (e: SecurityException) {
                    Log.w(logTag, "Bluetooth permissions have not been granted.", e)
                }
            }
        }
    }

    private fun broadcastUpdate(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        characteristicValue: ByteArray
    ) {
        val eventTime = SystemUtils.currentTimeMillis()
        Log.d(logTag, "broadcast update for ${characteristic.uuid} on ${gatt.device.address}")
        when (characteristic.uuid) {
            hrmCharacteristicUuid -> {
                if (addresses.hrm == null) {
                    addresses.hrm = gatt.device.address
                    readBatteryLevel(gatt)
                }
                val flag = characteristic.properties
                Log.d("DEBUG", Integer.toBinaryString(characteristic.properties))
                val format = when (flag and 0b01) {
                    0b01 -> {
                        Log.d(logTag, "Heart rate format UINT16.")
                        BluetoothGattCharacteristic.FORMAT_UINT16
                    }

                    else -> {
                        Log.d(logTag, "Heart rate format UINT8.")
                        BluetoothGattCharacteristic.FORMAT_UINT8
                    }
                }
                if (flag and 0b1000 == 0b1000) {
                    Log.d("DEBUG", "Supports RR interval")
                }
                Log.d("DEBUG", characteristicValue.toString())
                val heartRate = characteristicValue.getIntValue(format, 1) ?: 0
                Log.d(logTag, String.format("Received heart rate: %d", heartRate))
                HrmData(
                    batteryLevel = hrmSensor.batteryLevel,
                    bpm = heartRate.toShort(),
                    timestamp = eventTime
                ).let {
                    hrmSensor = it
                    EventBus.getDefault().post(it)
                }
            }

            batteryLevelCharUuid -> {
                val batteryLevel = characteristicValue[0]
                Log.d(logTag, "Battery level: $batteryLevel")
                when (gatt.device.address) {
                    addresses.hrm -> {
                        hrmSensor.copy(batteryLevel = batteryLevel).let {
                            hrmSensor = it
                            EventBus.getDefault().post(it)
                        }
                    }

                    addresses.speed -> {
                        speedSensor.copy(batteryLevel = batteryLevel).let {
                            speedSensor = it
                            EventBus.getDefault().post(it)
                        }
                    }

                    addresses.cadence -> {
                        cadenceSensor.copy(batteryLevel = batteryLevel).let {
                            cadenceSensor = it
                            EventBus.getDefault().post(it)
                        }
                    }

                    else -> Log.d(
                        logTag,
                        "No sensor associated with device ${gatt.device.address} with battery level $batteryLevel"
                    )
                }
            }

            cscMeasurementCharacteristicUuid -> {
                val timeout = 2000
                val speedId = 0x01
                val cadenceId = 0x02
                val sensorType =
                    characteristicValue.getIntValue(
                        BluetoothGattCharacteristic.FORMAT_UINT8,
                        0
                    ) ?: 0
                when {
                    (sensorType and speedId > 0) -> {
                        if (addresses.speed == null) {
                            addresses.speed = gatt.device.address
                            readBatteryLevel(gatt)
                        }
                        //NOTE: I'm surprised this is allowed since a UINT32 should not be written to an INT32
                        //however in all practicality the value required to induce this bug will never be reached.
                        //Additionally the spec states that this value does not rollover.
                        val revolutionCount =
                            characteristicValue.getIntValue(
                                BluetoothGattCharacteristic.FORMAT_SINT32,
                                1
                            ) ?: 0
                        val lastEvent =
                            characteristicValue.getIntValue(
                                BluetoothGattCharacteristic.FORMAT_UINT16,
                                5
                            ) ?: 0
                        if (revolutionCount != speedSensor.revolutionCount ||
                            eventTime - (speedSensor.timestamp
                                ?: 0) > timeout
                        ) {
                            val rpm = getRpm(
                                revolutionCount,
                                (speedSensor.revolutionCount ?: revolutionCount),
                                lastEvent,
                                (speedSensor.lastEvent ?: lastEvent)
                            )
                            Log.d(
                                logTag,
                                "Speed sensor: $revolutionCount :: $lastEvent :: $rpm"
                            )
                            if (connectedBike == null && rpm > 0) {
                                connectBike(gatt)
                            }
                            SpeedData(
                                speedSensor.batteryLevel,
                                revolutionCount,
                                lastEvent, rpm, eventTime
                            ).let {
                                speedSensor = it
                                EventBus.getDefault().post(it)
                            }
                        }
                    }

                    (sensorType and cadenceId > 0) -> {
                        if (addresses.cadence == null) {
                            addresses.cadence = gatt.device.address
                            readBatteryLevel(gatt)
                        }
                        val revolutionCount =
                            characteristicValue.getIntValue(
                                BluetoothGattCharacteristic.FORMAT_UINT16,
                                1
                            ) ?: 0
                        val lastEvent =
                            characteristicValue.getIntValue(
                                BluetoothGattCharacteristic.FORMAT_UINT16,
                                3
                            ) ?: 0
                        Log.d(
                            logTag,
                            "Cadence sensor changed: $revolutionCount :: $lastEvent"
                        )
                        if (revolutionCount != cadenceSensor.revolutionCount ||
                            eventTime - (cadenceSensor.timestamp
                                ?: 0) > timeout
                        ) {
                            val rpm = getRpm(
                                revolutionCount,
                                (cadenceSensor.revolutionCount ?: revolutionCount),
                                lastEvent,
                                (cadenceSensor.lastEvent ?: lastEvent)
                            )
                            Log.d(
                                logTag,
                                "Cadence sensor update: $revolutionCount :: $lastEvent :: $rpm"
                            )
                            if (connectedBike == null && rpm > 0) {
                                connectBike(gatt)
                            }
                            CadenceData(
                                cadenceSensor.batteryLevel,
                                revolutionCount,
                                lastEvent, rpm, eventTime
                            ).let {
                                cadenceSensor = it
                                EventBus.getDefault().post(it)
                            }
                        }
                    }

                    else -> {
                        Log.d(logTag, "Unknown CSC sensor type")
                        val data: ByteArray = characteristicValue
                        if (data.isNotEmpty()) {
                            val hexString: String = data.joinToString(separator = " ") {
                                String.format("%02X", it)
                            }
                            Log.d(
                                logTag,
                                String.format("Received ${characteristic.uuid}: $hexString")
                            )
                        }
                    }
                }
            }

            variaRadarCharacteristicUuid -> {
                if (addresses.radar == null) {
                    addresses.radar = gatt.device.address
                }
                val hexString = characteristicValue.joinToString(" ") { "%02X".format(it) }
                Log.v(logTag, "Varia radar raw: $hexString")
                parseVariaRadarData(characteristicValue, eventTime).let {
                    EventBus.getDefault().post(it)
                }
            }

            getGattUuid(indoorBikeDataCharacteristicId) -> {
                val data: ByteArray = characteristicValue
                if (data.isNotEmpty()) {
                    val hexString: String = data.joinToString(separator = " ") {
                        String.format("%02X", it)
                    }
                    Log.d(
                        logTag,
                        String.format("Indoor bike data: ${characteristic.uuid}: $hexString")
                    )
                }
                getFitnessMachineFeatures(gatt)
            }

            getGattUuid(fitnessMachineFeatureCharacteristicId) -> {
                val data: ByteArray = characteristicValue
                if (data.isNotEmpty()) {
                    val supportedFeatures =
                        characteristicValue.getIntValue(
                            BluetoothGattCharacteristic.FORMAT_UINT32,
                            0
                        ) ?: 0
                    val targetFeatures =
                        characteristicValue.getIntValue(
                            BluetoothGattCharacteristic.FORMAT_UINT32,
                            4
                        ) ?: 0
                    val hexString = "${Integer.toBinaryString(supportedFeatures)} ${
                        Integer.toBinaryString(targetFeatures)
                    }"
                    Log.d(
                        logTag,
                        String.format("Supported fitness features: ${characteristic.uuid}: $hexString")
                    )
                }
                if (data.isNotEmpty()) {
                    val hexString: String = data.joinToString(separator = " ") {
                        String.format("%02X", it)
                    }
                    Log.d(logTag, String.format("Received ${characteristic.uuid}: $hexString"))
                }
            }

            else -> {
                // For all other profiles, writes the data formatted in HEX.
                val data: ByteArray = characteristicValue
                if (data.isNotEmpty()) {
                    val hexString: String = data.joinToString(separator = " ") {
                        String.format("%02X", it)
                    }
                    Log.d(logTag, String.format("Received ${characteristic.uuid}: $hexString"))
                }
            }
        }
    }

    private fun connectBike(gatt: BluetoothGatt) {
        lifecycle.coroutineScope.launch {
            externalSensorRepository.get(gatt.device.address)?.bikeId?.let { bikeId ->
                bikeRepository.get(bikeId)?.let { bike ->
                    connectedBike = bike
                    EventBus.getDefault()
                        .post(ConnectedBikeEvent(bike = bike))
                }
            }
        }
    }

    companion object {
        private const val logTag = "BleServiceCompanion"
        fun isBluetoothSupported(context: Context): Boolean {
            return (context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
        }

        fun isBluetoothEnabled(context: Context): Boolean {
            Log.d(logTag, "isBluetoothEnabled")
            return (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled.also {
                Log.d(
                    logTag,
                    "bluetoothEnabled=${it}"
                )
            } ?: false.also {
                Log.d(logTag, "Bluetooth not supported")
            }
        }

        fun enableBluetooth(context: Context) {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).let { bluetoothManager ->
                bluetoothManager.adapter?.let { bluetoothAdapter ->
                    if (!bluetoothAdapter.isEnabled) {
                        Log.d(logTag, "Requesting to enable Bluetooth")
                        EventBus.getDefault()
                            .post(BluetoothActionEvent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    }
                } ?: Log.d(logTag, "Cannot enable bluetooth, not supported")
            }
        }
    }

    fun initialize() {
        bluetoothOperations.submit {
            Log.d(logTag, "initializing bluetooth service")
            if (!isBluetoothSupported(context)) {
                Log.d(logTag, "BLE not supported on this device")
                return@submit
            }
            val adapter = bluetoothManager.adapter ?: return@submit
            if (!adapter.isEnabled) {
                withContext(Dispatchers.Main) {
                    EventBus.getDefault()
                        .post(BluetoothActionEvent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }
                return@submit
            }
            connectionsEnabled = true
            externalSensorRepository.all().takeIf { it.isNotEmpty() }?.let { myMacs ->
                bluetoothManager.adapter?.let { bluetoothAdapter ->
                    FirebaseAnalytics.getInstance(context).logEvent("BleConnect") {}
                    myMacs.forEach { sensor ->
                        try {
                            connectToSensor(bluetoothAdapter, sensor.address)
                        } catch (e: IllegalArgumentException) {
                            Log.e(logTag, "Invalid sensor address", e)
                            FirebaseCrashlytics.getInstance().recordException(e)
                            externalSensorRepository.removeSensor(sensor)
                        }
                    }
                } ?: Log.d(logTag, "Cannot connect to sensors. Bluetooth not supported.")
            }
        }
    }

    private fun connectToSensor(
        bluetoothAdapter: BluetoothAdapter,
        sensorAddress: String
    ) {
        try {
            if (!connectionsEnabled || scanCallbacks.containsKey(sensorAddress)) return
            gatts[sensorAddress]?.let { existing ->
                reconnect(existing)
                return
            }
            if (!reconnectLimiter.allow(sensorAddress, SystemClock.elapsedRealtime())) return
            val device = bluetoothAdapter.getRemoteDevice(sensorAddress)
            if (device.type == BluetoothDevice.DEVICE_TYPE_UNKNOWN) {
                Log.d(
                    logTag,
                    "Scanning for uncached device: ${device.address}"
                )
                bluetoothAdapter.bluetoothLeScanner?.let { bluetoothLeScanner ->
                    val callback = scanForDevice(device.address)
                    scanCallbacks[device.address] = callback
                    bluetoothLeScanner.startScan(callback)
                } ?: Log.w(logTag, "BLE scanner not available")
            } else {
                Log.i(
                    logTag,
                    "Connecting to sensor ${device.address}"
                )
                //TODO: Store BLE service for each device and use corresponding callback
                openGatt(device)
            }
        } catch (e: SecurityException) {
            Log.w(logTag, "BLE permissions have not been granted", e)
        }
    }

    fun stopAllScans() {
        bluetoothOperations.submit { stopAllScansInternal() }
    }

    private fun stopAllScansInternal() {
        try {
            Log.d(logTag, "Stop all scans")
            val callbacks = scanCallbacks.values.toList()
            scanCallbacks.clear()
            callbacks.forEach {
                Log.d(logTag, "Stopping device scan")
                bluetoothManager.adapter?.bluetoothLeScanner?.stopScan(it)
            }
        } catch (e: SecurityException) {
            Log.w(logTag, "Bluetooth permissions have not been granted", e)
        }
    }

    fun disconnect() {
        bluetoothOperations.submit {
            Log.d(logTag, "disconnect")
            connectionsEnabled = false
            reconnectJobs.values.forEach { it.cancel() }
            reconnectJobs.clear()
            stopAllScansInternal()
            val oldGatts = gatts.values.toList()
            gatts.clear()
            connectionStates.clear()
            reconnectLimiter.clear()
            oldGatts.forEach { gatt ->
                Log.d(logTag, "Disconnecting ${gatt.device?.address}")
                try {
                    gatt.close()
                } catch (e: SecurityException) {
                    Log.w(logTag, "Bluetooth permissions have not been granted.", e)
                }
            }

            addresses.hrm = null
            addresses.cadence = null
            addresses.speed = null
            addresses.radar = null

            hrmSensor = HrmData(null, null)
            cadenceSensor = CadenceData(null, null, null, null)
            speedSensor = SpeedData(null, null, null, null)
        }
    }

    private fun openGatt(device: BluetoothDevice) {
        val address = device.address
        device.connectGatt(context, true, genericGattCallback, BluetoothDevice.TRANSPORT_LE)
            ?.let { gatt ->
                gatts[address] = gatt
                connectionStates[address] = BluetoothProfile.STATE_CONNECTING
            }
    }

    private fun reconnect(gatt: BluetoothGatt) {
        val address = gatt.device.address
        if (!connectionsEnabled || gatts[address] !== gatt ||
            connectionStates[address] == BluetoothProfile.STATE_CONNECTED ||
            connectionStates[address] == BluetoothProfile.STATE_CONNECTING
        ) return
        if (!reconnectLimiter.allow(address, SystemClock.elapsedRealtime())) {
            scheduleReconnect(gatt)
            return
        }
        try {
            connectionStates[address] = BluetoothProfile.STATE_CONNECTING
            if (!gatt.connect()) {
                connectionStates[address] = BluetoothProfile.STATE_DISCONNECTED
                scheduleReconnect(gatt)
            }
        } catch (e: Exception) {
            connectionStates[address] = BluetoothProfile.STATE_DISCONNECTED
            Log.w(logTag, "Could not reconnect sensor $address", e)
            if (e !is SecurityException) scheduleReconnect(gatt)
        }
    }

    private fun scheduleReconnect(gatt: BluetoothGatt) {
        val address = gatt.device.address
        if (reconnectJobs[address]?.isActive == true) return
        reconnectJobs[address] = lifecycle.coroutineScope.launch(Dispatchers.IO) {
            delay(30_000L)
            bluetoothOperations.submit {
                if (gatts[address] !== gatt) return@submit
                reconnectJobs.remove(address)
                reconnect(gatt)
            }
        }
    }

    fun restore() {
        bluetoothOperations.submit {
            Log.d(logTag, "called restore")
            gatts.values.toList().forEach { reconnect(it) }
        }
    }
}
