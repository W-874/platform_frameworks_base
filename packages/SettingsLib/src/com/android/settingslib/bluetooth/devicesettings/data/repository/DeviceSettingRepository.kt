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

import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import com.android.settingslib.R
import com.android.settingslib.bluetooth.CachedBluetoothDevice
import com.android.settingslib.bluetooth.devicesettings.ActionSwitchPreference
import com.android.settingslib.bluetooth.devicesettings.BannerPreference
import com.android.settingslib.bluetooth.devicesettings.ButtonInfo
import com.android.settingslib.bluetooth.devicesettings.DeviceSetting
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingAction
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingContract
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingDefaultIcon
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingFooterPreference
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingGroup
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingHelpPreference
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingId
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingIntentAction
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingItem
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingPendingIntentAction
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingsConfig
import com.android.settingslib.bluetooth.devicesettings.MultiTogglePreference
import com.android.settingslib.bluetooth.devicesettings.DeviceSettingPreferenceState
import com.android.settingslib.bluetooth.devicesettings.ToggleInfo
import com.android.settingslib.bluetooth.devicesettings.shared.model.ButtonModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingActionModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingConfigModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingConfigNodeModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingIcon
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingLayout
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.DeviceSettingStateModel
import com.android.settingslib.bluetooth.devicesettings.shared.model.ToggleModel
import com.google.common.cache.CacheBuilder
import com.google.common.cache.CacheLoader
import com.google.common.cache.LoadingCache
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Provides functionality to control bluetooth device settings. */
interface DeviceSettingRepository {
    /** Gets config for the bluetooth device, returns null if failed. */
    suspend fun getDeviceSettingsConfig(
        cachedDevice: CachedBluetoothDevice
    ): DeviceSettingConfigModel?

    /** Emits each resolved layout. A null result requests the platform's default layout. */
    fun observeDeviceSettingsConfig(cachedDevice: CachedBluetoothDevice): Flow<DeviceSettingConfigModel?> =
        flow { emit(getDeviceSettingsConfig(cachedDevice)) }

    /** Gets device setting for the bluetooth device. */
    fun getDeviceSetting(
        cachedDevice: CachedBluetoothDevice,
        @DeviceSettingId settingId: Int,
    ): Flow<DeviceSettingModel?>
}

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSettingRepositoryImpl(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val backgroundCoroutineContext: CoroutineContext,
) : DeviceSettingRepository {
    private data class ConnectionKey(
        val device: CachedBluetoothDevice,
        val endpoint: DeviceSettingServiceConnection.EndPoint,
    )

    private val connectionCache: LoadingCache<ConnectionKey, DeviceSettingServiceConnection> =
        CacheBuilder.newBuilder()
            .weakValues()
            .build(object : CacheLoader<ConnectionKey, DeviceSettingServiceConnection>() {
                override fun load(key: ConnectionKey): DeviceSettingServiceConnection =
                    DeviceSettingServiceConnection(
                        key.device,
                        context,
                        coroutineScope,
                        backgroundCoroutineContext,
                        key.endpoint,
                    )
            })

    override suspend fun getDeviceSettingsConfig(
        cachedDevice: CachedBluetoothDevice
    ): DeviceSettingConfigModel? {
        val endpoint = withContext(backgroundCoroutineContext) {
            DeviceSettingServiceConnection.getConfigEndpoint(cachedDevice)
        } ?: return null
        return connectionCache.get(ConnectionKey(cachedDevice, endpoint.original)).let { connection ->
            if (endpoint.allowsBtHelper) connection.observeConfigWithBtHelper().first()?.toModel()
            else connection.getDeviceSettingsConfig()?.toModel()
        }
    }

    override fun observeDeviceSettingsConfig(
        cachedDevice: CachedBluetoothDevice,
    ): Flow<DeviceSettingConfigModel?> = observeConfigEndpoint(cachedDevice)
        .flatMapLatest { endpoint ->
            if (endpoint == null) {
                flowOf(null)
            } else {
                val connection = connectionCache.get(ConnectionKey(cachedDevice, endpoint.original))
                if (endpoint.allowsBtHelper) connection.observeConfigWithBtHelper()
                else flow { emit(connection.getDeviceSettingsConfig()) }
            }
        }
        .map { it?.toModel() }
        .distinctUntilChanged()

    private fun observeConfigEndpoint(cachedDevice: CachedBluetoothDevice) =
        DeviceSettingServiceConnection.observeConfigEndpoint(
            context, cachedDevice, backgroundCoroutineContext,
        )

    override fun getDeviceSetting(
        cachedDevice: CachedBluetoothDevice,
        settingId: Int,
    ): Flow<DeviceSettingModel?> =
        observeConfigEndpoint(cachedDevice).flatMapLatest { endpoint ->
            if (endpoint == null) {
                flowOf(null)
            } else {
                val connection = connectionCache.get(ConnectionKey(cachedDevice, endpoint.original))
                val settings = if (endpoint.allowsBtHelper) {
                    connection.getDeviceSettingWithBtHelper(settingId)
                } else {
                    connection.getDeviceSetting(settingId)
                }
                val update: suspend (Int, DeviceSettingPreferenceState) -> Unit =
                    if (endpoint.allowsBtHelper) connection::updateDeviceSettingsWithBtHelper
                    else connection::updateDeviceSettings
                settings.map { it?.toModel(cachedDevice, update) }
                    .onStart { emit(null) }
            }
        }

    private fun DeviceSettingsConfig.toModel(): DeviceSettingConfigModel = DeviceSettingConfigModel(
        mainItems = getDeviceSettingLayout(mainContentItems, settingGroups),
        moreSettingsItems = getDeviceSettingLayout(moreSettingsItems, settingGroups),
        moreSettingsHelpItem = moreSettingsHelpItem?.toModel(),
    )

    private fun getDeviceSettingLayout(
        items: List<DeviceSettingItem>, groups: List<DeviceSettingGroup>?
    ): DeviceSettingLayout {
        return DeviceSettingLayout(items.partitionByKeys { it.groupIndex }
            .flatMap { (groupIndex, items) ->
                if (groupIndex == null) {
                    items.flatMap { mayBeExpandItems(it) }
                } else {
                    val group = groups?.getOrNull(groupIndex)
                    listOf(
                        DeviceSettingConfigNodeModel.Group(
                            "GROUP_START_WITH_${items.first().settingId}",
                            group?.preferenceCategoryTitle,
                            items.flatMap { mayBeExpandItems(it) },
                            expandable = group?.extras?.getBoolean(DeviceSettingContract.GROUP_EXPANDABLE) == true,
                        )
                    )
                }
            })
    }

    private fun mayBeExpandItems(item: DeviceSettingItem): List<DeviceSettingConfigNodeModel.Item> =
        if (item.settingId in EXPANDABLE_SETTING_IDS) {
            IntRange(
                item.settingId, item.settingId + SETTING_ID_EXPAND_LIMIT - 1
            ).map {
                item.toModel(overrideSettingId = it)
            }
        } else {
            listOf(item.toModel())
        }

    private fun <T, K> List<T>.partitionByKeys(partitionBy: (T) -> K): List<Pair<K, List<T>>> {
        if (isEmpty()) {
            return listOf()
        }
        var previousKey: K = partitionBy(first())
        var prevGroup = mutableListOf(first())
        val result = mutableListOf<Pair<K, List<T>>>()
        for (item in drop(1)) {
            val curKey = partitionBy(item)
            if (curKey != previousKey) {
                result.add(Pair(previousKey, prevGroup))
                previousKey = curKey
                prevGroup = mutableListOf()
            }
            prevGroup.add(item)
        }
        result.add(Pair(previousKey, prevGroup))
        return result
    }

    private fun DeviceSettingItem.toModel(
        overrideSettingId: Int? = null
    ): DeviceSettingConfigNodeModel.Item {
        return if (!TextUtils.isEmpty(preferenceKey)) {
            if (settingId == DeviceSettingId.DEVICE_SETTING_ID_BLUETOOTH_PROFILES) {
                DeviceSettingConfigNodeModel.Item.BuiltinItem.BluetoothProfilesItem(
                    overrideSettingId ?: settingId,
                    highlighted,
                    preferenceKey!!,
                    extras.getStringArrayList(DeviceSettingContract.INVISIBLE_PROFILES)
                        ?: emptyList(),
                )
            } else {
                DeviceSettingConfigNodeModel.Item.BuiltinItem.CommonBuiltinItem(
                    overrideSettingId ?: settingId, highlighted, preferenceKey!!
                )
            }
        } else {
            DeviceSettingConfigNodeModel.Item.AppProvidedItem(
                overrideSettingId ?: settingId, highlighted
            )
        }
    }

    private fun DeviceSettingAction.toModel(): DeviceSettingActionModel? = when (this) {
        is DeviceSettingIntentAction -> DeviceSettingActionModel.IntentAction(this.intent)
        is DeviceSettingPendingIntentAction -> DeviceSettingActionModel.PendingIntentAction(this.pendingIntent)

        else -> null
    }

    private fun DeviceSetting.toModel(
        cachedDevice: CachedBluetoothDevice,
        update: suspend (Int, DeviceSettingPreferenceState) -> Unit,
    ): DeviceSettingModel = when (val pref = preference) {
        is ActionSwitchPreference -> DeviceSettingModel.ActionSwitchPreference(
            cachedDevice = cachedDevice,
            id = settingId,
            title = pref.title,
            summary = pref.summary,
            icon = pref.icon?.let { DeviceSettingIcon.BitmapIcon(it) },
            isAllowedChangingState = pref.isAllowedChangingState,
            action = pref.action.toModel(),
            switchState = if (pref.hasSwitch()) {
                DeviceSettingStateModel.ActionSwitchPreferenceState(pref.checked)
            } else {
                null
            },
            updateState = pref.extras.getString(DeviceSettingContract.PREFERENCE_UPDATE_TOKEN).let { token ->
                { newState: DeviceSettingStateModel.ActionSwitchPreferenceState ->
                    coroutineScope.launch(backgroundCoroutineContext) {
                        update(settingId, newState.toParcelable(token))
                    }
                }
            },
        )

        is MultiTogglePreference -> DeviceSettingModel.MultiTogglePreference(
            cachedDevice = cachedDevice,
            id = settingId,
            title = pref.title,
            toggles = pref.toggleInfos.map { it.toModel() },
            isAllowedChangingState = pref.isAllowedChangingState,
            isActive = pref.isActive,
            state = DeviceSettingStateModel.MultiTogglePreferenceState(pref.state),
            showAsList = pref.extras.getBoolean(DeviceSettingContract.PREFERENCE_SHOW_AS_LIST),
            updateState = pref.extras.getString(DeviceSettingContract.PREFERENCE_UPDATE_TOKEN).let { token ->
                { newState: DeviceSettingStateModel.MultiTogglePreferenceState ->
                    coroutineScope.launch(backgroundCoroutineContext) {
                        update(settingId, newState.toParcelable(token))
                    }
                }
            },
        )

        is DeviceSettingFooterPreference -> DeviceSettingModel.FooterPreference(
            cachedDevice = cachedDevice,
            id = settingId,
            footerText = pref.footerText,
        )

        is DeviceSettingHelpPreference -> DeviceSettingModel.HelpPreference(
            cachedDevice = cachedDevice,
            id = settingId,
            intent = pref.intent,
        )

        is BannerPreference -> DeviceSettingModel.BannerPreference(
            cachedDevice = cachedDevice,
            id = settingId,
            title = pref.title,
            message = pref.message,
            icon = pref.icon.toModel(),
            positiveButton = pref.positiveButtonInfo?.toModel(),
            negativeButton = pref.negativeButtonInfo?.toModel(),
        )

        else -> DeviceSettingModel.Unknown(cachedDevice, settingId)
    }

    private fun ToggleInfo.toModel(): ToggleModel =
        ToggleModel(
            label,
            DeviceSettingIcon.BitmapIcon(icon),
            extras.takeUnless { it.isEmpty } ?: Bundle.EMPTY,
        )

    private fun com.android.settingslib.bluetooth.devicesettings.DeviceSettingIcon.toModel(): DeviceSettingIcon? {
        val bitmapIcon = customizedIcon
        if (bitmapIcon != null) {
            return DeviceSettingIcon.BitmapIcon(bitmapIcon)
        }
        when (defaultIcon) {
            // TODO: Add more supported default icon type here
            DeviceSettingDefaultIcon.DEVICE_SETTING_DEFAULT_ICON_WARNING -> return DeviceSettingIcon.ResourceIcon(
                R.drawable.bluetooth_warning_icon
            )
        }
        return null
    }

    private fun ButtonInfo.toModel(): ButtonModel = ButtonModel(label, action.toModel())

    companion object {
        private val EXPANDABLE_SETTING_IDS = listOf(
            DeviceSettingId.DEVICE_SETTING_ID_EXPANDABLE_1,
            DeviceSettingId.DEVICE_SETTING_ID_EXPANDABLE_2,
        )
        private const val SETTING_ID_EXPAND_LIMIT = 15
    }
}
