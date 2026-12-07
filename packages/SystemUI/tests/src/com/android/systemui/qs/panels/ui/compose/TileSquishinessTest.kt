/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.android.systemui.qs.panels.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import com.android.systemui.qs.panels.ui.compose.infinitegrid.rememberTileSquishinessProvider
import com.android.systemui.qs.panels.ui.compose.infinitegrid.verticalSquish
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@SmallTest
@RunWith(AndroidJUnit4::class)
class TileSquishinessTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun squishinessUpdatesLayoutWithoutRecomposingProviderCaller() {
        val squishiness = MutableStateFlow(0.5f)
        var compositions = 0
        var tileSize = IntSize.Zero
        var contentSize = IntSize.Zero
        var tileTop = 0f
        var contentTop = 0f

        composeRule.setContent {
            val provider = rememberTileSquishinessProvider(squishiness)
            SideEffect { compositions++ }
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box {
                    LookaheadScope {
                        Box(
                            Modifier.onGloballyPositioned {
                                    tileSize = it.size
                                    tileTop = it.positionInRoot().y
                                }
                                .verticalSquish(provider)
                        ) {
                            Spacer(
                                Modifier.size(100.dp).onGloballyPositioned {
                                    contentSize = it.size
                                    contentTop = it.positionInRoot().y
                                }
                            )
                        }
                    }
                }
            }
        }

        val initialCompositions = composeRule.runOnIdle { compositions }

        fun assertTile(height: Int, contentOffset: Float) {
            composeRule.runOnIdle {
                assertThat(tileSize).isEqualTo(IntSize(100, height))
                assertThat(contentSize).isEqualTo(IntSize(100, 100))
                assertThat(contentTop - tileTop).isEqualTo(contentOffset)
                assertThat(compositions).isEqualTo(initialCompositions)
            }
        }

        assertTile(height = 50, contentOffset = -25f)
        composeRule.runOnIdle { squishiness.value = 0.75f }
        assertTile(height = 75, contentOffset = -12f)
        composeRule.runOnIdle { squishiness.value = 1f }
        assertTile(height = 100, contentOffset = 0f)
    }
}
