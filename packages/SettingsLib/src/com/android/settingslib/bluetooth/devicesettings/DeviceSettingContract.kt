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

package com.android.settingslib.bluetooth.devicesettings

/** The contract between the device settings provider services and Settings. */
object DeviceSettingContract {
    const val INVISIBLE_PROFILES = "INVISIBLE_PROFILES"

    /** Opaque string echoed from a rendered preference into its update state extras. */
    const val PREFERENCE_UPDATE_TOKEN = "com.android.settingslib.bluetooth.devicesettings.extra.PREFERENCE_UPDATE_TOKEN"

    /** Boolean in MultiTogglePreference extras requesting a single-choice list in Settings. */
    const val PREFERENCE_SHOW_AS_LIST = "com.android.settingslib.bluetooth.devicesettings.extra.PREFERENCE_SHOW_AS_LIST"

    /** Boolean in DeviceSettingGroup extras requesting a group that starts collapsed. */
    const val GROUP_EXPANDABLE = "com.android.settingslib.bluetooth.devicesettings.extra.GROUP_EXPANDABLE"
}
