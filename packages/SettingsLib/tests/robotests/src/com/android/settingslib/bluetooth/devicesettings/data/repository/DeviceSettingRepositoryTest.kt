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
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import com.android.settingslib.bluetooth.CachedBluetoothDevice
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreference
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreferenceState
import com.android.settingslib.bluetooth.devicesettings.BannerPreference
import com.android.settingslib.bluetooth.devicesettings.ButtonInfo
import com.android.settingslib.bluetooth.devicesettings.DeviceInfo
import com.android.settingslib.bluetooth.devicesettings.DeviceSetting
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingContract.PREFERENCE_UPDATE_TOKEN
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingGroup
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingHelpPreference
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingId
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingItem
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingState
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsConfig
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsConfigServiceStatus
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsProviderServiceStatus
import com.android.settingslib.bluetooth.devicesettings.IDeviceSettingsConfigProviderService
import com.android.settingslib.bluetooth.devicesettings.IDeviceSettingsListener
import com.android.settingslib.bluetooth.devicesettings.IDeviceSettingsProviderService
import com.android.settingslib.bluetooth.devicesettings.IGetDeviceSettingsConfigCallback
import com.android.settingslib.bluetooth.devicesettings.MultiTogglePreference
import com.android.settingslib.bluetooth.devicesettings.MultiTogglePreferenceState
import com.android.settingslib.bluetooth.devicesettings.ToggleInfo
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingConfigModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingConfigNodeModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingIcon
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingLayout
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingStateModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.ToggleModel
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mock
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.junit.MockitoJUnit
import org.mockito.junit.MockitoRule
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSettingRepositoryTest {
    @get:Rule val mockitoRule: MockitoRule = MockitoJUnit.rule()

    @Mock private lateinit var cachedDevice: CachedBluetoothDevice
    @Mock private lateinit var bluetoothDevice: BluetoothDevice
    @Mock private lateinit var context: Context
    @Mock private lateinit var configService: IDeviceSettingsConfigProviderService.Stub
    @Mock private lateinit var helperConfigService: IDeviceSettingsConfigProviderService.Stub
    @Mock private lateinit var helperProviderService: IDeviceSettingsProviderService.Stub
    @Mock private lateinit var packageManager: PackageManager
    @Mock private lateinit var settingProviderService1: IDeviceSettingsProviderService.Stub
    @Mock private lateinit var settingProviderService2: IDeviceSettingsProviderService.Stub

    private lateinit var underTest: DeviceSettingRepository
    private val testScope = TestScope()

    @Before
    fun setUp() {
        `when`(cachedDevice.device).thenReturn(bluetoothDevice)
        `when`(cachedDevice.address).thenReturn(BLUETOOTH_ADDRESS)
        `when`(context.mainExecutor).thenReturn(Executor { it.run() })
        `when`(
                bluetoothDevice.getMetadata(
                    DeviceSettingServiceConnection.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS
                )
            )
            .thenReturn(BLUETOOTH_DEVICE_METADATA.toByteArray())

        `when`(configService.queryLocalInterface(anyString())).thenReturn(configService)
        `when`(helperConfigService.queryLocalInterface(anyString())).thenReturn(helperConfigService)
        `when`(helperProviderService.queryLocalInterface(anyString())).thenReturn(helperProviderService)
        `when`(settingProviderService1.queryLocalInterface(anyString()))
            .thenReturn(settingProviderService1)
        `when`(settingProviderService2.queryLocalInterface(anyString()))
            .thenReturn(settingProviderService2)

        `when`(context.bindService(any(), anyInt(), any(), any())).then { input ->
            val intent = input.getArgument<Intent?>(0)
            val connection = input.getArgument<ServiceConnection>(3)

            when (intent?.action) {
                CONFIG_SERVICE_INTENT_ACTION ->
                    connection.onServiceConnected(
                        ComponentName(CONFIG_SERVICE_PACKAGE_NAME, CONFIG_SERVICE_CLASS_NAME),
                        configService,
                    )
                GMS_CONFIG_ACTION -> connection.onServiceConnected(intent.component!!, configService)
                HELPER_CONFIG_ACTION -> {
                    assertThat(intent.component).isEqualTo(
                        ComponentName(HELPER_PACKAGE, "$HELPER_PACKAGE.settings.TwsDeviceSettingsConfigService")
                    )
                    connection.onServiceConnected(intent.component!!, helperConfigService)
                }
                HELPER_PROVIDER_ACTION -> {
                    assertThat(intent.component).isEqualTo(
                        ComponentName(HELPER_PACKAGE, "$HELPER_PACKAGE.settings.TwsDeviceSettingsService")
                    )
                    connection.onServiceConnected(intent.component!!, helperProviderService)
                }
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_1 ->
                    connection.onServiceConnected(
                        ComponentName(
                            SETTING_PROVIDER_SERVICE_PACKAGE_NAME_1,
                            SETTING_PROVIDER_SERVICE_CLASS_NAME_1,
                        ),
                        settingProviderService1,
                    )
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_2 ->
                    connection.onServiceConnected(
                        ComponentName(
                            SETTING_PROVIDER_SERVICE_PACKAGE_NAME_2,
                            SETTING_PROVIDER_SERVICE_CLASS_NAME_2,
                        ),
                        settingProviderService2,
                    )
            }
            true
        }
        underTest =
            DeviceSettingRepositoryImpl(
                context,
                testScope.backgroundScope,
                testScope.testScheduler,
            )
    }

    @Test
    fun getDeviceSettingsConfig_withMetadata_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf())

            val config = underTest.getDeviceSettingsConfig(cachedDevice)

            assertConfig(config!!, DEVICE_SETTING_CONFIG)
            assertThat(config.mainItems.nodes[0])
                .isInstanceOf(DeviceSettingConfigNodeModel.Item.AppProvidedItem::class.java)
            assertThat(config.mainItems.nodes[1])
                .isInstanceOf(
                    DeviceSettingConfigNodeModel.Item.BuiltinItem.CommonBuiltinItem::class.java
                )
            assertThat(config.mainItems.nodes[2])
                .isInstanceOf(
                    DeviceSettingConfigNodeModel.Item.BuiltinItem.BluetoothProfilesItem::class.java
                )
        }
    }

    @Test
    fun getDeviceSettingsConfigWithGroup_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG_WITH_GROUP)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf())

            val config = underTest.getDeviceSettingsConfig(cachedDevice)

            assertConfig(config!!, DEVICE_SETTING_CONFIG)
            assertThat(config.mainItems.nodes).hasSize(2)
            val group1 = config.mainItems.nodes[0] as DeviceSettingConfigNodeModel.Group
            val group2 = config.mainItems.nodes[1] as DeviceSettingConfigNodeModel.Group
            assertThat(group1.children[0])
                .isInstanceOf(DeviceSettingConfigNodeModel.Item.AppProvidedItem::class.java)
            assertThat(group2.children[0])
                .isInstanceOf(
                    DeviceSettingConfigNodeModel.Item.BuiltinItem.CommonBuiltinItem::class.java
                )
            assertThat(group2.children[1])
                .isInstanceOf(
                    DeviceSettingConfigNodeModel.Item.BuiltinItem.BluetoothProfilesItem::class.java
                )
        }
    }

    @Test
    fun getDeviceSettingsConfig_expandable_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG_EXPANDABLE)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf())

            val config = underTest.getDeviceSettingsConfig(cachedDevice)!!

            assertThat(getItems(config.mainItems).map { it.settingId }).isEqualTo(
                IntRange(
                    DeviceSettingId.DEVICE_SETTING_ID_EXPANDABLE_1,
                    DeviceSettingId.DEVICE_SETTING_ID_EXPANDABLE_1 + 14
                ).toList()
            )
        }
    }

    @Test
    fun getDeviceSettingsConfig_noMetadata_returnNull() {
        testScope.runTest {
            `when`(
                    bluetoothDevice.getMetadata(
                        DeviceSettingServiceConnection.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS
                    )
                )
                .thenReturn("".toByteArray())
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf())

            val config = underTest.getDeviceSettingsConfig(cachedDevice)

            assertThat(config).isNull()
        }
    }

    @Test
    fun getDeviceSettingsConfig_providerServiceNotEnabled_returnNull() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, false, listOf())

            val config = underTest.getDeviceSettingsConfig(cachedDevice)

            assertThat(config).isNull()
        }
    }

    @Test
    fun getDeviceSettingsConfig_bindingServiceFail_returnNull() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            doReturn(false).`when`(context).bindService(any(), anyInt(), any(), any())

            val config = underTest.getDeviceSettingsConfig(cachedDevice)

            assertThat(config).isNull()
        }
    }

    @Test
    fun markedGenericConfig_preservesSupportSlotsAndExposesTwsAnc() = testScope.runTest {
        setUpCoexistence()
        val config = underTest.getDeviceSettingsConfig(cachedDevice)!!
        val ids = getItems(config.mainItems).map { it.settingId }
        assertThat(ids.filter { it != DeviceSettingId.DEVICE_SETTING_ID_ANC })
            .containsExactlyElementsIn(GMS_DEFAULT_IDS).inOrder()
        assertThat(ids[ids.indexOf(6) + 1]).isEqualTo(DeviceSettingId.DEVICE_SETTING_ID_ANC)

        var setting: DeviceSettingModel? = null
        underTest.getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_ANC)
            .onEach { setting = it }.launchIn(backgroundScope)
        runCurrent()
        assertDeviceSetting(setting!!, DEVICE_SETTING_2)
        (setting as DeviceSettingModel.MultiTogglePreference).updateState(
            DeviceSettingStateModel.MultiTogglePreferenceState(2)
        )
        runCurrent()
        verify(helperProviderService).updateDeviceSettings(eq(DEVICE_INFO), any())
    }

    @Test
    fun markedRicherGmsConfig_doesNotQueryHelper() = testScope.runTest {
        setUpCoexistence()
        val richer = GMS_DEFAULT_CONFIG.copy(
            mainContentItems = GMS_DEFAULT_CONFIG.mainContentItems + DEVICE_SETTING_APP_PROVIDED_ITEM_2,
        )
        setUpConfigService(true, richer)
        setUpProviderService(settingProviderService2, true, listOf(DEVICE_SETTING_2))
        assertConfig(underTest.getDeviceSettingsConfig(cachedDevice)!!, richer)
        verify(helperConfigService, never()).getDeviceSettingsConfigWithOptions(any(), any(), any())
    }

    @Test
    fun platformSignatureMismatch_returnsOriginalConfig() = testScope.runTest {
        setUpCoexistence()
        `when`(packageManager.checkSignatures("android", HELPER_PACKAGE))
            .thenReturn(PackageManager.SIGNATURE_NO_MATCH)
        assertConfig(underTest.getDeviceSettingsConfig(cachedDevice)!!, GMS_DEFAULT_CONFIG)
        verify(helperConfigService, never()).getDeviceSettingsConfigWithOptions(any(), any(), any())
    }

    @Test
    fun legacyDirectConfig_bindsUnifiedTwsEndpoint() {
        `when`(bluetoothDevice.getMetadata(METADATA_KEY)).thenReturn(
            legacyHelperMetadata().toByteArray()
        )
        val endpoint = DeviceSettingServiceConnection.getConfigEndpoint(cachedDevice)!!
        assertThat(endpoint.original).isEqualTo(TWS_CONFIG_ENDPOINT)
        assertThat(endpoint.allowsTws).isFalse()
    }

    @Test
    fun foreignDirectConfig_preservesAdvertisedEndpoint() {
        `when`(bluetoothDevice.getMetadata(METADATA_KEY)).thenReturn(
            legacyHelperMetadata().replace(
                "com.android.bluetooth.bthelper.BtHelperDeviceSettingsConfigService",
                "com.android.bluetooth.bthelper.AnotherConfigService",
            ).toByteArray()
        )
        val endpoint = DeviceSettingServiceConnection.getConfigEndpoint(cachedDevice)!!
        assertThat(endpoint.original.toIntent()!!.component).isEqualTo(
            ComponentName(
                "com.android.bluetooth.bthelper",
                "com.android.bluetooth.bthelper.AnotherConfigService",
            )
        )
        assertThat(endpoint.allowsTws).isFalse()
    }

    @Test
    fun disabledHelperProvider_returnsOriginalConfig() = testScope.runTest {
        setUpCoexistence()
        setUpProviderService(helperProviderService, false, emptyList())
        assertConfig(underTest.getDeviceSettingsConfig(cachedDevice)!!, GMS_DEFAULT_CONFIG)
    }

    @Test
    fun rejectedHelperConfig_returnsOriginalConfig() = testScope.runTest {
        setUpCoexistence()
        setUpConfigService(false, null, helperConfigService)
        assertConfig(underTest.getDeviceSettingsConfig(cachedDevice)!!, GMS_DEFAULT_CONFIG)
    }

    @Test
    fun malformedMarker_doesNotQueryHelper() = testScope.runTest {
        setUpCoexistence()
        for (badMarker in listOf(MARKER + MARKER, MARKER.replace("1", "01"), MARKER.dropLast(1))) {
            `when`(bluetoothDevice.getMetadata(METADATA_KEY))
                .thenReturn((GMS_METADATA + badMarker).toByteArray())
            assertConfig(underTest.getDeviceSettingsConfig(cachedDevice)!!, GMS_DEFAULT_CONFIG)
        }
        verify(helperConfigService, never()).getDeviceSettingsConfigWithOptions(any(), any(), any())
    }

    @Test
    fun markedGenericConfig_observesLateMarkerAndDeviceDisconnect() = testScope.runTest {
        setUpCoexistence()
        val adapter = mock(BluetoothAdapter::class.java)
        val manager = mock(BluetoothManager::class.java)
        `when`(context.getSystemService(BluetoothManager::class.java)).thenReturn(manager)
        `when`(manager.adapter).thenReturn(adapter)
        val metadataListeners = mutableListOf<BluetoothAdapter.OnMetadataChangedListener>()
        `when`(adapter.addOnMetadataChangedListener(any(), any(), any())).then { call ->
            metadataListeners.add(call.getArgument(2))
            true
        }
        var metadata = GMS_METADATA.toByteArray()
        `when`(bluetoothDevice.getMetadata(METADATA_KEY)).then { metadata }
        var config: DeviceSettingConfigModel? = null
        var setting: DeviceSettingModel? = null
        underTest.observeDeviceSettingsConfig(cachedDevice).onEach { config = it }.launchIn(backgroundScope)
        underTest.getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_ANC)
            .onEach { setting = it }.launchIn(backgroundScope)
        runCurrent()
        assertConfig(config!!, GMS_DEFAULT_CONFIG)
        assertThat(setting).isNull()

        metadata = (GMS_METADATA + MARKER).toByteArray()
        metadataListeners.forEach { it.onMetadataChanged(bluetoothDevice, METADATA_KEY, metadata) }
        runCurrent()
        assertThat(getItems(config!!.mainItems).map { it.settingId })
            .contains(DeviceSettingId.DEVICE_SETTING_ID_ANC)
        assertDeviceSetting(setting!!, DEVICE_SETTING_2)

        val callbacks = ArgumentCaptor.forClass(CachedBluetoothDevice.Callback::class.java)
        verify(cachedDevice, times(2)).registerCallback(any(), callbacks.capture())
        `when`(cachedDevice.isConnected).thenReturn(false)
        callbacks.allValues.forEach { it.onDeviceAttributesChanged() }
        runCurrent()
        assertConfig(config!!, GMS_DEFAULT_CONFIG)
        assertThat(setting).isNull()
    }

    @Test
    fun getDeviceSetting_actionSwitchPreference_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf(DEVICE_SETTING_1))
            setUpProviderService(settingProviderService2, true, listOf())
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_HEADER)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()

            assertDeviceSetting(setting!!, DEVICE_SETTING_1)
        }
    }

    @Test
    fun getDeviceSetting_multiTogglePreference_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf(DEVICE_SETTING_2))
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_ANC)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()

            assertDeviceSetting(setting!!, DEVICE_SETTING_2)
        }
    }

    @Test
    fun getDeviceSetting_discoversProviderAfterMetadataArrives() {
        testScope.runTest {
            val adapter = mock(BluetoothAdapter::class.java)
            val manager = mock(BluetoothManager::class.java)
            val directExecutor = Executor { it.run() }
            val metadataKey = DeviceSettingServiceConnection.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS
            lateinit var listener: BluetoothAdapter.OnMetadataChangedListener
            `when`(context.getSystemService(BluetoothManager::class.java)).thenReturn(manager)
            `when`(context.mainExecutor).thenReturn(directExecutor)
            `when`(manager.adapter).thenReturn(adapter)
            `when`(adapter.addOnMetadataChangedListener(any(), any(), any())).then { call ->
                assertThat(call.getArgument<BluetoothDevice>(0)).isEqualTo(bluetoothDevice)
                listener = call.getArgument(2)
                true
            }
            var metadata: ByteArray? = null
            `when`(bluetoothDevice.getMetadata(metadataKey)).then { metadata }
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf(DEVICE_SETTING_2))
            var setting: DeviceSettingModel? = null

            val job = underTest
                .getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_ANC)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()
            assertThat(setting).isNull()

            metadata = BLUETOOTH_DEVICE_METADATA.toByteArray()
            listener.onMetadataChanged(mock(BluetoothDevice::class.java), metadataKey, metadata)
            listener.onMetadataChanged(bluetoothDevice, BluetoothDevice.METADATA_MAIN_BATTERY, metadata)
            runCurrent()
            assertThat(setting).isNull()

            listener.onMetadataChanged(bluetoothDevice, metadataKey, metadata)
            runCurrent()
            assertDeviceSetting(setting!!, DEVICE_SETTING_2)

            job.cancelAndJoin()
            verify(adapter).removeOnMetadataChangedListener(bluetoothDevice, listener)
        }
    }

    @Test
    fun getDeviceSetting_helpPreference_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            setUpProviderService(settingProviderService2, true, listOf(DEVICE_SETTING_HELP))
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DEVICE_SETTING_ID_HELP)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()

            assertDeviceSetting(setting!!, DEVICE_SETTING_HELP)
        }
    }

    @Test
    fun getDeviceSetting_noConfig_returnNull() {
        testScope.runTest {
            setUpConfigService(false, null)
            `when`(settingProviderService1.registerDeviceSettingsListener(any(), any())).then {
                input ->
                input
                    .getArgument<IDeviceSettingsListener>(1)
                    .onDeviceSettingsChanged(listOf(DEVICE_SETTING_1))
            }
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_HEADER)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()

            assertThat(setting).isNull()
        }
    }

    @Test
    fun updateDeviceSettingState_switchState_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf(DEVICE_SETTING_1))
            setUpProviderService(settingProviderService2, true, listOf())
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_HEADER)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()
            val updateFunc = (setting as DeviceSettingModel.ActionSwitchPreference).updateState!!
            updateFunc(DeviceSettingStateModel.ActionSwitchPreferenceState(false))
            runCurrent()

            verify(settingProviderService1)
                .updateDeviceSettings(
                    DEVICE_INFO,
                    DeviceSettingState.Builder()
                        .setSettingId(DeviceSettingId.DEVICE_SETTING_ID_HEADER)
                        .setPreferenceState(
                            ActionSwitchPreferenceState.Builder().setChecked(false).build()
                        )
                        .build(),
                )
        }
    }

    @Test
    fun updateDeviceSettingState_multiToggleState_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf())
            val extras = Bundle().apply { putString(PREFERENCE_UPDATE_TOKEN, "rendered-token") }
            val preference = MultiTogglePreference.Builder().setTitle("Noise control")
                .setExtras(extras).build()
            val anc = DeviceSetting.Builder().setSettingId(DeviceSettingId.DEVICE_SETTING_ID_ANC)
                .setPreference(preference).build()
            setUpProviderService(settingProviderService2, true, listOf(anc))
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DeviceSettingId.DEVICE_SETTING_ID_ANC)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()
            val updateFunc = (setting as DeviceSettingModel.MultiTogglePreference).updateState
            extras.putString(PREFERENCE_UPDATE_TOKEN, "mutated-token")
            updateFunc(DeviceSettingStateModel.MultiTogglePreferenceState(2))
            runCurrent()

            val captured = ArgumentCaptor.forClass(DeviceSettingState::class.java)
            verify(settingProviderService2).updateDeviceSettings(eq(DEVICE_INFO), captured.capture())
            assertThat(captured.value.settingId).isEqualTo(DeviceSettingId.DEVICE_SETTING_ID_ANC)
            val state = captured.value.preferenceState as MultiTogglePreferenceState
            assertThat(state.state).isEqualTo(2)
            assertThat(state.extras.getString(PREFERENCE_UPDATE_TOKEN)).isEqualTo("rendered-token")
        }
    }

    @Test
    fun getDeviceSetting_bannerPreference_success() {
        testScope.runTest {
            setUpConfigService(true, DEVICE_SETTING_CONFIG)
            setUpProviderService(settingProviderService1, true, listOf(DEVICE_SETTING_BANNER))
            setUpProviderService(settingProviderService2, true, listOf())
            var setting: DeviceSettingModel? = null

            underTest
                .getDeviceSetting(cachedDevice, DEVICE_SETTING_ID_BANNER)
                .onEach { setting = it }
                .launchIn(backgroundScope)
            runCurrent()

            assertDeviceSetting(setting!!, DEVICE_SETTING_BANNER)
        }
    }

    private fun assertDeviceSetting(actual: DeviceSettingModel, serviceResponse: DeviceSetting) {
        assertThat(actual.id).isEqualTo(serviceResponse.settingId)
        when (actual) {
            is DeviceSettingModel.ActionSwitchPreference -> {
                assertThat(serviceResponse.preference)
                    .isInstanceOf(ActionSwitchPreference::class.java)
                val pref = serviceResponse.preference as ActionSwitchPreference
                assertThat(actual.title).isEqualTo(pref.title)
                assertThat(actual.summary).isEqualTo(pref.summary)
                assertThat(actual.icon)
                    .isEqualTo(pref.icon?.let { DeviceSettingIcon.BitmapIcon(it) })
                assertThat(actual.isAllowedChangingState).isEqualTo(pref.isAllowedChangingState)
                if (pref.hasSwitch()) {
                    assertThat(actual.switchState!!.checked).isEqualTo(pref.checked)
                } else {
                    assertThat(actual.switchState).isNull()
                }
            }
            is DeviceSettingModel.MultiTogglePreference -> {
                assertThat(serviceResponse.preference)
                    .isInstanceOf(MultiTogglePreference::class.java)
                val pref = serviceResponse.preference as MultiTogglePreference
                assertThat(actual.title).isEqualTo(pref.title)
                assertThat(actual.isAllowedChangingState).isEqualTo(pref.isAllowedChangingState)
                assertThat(actual.toggles.size).isEqualTo(pref.toggleInfos.size)
                for (i in 0..<actual.toggles.size) {
                    assertToggle(actual.toggles[i], pref.toggleInfos[i])
                }
            }
            is DeviceSettingModel.HelpPreference -> {
                assertThat(serviceResponse.preference)
                    .isInstanceOf(DeviceSettingHelpPreference::class.java)
                val pref = serviceResponse.preference as DeviceSettingHelpPreference
                assertThat(actual.intent).isSameInstanceAs(pref.intent)
            }
            is DeviceSettingModel.BannerPreference -> {
                assertThat(serviceResponse.preference)
                    .isInstanceOf(BannerPreference::class.java)
                val pref = serviceResponse.preference as BannerPreference
                assertThat(actual.title).isEqualTo(pref.title)
                assertThat(actual.message).isEqualTo(pref.message)
                assertThat(actual.positiveButton?.label).isEqualTo(pref.positiveButtonInfo?.label)
                assertThat(actual.negativeButton?.label).isEqualTo(pref.negativeButtonInfo?.label)
            }
            else -> {}
        }
    }

    private fun assertToggle(actual: ToggleModel, serviceResponse: ToggleInfo) {
        assertThat(actual.label).isEqualTo(serviceResponse.label)
        assertThat((actual.icon as DeviceSettingIcon.BitmapIcon).bitmap)
            .isEqualTo(serviceResponse.icon)
    }

    private fun assertConfig(
        actual: DeviceSettingConfigModel,
        serviceResponse: DeviceSettingsConfig,
    ) {
        val actualMainItems = getItems(actual.mainItems)
        assertThat(actualMainItems.size).isEqualTo(serviceResponse.mainContentItems.size)
        for (i in 0..<actualMainItems.size) {
            assertConfigItem(actualMainItems[i], serviceResponse.mainContentItems[i])
        }
        val actualMoreSettingsItems = getItems(actual.moreSettingsItems)
        assertThat(actualMoreSettingsItems.size).isEqualTo(serviceResponse.moreSettingsItems.size)
        for (i in 0..<actualMoreSettingsItems.size) {
            assertConfigItem(actualMoreSettingsItems[i], serviceResponse.moreSettingsItems[i])
        }
    }

    private fun getItems(layout: DeviceSettingLayout): List<DeviceSettingConfigNodeModel.Item> =
        layout.nodes.flatMap {
            when (it) {
                is DeviceSettingConfigNodeModel.Group -> {
                    it.children
                }
                is DeviceSettingConfigNodeModel.Item -> {
                    listOf(it)
                }
            }
        }

    private fun assertConfigItem(
        actual: DeviceSettingConfigNodeModel.Item,
        serviceResponse: DeviceSettingItem,
    ) {
        assertThat(actual.settingId).isEqualTo(serviceResponse.settingId)
    }

    private fun setUpConfigService(
        success: Boolean,
        config: DeviceSettingsConfig?,
        service: IDeviceSettingsConfigProviderService.Stub = configService,
    ) {
        doAnswer { input ->
            input.getArgument<IGetDeviceSettingsConfigCallback>(1).onResult(
                DeviceSettingsConfigServiceStatus(success = success),
                config,
            )
            null
        }.`when`(service).getDeviceSettingsConfigWithOptions(any(), any(), any())
    }

    private fun setUpCoexistence() {
        `when`(bluetoothDevice.getMetadata(METADATA_KEY)).thenReturn((GMS_METADATA + MARKER).toByteArray())
        `when`(bluetoothDevice.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        `when`(cachedDevice.isConnected).thenReturn(true)
        `when`(context.packageManager).thenReturn(packageManager)
        `when`(packageManager.checkSignatures("android", HELPER_PACKAGE))
            .thenReturn(PackageManager.SIGNATURE_MATCH)
        setUpConfigService(true, GMS_DEFAULT_CONFIG)
        setUpConfigService(true, HELPER_CONFIG, helperConfigService)
        setUpProviderService(helperProviderService, true, listOf(DEVICE_SETTING_2))
    }

    private fun setUpProviderService(mockService: IDeviceSettingsProviderService.Stub, enabled: Boolean, settings: List<DeviceSetting>) {
        doAnswer { input ->
            input.getArgument<IDeviceSettingsListener>(1).onDeviceSettingsChanged(settings)
            null
        }.`when`(mockService).registerDeviceSettingsListener(any(), any())
        `when`(mockService.serviceStatus)
            .thenReturn(DeviceSettingsProviderServiceStatus(enabled))
    }

    private companion object {
        fun legacyHelperMetadata() =
            "<DEVICE_SETTINGS_CONFIG_PACKAGE_NAME>com.android.bluetooth.bthelper</DEVICE_SETTINGS_CONFIG_PACKAGE_NAME>" +
            "<DEVICE_SETTINGS_CONFIG_CLASS>com.android.bluetooth.bthelper.BtHelperDeviceSettingsConfigService</DEVICE_SETTINGS_CONFIG_CLASS>" +
            "<DEVICE_SETTINGS_CONFIG_ACTION>com.android.bluetooth.bthelper.action.DEVICE_SETTINGS_CONFIG</DEVICE_SETTINGS_CONFIG_ACTION>"

        const val METADATA_KEY = DeviceSettingServiceConnection.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS
        const val MARKER = "<BTHELPER_DEVICE_SETTINGS>1</BTHELPER_DEVICE_SETTINGS>"
        const val GMS_CONFIG_ACTION = "com.google.android.gms.fastpair.ACTION_BIND_DEVICE_SETTINGS_CONFIG_PROVIDER"
        const val GMS_METADATA =
            "<DEVICE_SETTINGS_CONFIG_PACKAGE_NAME>com.google.android.gms</DEVICE_SETTINGS_CONFIG_PACKAGE_NAME>" +
            "<DEVICE_SETTINGS_CONFIG_CLASS>com.google.android.gms.chimera.GmsBoundBrokerService</DEVICE_SETTINGS_CONFIG_CLASS>" +
            "<DEVICE_SETTINGS_CONFIG_ACTION>$GMS_CONFIG_ACTION</DEVICE_SETTINGS_CONFIG_ACTION>"
        const val HELPER_PACKAGE = "org.uwuaosp.twsspace"
        const val HELPER_CONFIG_ACTION = "$HELPER_PACKAGE.action.DEVICE_SETTINGS_CONFIG"
        const val HELPER_PROVIDER_ACTION = "$HELPER_PACKAGE.action.DEVICE_SETTINGS_PROVIDER"
        // Captured order and preference keys from the shipping Fast Pair AOSP config.
        val GMS_DEFAULT_ITEMS = linkedMapOf(
            4001 to null,
            1 to "bluetooth_device_header",
            22 to "general_bluetooth_device_header",
            2 to "advanced_bluetooth_device_header",
            3 to "le_audio_bluetooth_device_header",
            4 to "hearing_aid_pair_other_button",
            5 to "hearing_aid_space_layout",
            6 to "action_buttons",
            7 to "device_stylus",
            23 to "audio_sharing_control",
            9 to "bt_device_slice_category",
            10 to "device_companion_apps",
            11 to "hearing_device_group",
            13 to "spatial_audio_group",
            14 to "bluetooth_profiles",
            12 to "bluetooth_audio_device_type_group",
            15 to "bt_extra_options",
            16 to "bluetooth_related_tools",
            17 to "data_sync_group",
            18 to "keyboard_settings",
            24 to "game_controller_settings",
            4002 to null,
        )
        val GMS_DEFAULT_IDS = GMS_DEFAULT_ITEMS.keys.toList()
        val GMS_DEFAULT_CONFIG = DeviceSettingsConfig(
            mainContentItems = GMS_DEFAULT_ITEMS.map { (id, key) ->
                if (key == null) {
                    DeviceSettingItem(
                        id,
                        packageName = "com.google.android.apps.pixel.support",
                        intentAction = "com.google.android.apps.pixel.support.bluetooth.settingsprovider.BIND_SERVICE",
                        isOptional = true,
                    )
                } else {
                    DeviceSettingItem(id, preferenceKey = key)
                }
            },
            moreSettingsItems = emptyList(),
        )
        val HELPER_CONFIG = DeviceSettingsConfig(
            mainContentItems = listOf(
                DeviceSettingItem(
                    DeviceSettingId.DEVICE_SETTING_ID_ANC,
                    packageName = HELPER_PACKAGE,
                    className = "$HELPER_PACKAGE.settings.TwsDeviceSettingsService",
                    intentAction = HELPER_PROVIDER_ACTION,
                )
            ),
            moreSettingsItems = emptyList(),
        )
        const val BLUETOOTH_ADDRESS = "12:34:56:78"
        const val CONFIG_SERVICE_PACKAGE_NAME = "com.android.fake.configservice"
        const val CONFIG_SERVICE_CLASS_NAME = "com.android.fake.configservice.Service"
        const val CONFIG_SERVICE_INTENT_ACTION = "com.android.fake.configservice.BIND"
        const val SETTING_PROVIDER_SERVICE_PACKAGE_NAME_1 =
            "com.android.fake.settingproviderservice1"
        const val SETTING_PROVIDER_SERVICE_CLASS_NAME_1 =
            "com.android.fake.settingproviderservice1.Service"
        const val SETTING_PROVIDER_SERVICE_INTENT_ACTION_1 =
            "com.android.fake.settingproviderservice1.BIND"
        const val SETTING_PROVIDER_SERVICE_PACKAGE_NAME_2 =
            "com.android.fake.settingproviderservice2"
        const val SETTING_PROVIDER_SERVICE_CLASS_NAME_2 =
            "com.android.fake.settingproviderservice2.Service"
        const val SETTING_PROVIDER_SERVICE_INTENT_ACTION_2 =
            "com.android.fake.settingproviderservice2.BIND"
        const val SETTING_PROVIDER_SERVICE_PACKAGE_NAME_3 =
            "com.android.fake.settingproviderservice3"
        const val SETTING_PROVIDER_SERVICE_CLASS_NAME_3 =
            "com.android.fake.settingproviderservice3.Service"
        const val SETTING_PROVIDER_SERVICE_INTENT_ACTION_3 =
            "com.android.fake.settingproviderservice3.BIND"
        const val BLUETOOTH_DEVICE_METADATA =
            "<DEVICE_SETTINGS_CONFIG_PACKAGE_NAME>" +
                CONFIG_SERVICE_PACKAGE_NAME +
                "</DEVICE_SETTINGS_CONFIG_PACKAGE_NAME>" +
                "<DEVICE_SETTINGS_CONFIG_CLASS>" +
                CONFIG_SERVICE_CLASS_NAME +
                "</DEVICE_SETTINGS_CONFIG_CLASS>" +
                "<DEVICE_SETTINGS_CONFIG_ACTION>" +
                CONFIG_SERVICE_INTENT_ACTION +
                "</DEVICE_SETTINGS_CONFIG_ACTION>"
        val DEVICE_INFO = DeviceInfo.Builder().setBluetoothAddress(BLUETOOTH_ADDRESS).build()
        const val DEVICE_SETTING_ID_HELP = 12345
        const val DEVICE_SETTING_ID_BANNER = 54321
        val DEVICE_SETTING_APP_PROVIDED_ITEM_1 =
            DeviceSettingItem(
                DeviceSettingId.DEVICE_SETTING_ID_HEADER,
                SETTING_PROVIDER_SERVICE_PACKAGE_NAME_1,
                SETTING_PROVIDER_SERVICE_CLASS_NAME_1,
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_1,
            )
        val DEVICE_SETTING_APP_PROVIDED_ITEM_2 =
            DeviceSettingItem(
                DeviceSettingId.DEVICE_SETTING_ID_ANC,
                SETTING_PROVIDER_SERVICE_PACKAGE_NAME_2,
                SETTING_PROVIDER_SERVICE_CLASS_NAME_2,
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_2,
            )
        val DEVICE_SETTING_APP_PROVIDED_ITEM_EXPANDABLE =
            DeviceSettingItem(
                DeviceSettingId.DEVICE_SETTING_ID_EXPANDABLE_1,
                SETTING_PROVIDER_SERVICE_PACKAGE_NAME_1,
                SETTING_PROVIDER_SERVICE_CLASS_NAME_1,
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_1,
            )
        val DEVICE_SETTING_BUILT_IN_ITEM =
            DeviceSettingItem(
                DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_AUDIO_DEVICE_TYPE_GROUP,
                "",
                "",
                "",
                "device_type",
            )
        val DEVICE_SETTING_BUILT_IN_BT_PROFILES_ITEM =
            DeviceSettingItem(
                DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_PROFILES,
                "",
                "",
                "",
                "bluetooth_profiles",
            )
        val DEVICE_SETTING_HELP_ITEM =
            DeviceSettingItem(
                DEVICE_SETTING_ID_HELP,
                SETTING_PROVIDER_SERVICE_PACKAGE_NAME_2,
                SETTING_PROVIDER_SERVICE_CLASS_NAME_2,
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_2,
            )
        val DEVICE_SETTING_BANNER_ITEM =
            DeviceSettingItem(
                DEVICE_SETTING_ID_BANNER,
                SETTING_PROVIDER_SERVICE_PACKAGE_NAME_3,
                SETTING_PROVIDER_SERVICE_CLASS_NAME_3,
                SETTING_PROVIDER_SERVICE_INTENT_ACTION_3,
            )
        val DEVICE_SETTING_1 =
            DeviceSetting.Builder()
                .setSettingId(DeviceSettingId.DEVICE_SETTING_ID_HEADER)
                .setPreference(
                    ActionSwitchPreference.Builder()
                        .setTitle("title1")
                        .setHasSwitch(true)
                        .setAllowedChangingState(true)
                        .build()
                )
                .build()
        val DEVICE_SETTING_2 =
            DeviceSetting.Builder()
                .setSettingId(DeviceSettingId.DEVICE_SETTING_ID_ANC)
                .setPreference(
                    MultiTogglePreference.Builder()
                        .setTitle("title1")
                        .setAllowChangingState(true)
                        .addToggleInfo(
                            ToggleInfo.Builder()
                                .setLabel("label1")
                                .setIcon(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
                                .build()
                        )
                        .addToggleInfo(
                            ToggleInfo.Builder()
                                .setLabel("label2")
                                .setIcon(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
                                .build()
                        )
                        .build()
                )
                .build()
        val DEVICE_SETTING_HELP =
            DeviceSetting.Builder()
                .setSettingId(DEVICE_SETTING_ID_HELP)
                .setPreference(DeviceSettingHelpPreference.Builder().setIntent(Intent()).build())
                .build()
        val DEVICE_SETTING_BANNER =
            DeviceSetting.Builder()
                .setSettingId(DEVICE_SETTING_ID_BANNER)
                .setPreference(
                    BannerPreference.Builder()
                        .setTitle("title")
                        .setMessage("message")
                        .setPositiveButtonInfo(
                            ButtonInfo.Builder()
                                .setLabel("positive")
                                .build()
                        )
                        .setNegativeButtonInfo(
                            ButtonInfo.Builder()
                                .setLabel("negative")
                                .build()
                        )
                        .build()
                ).build()
        val DEVICE_SETTING_CONFIG =
            DeviceSettingsConfig(
                mainContentItems = listOf(
                    DEVICE_SETTING_APP_PROVIDED_ITEM_1,
                    DEVICE_SETTING_BUILT_IN_ITEM,
                    DEVICE_SETTING_BUILT_IN_BT_PROFILES_ITEM,
                ),
                moreSettingsItems = listOf(DEVICE_SETTING_APP_PROVIDED_ITEM_2),
                moreSettingsHelpItem = DEVICE_SETTING_HELP_ITEM,
            )
        val DEVICE_SETTING_CONFIG_WITH_GROUP = DeviceSettingsConfig(
            mainContentItems = listOf(
                DEVICE_SETTING_APP_PROVIDED_ITEM_1.copy(groupIndex = 0),
                DEVICE_SETTING_BUILT_IN_ITEM.copy(groupIndex = 1),
                DEVICE_SETTING_BUILT_IN_BT_PROFILES_ITEM.copy(groupIndex = 1),
            ),
            moreSettingsItems = listOf(DEVICE_SETTING_APP_PROVIDED_ITEM_2),
            moreSettingsHelpItem = DEVICE_SETTING_HELP_ITEM,
            settingGroups = listOf(DeviceSettingGroup("group 1"), DeviceSettingGroup("group 2"))
        )
        val DEVICE_SETTING_CONFIG_EXPANDABLE =
            DeviceSettingsConfig(
                listOf(
                    DEVICE_SETTING_APP_PROVIDED_ITEM_EXPANDABLE,
                ),
                listOf(),
                DEVICE_SETTING_HELP_ITEM,
            )
    }
}
