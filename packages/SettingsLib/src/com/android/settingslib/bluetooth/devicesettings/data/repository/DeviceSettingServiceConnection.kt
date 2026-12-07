/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settingslib.bluetooth.devicesettings.data.repository

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IInterface
import android.os.RemoteException
import android.text.TextUtils
import android.util.Log
import com.android.settingslib.bluetooth.BluetoothUtils
import com.android.settingslib.bluetooth.CachedBluetoothDevice
import com.android.settingslib.bluetooth.devicesettings.DeviceInfo
import com.android.settingslib.bluetooth.devicesettings.DeviceSetting
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingConfigOptions
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingId
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingPreferenceState
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingState
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsConfig
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsConfigServiceStatus
import com.android.settingslib.bluetooth.devicesettings.IDeviceSettingsConfigProviderService
import com.android.settingslib.bluetooth.devicesettings.IDeviceSettingsListener
import com.android.settingslib.bluetooth.devicesettings.IDeviceSettingsProviderService
import com.android.settingslib.bluetooth.devicesettings.IGetDeviceSettingsConfigCallback
import com.android.settingslib.bluetooth.devicesettings.data.model.ServiceConnectionStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSettingServiceConnection(
    private val cachedDevice: CachedBluetoothDevice,
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val backgroundCoroutineContext: CoroutineContext,
    private val configEndpoint: EndPoint,
) {
    data class EndPoint(
        private val packageName: String?,
        private val className: String?,
        private val intentAction: String?,
        private val isOptional: Boolean,
    ) {
        fun toIntent(): Intent? {
            if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(intentAction)) {
                return null
            }
            return Intent().apply {
                if (className.isNullOrBlank()) {
                    setPackage(packageName)
                } else {
                    setClassName(packageName!!, className)
                }
                setAction(intentAction)
            }
        }

        fun isOptional(): Boolean {
            return isOptional
        }
    }

    internal data class ConfigEndpoint(val original: EndPoint, val allowsTws: Boolean)

    private data class TwsConfig(
        val supplement: TwsSupplement,
        val service: IDeviceSettingsProviderService,
    )

    private var isServiceEnabled =
        coroutineScope.async(backgroundCoroutineContext, start = CoroutineStart.LAZY) {
            val states =
                getSettingsProviderServices(includeOptional = false)?.values ?: return@async false
            if (states.isEmpty()) {
                return@async true
            }
            combine(states) { it.toList() }
                .mapNotNull { allStatus ->
                    if (allStatus.any { it is ServiceConnectionStatus.Failed }) {
                        false
                    } else if (allStatus.all { it is ServiceConnectionStatus.Connected }) {
                        allStatus
                            .filterIsInstance<
                                ServiceConnectionStatus.Connected<IDeviceSettingsProviderService>
                            >()
                            .all { it.service.serviceStatus?.enabled == true }
                    } else {
                        null
                    }
                }
                .retryWhen { cause, attempt -> cause is DeadObjectException || attempt < 2 }
                .catch { e ->
                    if (e is DeadObjectException) {
                        Log.e(TAG, "DeadObjectException happens when try to get service status.", e)
                    } else {
                        Log.w(TAG, "Fail to get service status", e)
                    }
                    emit(false)
                }
                .firstOrNull() ?: false
        }

    private var config =
        coroutineScope.async(backgroundCoroutineContext, start = CoroutineStart.LAZY) {
            queryConfig(configEndpoint)
        }

    private suspend fun queryConfig(endpoint: EndPoint): DeviceSettingsConfig? {
        val intent = endpoint.toIntent() ?: return null
        return getService(intent, IDeviceSettingsConfigProviderService.Stub::asInterface)
            .flatMapConcat {
                when (it) {
                    is ServiceConnectionStatus.Connected ->
                        flowOf(getDeviceSettingsConfigFromService(
                            deviceInfo { setBluetoothAddress(cachedDevice.address) },
                            it.service,
                            DeviceSettingConfigOptions.Builder().setOptionalItemSupported(true).build(),
                        ))
                    is ServiceConnectionStatus.Connecting -> flowOf()
                    is ServiceConnectionStatus.Failed -> flowOf(null)
                }
            }
            .first()
            .also { config ->
                Log.i(TAG, "Device setting config from $intent for $cachedDevice: ${
                    config?.run {
                        (mainContentItems + moreSettingsItems + listOfNotNull(moreSettingsHelpItem))
                            .map { it.settingId }
                    }
                }")
            }
    }

    private val twsConfig = flow {
        val original = readConfig()
        if (original == null || !original.isGenericFastPairConfig()) {
            emit(null)
        } else {
            emitAll(observeTwsPackage().flatMapLatest { observeTwsConfig(original) })
        }
    }.flowOn(backgroundCoroutineContext)
        .shareIn(
            coroutineScope,
            SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            replay = 1,
        )

    private fun observeTwsPackage(): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        context.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
                addDataSchemeSpecificPart(TWS_PACKAGE, android.os.PatternMatcher.PATTERN_LITERAL)
            },
            Context.RECEIVER_EXPORTED,
        )
        trySend(Unit)
        awaitClose { context.unregisterReceiver(receiver) }
    }

    private fun observeTwsConfig(original: DeviceSettingsConfig): Flow<TwsConfig?> =
        channelFlow {
            val platformSigned = context.packageManager.checkSignatures("android", TWS_PACKAGE) ==
                PackageManager.SIGNATURE_MATCH
            val supplement = if (platformSigned) {
                withTimeoutOrNull(TWS_TIMEOUT_MILLIS) { queryConfig(TWS_CONFIG_ENDPOINT) }
                    ?.let { original.withTwsControls(it) }
            } else {
                null
            }
            if (supplement == null) {
                send(null)
                return@channelFlow
            }

            val status = getService(
                checkNotNull(TWS_PROVIDER_ENDPOINT.toIntent()),
                IDeviceSettingsProviderService.Stub::asInterface,
            ).stateIn(this, SharingStarted.Eagerly, ServiceConnectionStatus.Connecting)
            if (withTimeoutOrNull(TWS_TIMEOUT_MILLIS) {
                    status.first { it !is ServiceConnectionStatus.Connecting }
                } == null) {
                send(null)
            }
            status.collect {
                val service = (it as? ServiceConnectionStatus.Connected)?.service
                val enabled = try {
                    service?.serviceStatus?.enabled == true
                } catch (e: RemoteException) {
                    Log.w(TAG, "Cannot read Tws provider status", e)
                    false
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Tws rejected provider status request", e)
                    false
                }
                send(if (service != null && enabled) TwsConfig(supplement, service) else null)
            }
        }

    private val services =
        ConcurrentHashMap<
            EndPoint,
            StateFlow<ServiceConnectionStatus<IDeviceSettingsProviderService>>,
        >()
    private val serviceDeviceSettingsMapping =
        ConcurrentHashMap<IDeviceSettingsProviderService, Flow<List<DeviceSetting>>>()

    private suspend fun getDeviceSettingsConfigFromService(
        deviceInfo: DeviceInfo,
        service: IDeviceSettingsConfigProviderService,
        options: DeviceSettingConfigOptions,
    ): DeviceSettingsConfig? = suspendCancellableCoroutine { continuation ->
        val responded = AtomicBoolean()
        fun respond(config: DeviceSettingsConfig?) {
            if (responded.compareAndSet(false, true)) continuation.resume(config)
        }
        try {
            service.getDeviceSettingsConfigWithOptions(
                deviceInfo,
                object : IGetDeviceSettingsConfigCallback.Stub() {
                    override fun onResult(
                        status: DeviceSettingsConfigServiceStatus,
                        config: DeviceSettingsConfig?,
                    ) {
                        respond(config.takeIf { status.success })
                    }
                },
                options,
            )
        } catch (e: RemoteException) {
            Log.i(TAG, "Fail to get config", e)
            respond(null)
        } catch (e: RuntimeException) {
            // Binder rethrows provider-side runtime exceptions here. Escaping would fail the
            // config Deferred and cancel the caller-supplied scope.
            Log.w(TAG, "Provider rejected config request", e)
            respond(null)
        }
    }

    private suspend fun waitUntilNonOptionalProviderReady() {
        if (!isServiceEnabled.await()) {
            Log.w(TAG, "Service is disabled")
            return
        }
        val services = getSettingsProviderServices(includeOptional = false)?.values
        if (services == null || services.isEmpty()) {
            return
        }
        services
            .map { status ->
                status.filterIsInstance<ServiceConnectionStatus.Connected<IDeviceSettingsProviderService>>()
                    .flatMapLatest { getDeviceSettingsFromService(it.service) }
            }
            .let { items -> combine(items) { it.toList().flatten() } }
            .first()
    }

    private val settingIdToItemMapping =
        flow {
                if (!isServiceEnabled.await()) {
                    Log.w(TAG, "Service is disabled")
                    emit(emptyMap())
                    return@flow
                }
                val services = getSettingsProviderServices(includeOptional = true)?.values
                if (services == null || services.isEmpty()) {
                    emit(mapOf())
                    return@flow
                }
                services
                    .map { getSettingsFromStatus(it).onStart { emit(emptyList()) } }
                    .let { items -> combine(items) { it.toList().flatten() } }
                    .map { items -> items.associateBy { it.settingId } }
                    .let { emitAll(it) }
            }
            .shareIn(
                scope = coroutineScope,
                started = SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
                replay = 1,
            )

    /** Gets [DeviceSettingsConfig] for the device, return null when failed. */
    suspend fun getDeviceSettingsConfig(): DeviceSettingsConfig? {
        if (!isServiceEnabled.await()) {
            Log.w(TAG, "Service is disabled")
            return null
        }
        // Wait until all settings providers are ready.
        waitUntilNonOptionalProviderReady()
        return readConfig()
    }

    internal fun observeConfigWithTws(): Flow<DeviceSettingsConfig?> =
        twsConfig.map { it?.supplement?.config ?: getDeviceSettingsConfig() }
            .distinctUntilChanged()

    internal fun getDeviceSettingWithTws(settingId: Int): Flow<DeviceSetting?> =
        twsConfig.flatMapLatest { helper ->
            if (helper != null && settingId in helper.supplement.settingIds) {
                getDeviceSettingsFromService(helper.service).map { settings ->
                    settings.firstOrNull { it.settingId == settingId }
                }.onStart { emit(null) }
            } else {
                getDeviceSetting(settingId)
            }
        }

    internal suspend fun updateDeviceSettingsWithTws(
        settingId: Int,
        state: DeviceSettingPreferenceState,
    ) {
        if (getConfigEndpoint(cachedDevice)?.allowsTws != true) return
        val helper = twsConfig.first()
        if (helper != null && settingId in helper.supplement.settingIds) {
            try {
                helper.service.updateDeviceSettings(
                    deviceInfo { setBluetoothAddress(cachedDevice.address) },
                    DeviceSettingState.Builder().setSettingId(settingId).setPreferenceState(state).build(),
                )
            } catch (e: RemoteException) {
                Log.w(TAG, "Cannot update Tws device setting", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Tws rejected device setting update", e)
            }
        } else {
            updateDeviceSettings(settingId, state)
        }
    }

    /** Gets the device settings with the ID for the device. */
    fun getDeviceSetting(@DeviceSettingId deviceSettingId: Int): Flow<DeviceSetting?> =
        settingIdToItemMapping.map { it[deviceSettingId] }

    /** Updates the device setting state for the device. */
    suspend fun updateDeviceSettings(
        @DeviceSettingId deviceSettingId: Int,
        deviceSettingPreferenceState: DeviceSettingPreferenceState,
    ) {
        if (!isServiceEnabled.await()) {
            Log.w(TAG, "Service is disabled")
            return
        }
        readConfig()?.let { config ->
            (config.mainContentItems + config.moreSettingsItems)
                .find { it.settingId == deviceSettingId }
                ?.let {
                    getSettingsProviderServices(includeOptional = true)
                        ?.get(
                            EndPoint(it.packageName, it.className, it.intentAction, it.isOptional)
                        )
                        ?.filterIsInstance<
                            ServiceConnectionStatus.Connected<IDeviceSettingsProviderService>
                        >()
                        ?.first()
                }
                ?.service
                ?.updateDeviceSettings(
                    deviceInfo { setBluetoothAddress(cachedDevice.address) },
                    DeviceSettingState.Builder()
                        .setSettingId(deviceSettingId)
                        .setPreferenceState(deviceSettingPreferenceState)
                        .build(),
                )
        }
    }

    private suspend fun readConfig(): DeviceSettingsConfig? = config.await()

    private var settingsProviderServices =
        coroutineScope.async(backgroundCoroutineContext, start = CoroutineStart.LAZY) {
            distinctEndPoints()
                ?.mapNotNull { endpoint ->
                    endpoint.toIntent()?.let { intent ->
                        Pair(
                            endpoint,
                            services.computeIfAbsent(endpoint) {
                                getService(intent, IDeviceSettingsProviderService.Stub::asInterface)
                                    .stateIn(
                                        coroutineScope.plus(backgroundCoroutineContext),
                                        SharingStarted.WhileSubscribed(
                                            stopTimeoutMillis = SERVICE_CONNECTION_STOP_MILLIS
                                        ),
                                        ServiceConnectionStatus.Connecting,
                                    )
                            },
                        )
                    }
                }
                ?.toMap()
        }

    private suspend fun getSettingsProviderServices(
        includeOptional: Boolean
    ): Map<EndPoint, StateFlow<ServiceConnectionStatus<IDeviceSettingsProviderService>>>? =
        settingsProviderServices.await()?.filter { includeOptional || !it.key.isOptional() }

    private suspend fun distinctEndPoints(): List<EndPoint>? {
        val endPoints =
            readConfig()?.let { config ->
                (config.mainContentItems + config.moreSettingsItems).map {
                    EndPoint(
                        packageName = it.packageName,
                        className = it.className,
                        intentAction = it.intentAction,
                        isOptional = it.isOptional,
                    )
                }
            }
        if (endPoints == null) {
            return null
        }
        // If an item is non-optional, then its service should be non-optional even if other items
        // of the same service may be optional.
        val nonOptionalEndPointIntents =
            endPoints.stream().filter { !it.isOptional() }.map { it.toIntent() }.toList().toSet()
        return endPoints
            .filter { !it.isOptional() || !nonOptionalEndPointIntents.contains(it.toIntent()) }
            .distinct()
    }

    private fun getSettingsFromStatus(
        statusFlow: Flow<ServiceConnectionStatus<IDeviceSettingsProviderService>>
    ): Flow<List<DeviceSetting>> =
        statusFlow.flatMapLatest { status ->
            when (status) {
                is ServiceConnectionStatus.Connected -> getDeviceSettingsFromService(status.service)
                else -> flowOf(emptyList())
            }
        }

    private fun getDeviceSettingsFromService(
        service: IDeviceSettingsProviderService
    ): Flow<List<DeviceSetting>> {
        return serviceDeviceSettingsMapping.computeIfAbsent(service) {
            callbackFlow {
                    val listener =
                        object : IDeviceSettingsListener.Stub() {
                            override fun onDeviceSettingsChanged(settings: List<DeviceSetting>) {
                                Log.i(TAG, "Receive setting ids ${settings.map { it.settingId }}")
                                launch { send(settings) }
                            }
                        }
                    val deviceInfo = deviceInfo {
                        setBluetoothAddress(cachedDevice.address)
                        setExtras(
                            Bundle().apply {
                                putLong(
                                    BluetoothUtils.CONNECTION_FAILURE_TIME_KEY,
                                    cachedDevice.connectionFailureTimeMillis,
                                )
                            }
                        )
                    }
                    service.registerDeviceSettingsListener(deviceInfo, listener)
                    awaitClose { service.unregisterDeviceSettingsListener(deviceInfo, listener) }
                }
                .catch { e ->
                    if (e is DeadObjectException) {
                        Log.e(TAG, "DeadObjectException happens when registering listener.", e)
                    } else {
                        Log.w(TAG, "Fail to register device settings listener", e)
                    }
                    emit(listOf())
                }
                .shareIn(
                    coroutineScope,
                    SharingStarted.WhileSubscribed(
                        stopTimeoutMillis = SERVICE_CONNECTION_STOP_MILLIS,
                        replayExpirationMillis = 0,
                    ),
                    replay = 1,
                )
        }
    }

    private fun <T : IInterface> getService(
        intent: Intent,
        transform: ((IBinder) -> T),
    ): Flow<ServiceConnectionStatus<T>> {
        return callbackFlow {
                val serviceConnection =
                    object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, service: IBinder) {
                            Log.i(TAG, "Service connected for $intent")
                            trySend(ServiceConnectionStatus.Connected(transform(service)))
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            Log.i(TAG, "Service disconnected for $intent")
                            trySend(ServiceConnectionStatus.Connecting)
                        }

                        override fun onBindingDied(name: ComponentName) {
                            trySend(ServiceConnectionStatus.Failed)
                        }

                        override fun onNullBinding(name: ComponentName) {
                            trySend(ServiceConnectionStatus.Failed)
                        }
                    }
                Log.i(TAG, "Try to bind service for $intent")
                try {
                    if (!context.bindService(
                            intent, Context.BIND_AUTO_CREATE, { launch { it.run() } }, serviceConnection,
                        )) {
                        Log.w(TAG, "Fail to bind service $intent")
                        trySend(ServiceConnectionStatus.Failed)
                    }
                } catch (e: SecurityException) {
                    Log.w(TAG, "Cannot bind service $intent", e)
                    trySend(ServiceConnectionStatus.Failed)
                }
                awaitClose {
                    try {
                        context.unbindService(serviceConnection)
                    } catch (e: IllegalArgumentException) {
                        // A rejected binding may never have been registered with this context.
                    }
                }
            }
            .flowOn(backgroundCoroutineContext)
    }

    private inline fun deviceInfo(block: DeviceInfo.Builder.() -> Unit): DeviceInfo =
        DeviceInfo.Builder().apply { block() }.build()

    companion object {
        const val TAG = "DeviceSettingSrvConn"
        const val METADATA_FAST_PAIR_CUSTOMIZED_FIELDS: Int = 25
        const val CONFIG_SERVICE_PACKAGE_NAME = "DEVICE_SETTINGS_CONFIG_PACKAGE_NAME"
        const val CONFIG_SERVICE_CLASS_NAME = "DEVICE_SETTINGS_CONFIG_CLASS"
        const val CONFIG_SERVICE_INTENT_ACTION = "DEVICE_SETTINGS_CONFIG_ACTION"
        const val SERVICE_CONNECTION_STOP_MILLIS = 1000L

        private val GMS_CONFIG_ENDPOINT = EndPoint(
            "com.google.android.gms",
            "com.google.android.gms.chimera.GmsBoundBrokerService",
            "com.google.android.gms.fastpair.ACTION_BIND_DEVICE_SETTINGS_CONFIG_PROVIDER",
            false,
        )
        private val LEGACY_BTHELPER_CONFIG_ENDPOINT = EndPoint(
            "com.android.bluetooth.bthelper",
            "com.android.bluetooth.bthelper.BtHelperDeviceSettingsConfigService",
            "com.android.bluetooth.bthelper.action.DEVICE_SETTINGS_CONFIG",
            false,
        )
        private val packageTag = ConfigTag(CONFIG_SERVICE_PACKAGE_NAME)
        private val classTag = ConfigTag(CONFIG_SERVICE_CLASS_NAME)
        private val actionTag = ConfigTag(CONFIG_SERVICE_INTENT_ACTION)
        // Paired 183 devices retain this marker while the provider moves to uwuTWSSpace.
        private val twsTag = ConfigTag("BTHELPER_DEVICE_SETTINGS")
        private const val TWS_TIMEOUT_MILLIS = 1000L

        private class ConfigTag(name: String) {
            private val start = "<$name>"
            private val end = "</$name>"
            private val pattern = Regex("$start(.*?)$end")

            fun value(metadata: String): String? = pattern.find(metadata)?.groupValues?.get(1)

            fun isUnique(metadata: String): Boolean =
                metadata.indexOf(start) == metadata.lastIndexOf(start) &&
                    metadata.indexOf(end) == metadata.lastIndexOf(end)
        }

        internal fun getConfigEndpoint(cachedDevice: CachedBluetoothDevice): ConfigEndpoint? {
            val device = cachedDevice.device
            val metadata = BluetoothUtils.getStringMetaData(device, METADATA_FAST_PAIR_CUSTOMIZED_FIELDS)
                ?: return null
            val packageName = packageTag.value(metadata) ?: return null
            val className = classTag.value(metadata) ?: return null
            val action = actionTag.value(metadata) ?: return null
            val advertisedEndpoint = EndPoint(packageName, className, action, false)
            val endpoint = if (advertisedEndpoint == LEGACY_BTHELPER_CONFIG_ENDPOINT &&
                packageTag.isUnique(metadata) && classTag.isUnique(metadata) &&
                actionTag.isUnique(metadata)
            ) TWS_CONFIG_ENDPOINT else advertisedEndpoint
            val allowsTws = endpoint == GMS_CONFIG_ENDPOINT && twsTag.value(metadata) == "1" &&
                twsTag.isUnique(metadata) && packageTag.isUnique(metadata) &&
                classTag.isUnique(metadata) && actionTag.isUnique(metadata) &&
                device.bondState == BluetoothDevice.BOND_BONDED && cachedDevice.isConnected
            return ConfigEndpoint(endpoint, allowsTws)
        }

        internal fun observeConfigEndpoint(
            context: Context,
            cachedDevice: CachedBluetoothDevice,
            backgroundCoroutineContext: CoroutineContext,
        ): Flow<ConfigEndpoint?> =
            callbackFlow<Unit> {
                val device = cachedDevice.device
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                val listener = BluetoothAdapter.OnMetadataChangedListener { changed, key, _ ->
                    if (changed == device && key == METADATA_FAST_PAIR_CUSTOMIZED_FIELDS) {
                        trySend(Unit)
                    }
                }
                val listening = adapter?.addOnMetadataChangedListener(
                    device, context.mainExecutor, listener,
                ) == true
                val deviceCallback = CachedBluetoothDevice.Callback { trySend(Unit) }
                cachedDevice.registerCallback(context.mainExecutor, deviceCallback)
                // Subscribe before reading so metadata published during setup isn't missed.
                trySend(Unit)
                awaitClose {
                    if (listening) adapter?.removeOnMetadataChangedListener(device, listener)
                    cachedDevice.unregisterCallback(deviceCallback)
                }
            }
                .map { getConfigEndpoint(cachedDevice) }
                .distinctUntilChanged()
                .flowOn(backgroundCoroutineContext)
    }
}
