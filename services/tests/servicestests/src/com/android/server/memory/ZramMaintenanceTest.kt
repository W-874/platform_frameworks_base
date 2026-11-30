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

package com.android.server.memory

import android.app.job.IJobCallback
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.os.Binder
import android.os.IMmd
import android.os.IMmdMaintenanceCallback
import android.os.PersistableBundle
import android.os.RemoteException
import android.testing.TestableContext
import androidx.test.filters.SmallTest
import androidx.test.platform.app.InstrumentationRegistry

import com.google.common.truth.Truth.assertThat

import java.util.concurrent.Executor

import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.ArgumentCaptor
import org.mockito.Captor
import org.mockito.Mock
import org.mockito.Mockito.any
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.MockitoAnnotations

private class TestZramMaintenance(context: Context, mmd: IMmd?) :
    ZramMaintenance({ mmd }, Executor { it.run() }) {
    init {
        attachBaseContext(context)
        onBind(null) // Initializes the JobServiceEngine used by jobFinished().
    }
}

@SmallTest
@RunWith(JUnit4::class)
class ZramMaintenanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = TestableContext(instrumentation.context)

    @Captor
    private lateinit var jobInfoCaptor: ArgumentCaptor<JobInfo>

    @Mock
    private lateinit var mockJobScheduler: JobScheduler

    @Mock
    private lateinit var mockMmd: IMmd

    @Mock
    private lateinit var jobCallback: IJobCallback

    private val requestId = ArgumentCaptor.forClass(Long::class.javaObjectType)
    private val completion = ArgumentCaptor.forClass(IMmdMaintenanceCallback::class.java)

    private fun params(checkStatus: Boolean): JobParameters {
        val extras = PersistableBundle()
        extras.putBoolean(ZramMaintenance.KEY_CHECK_STATUS, checkStatus)
        val callback = Binder()
        callback.attachInterface(jobCallback, "android.app.job.IJobCallback")
        `when`(jobCallback.asBinder()).thenReturn(callback)
        return JobParameters(
            callback, "", ZramMaintenance.JOB_ID, extras, null, null, 0, false, false, false,
            null, null, null
        )
    }

    @Before
    @Throws(RemoteException::class)
    fun setUp() {
        MockitoAnnotations.initMocks(this)
        context.addMockSystemService(JobScheduler::class.java, mockJobScheduler)
        `when`(mockMmd.asBinder()).thenReturn(Binder())
    }

    @Test
    fun startZramMaintenance() {
        ZramMaintenance.startZramMaintenance(context)

        verify(mockJobScheduler, times(1)).schedule(jobInfoCaptor.capture())
        val job = jobInfoCaptor.value
        assertThat(job.id).isEqualTo(ZramMaintenance.JOB_ID)
        assertThat(job.extras.getBoolean(ZramMaintenance.KEY_CHECK_STATUS)).isTrue()
    }

    @Test
    fun doesNotReplaceRunningJobBeforeMmdCompletes() {
        val service = TestZramMaintenance(context, mockMmd)
        val params = params(checkStatus = true)
        `when`(mockMmd.isZramMaintenanceSupported()).thenReturn(true)

        instrumentation.runOnMainSync { assertThat(service.onStartJob(params)).isTrue() }
        instrumentation.waitForIdleSync()

        verify(mockMmd).isZramMaintenanceSupported()
        verify(mockMmd).doZramMaintenanceAsync(requestId.capture(), completion.capture())
        verify(jobCallback, never()).jobFinished(ZramMaintenance.JOB_ID, false)
        verify(mockJobScheduler, never()).schedule(any())

        completion.value.onZramMaintenanceComplete()
        instrumentation.waitForIdleSync()

        val order = inOrder(jobCallback, mockJobScheduler)
        order.verify(jobCallback).jobFinished(ZramMaintenance.JOB_ID, false)
        order.verify(mockJobScheduler).schedule(jobInfoCaptor.capture())
        assertThat(jobInfoCaptor.value.id).isEqualTo(ZramMaintenance.JOB_ID)
        assertThat(jobInfoCaptor.value.extras.getBoolean(ZramMaintenance.KEY_CHECK_STATUS)).isFalse()
    }

    @Test
    fun idleLossCancelsAndIgnoresAStaleCompletion() {
        val service = TestZramMaintenance(context, mockMmd)
        val params = params(checkStatus = false)
        params.setStopReason(
            JobParameters.STOP_REASON_CONSTRAINT_DEVICE_IDLE,
            JobParameters.INTERNAL_STOP_REASON_CONSTRAINTS_NOT_SATISFIED,
            "device not idle"
        )
        instrumentation.runOnMainSync { service.onStartJob(params) }
        instrumentation.waitForIdleSync()
        verify(mockMmd, never()).isZramMaintenanceSupported()
        verify(mockMmd).doZramMaintenanceAsync(requestId.capture(), completion.capture())

        instrumentation.runOnMainSync {
            assertThat(service.onStopJob(params)).isFalse()
        }
        completion.value.onZramMaintenanceComplete()
        instrumentation.waitForIdleSync()

        verify(mockMmd).cancelZramMaintenance(requestId.value)
        verify(jobCallback, never()).jobFinished(ZramMaintenance.JOB_ID, false)
        verify(mockJobScheduler).schedule(jobInfoCaptor.capture())
        assertThat(jobInfoCaptor.value.extras.getBoolean(ZramMaintenance.KEY_CHECK_STATUS)).isFalse()
    }

    @Test
    fun stopBeforeDispatchPreventsMaintenanceFromStarting() {
        val service = TestZramMaintenance(context, mockMmd)
        val params = params(checkStatus = true)
        `when`(mockMmd.isZramMaintenanceSupported()).thenReturn(true)
        instrumentation.runOnMainSync {
            service.onStartJob(params)
            service.onStopJob(params)
        }
        instrumentation.waitForIdleSync()

        verify(mockMmd, never()).doZramMaintenanceAsync(anyLong(), any())
        verify(jobCallback, never()).jobFinished(ZramMaintenance.JOB_ID, false)
        verify(mockJobScheduler).schedule(jobInfoCaptor.capture())
        assertThat(jobInfoCaptor.value.extras.getBoolean(ZramMaintenance.KEY_CHECK_STATUS)).isTrue()
    }

    @Test
    fun startJobZramIsDisabled() {
        val service = TestZramMaintenance(context, mockMmd)
        val params = params(checkStatus = true)
        `when`(mockMmd.isZramMaintenanceSupported()).thenReturn(false)

        instrumentation.runOnMainSync { service.onStartJob(params) }
        instrumentation.waitForIdleSync()

        verify(mockMmd).isZramMaintenanceSupported()
        verify(mockMmd, never()).doZramMaintenanceAsync(anyLong(), any())
        verify(jobCallback).jobFinished(ZramMaintenance.JOB_ID, false)
        verify(mockJobScheduler, never()).schedule(any())
    }

    @Test
    fun startJobMmdIsNotReadyYet() {
        val service = TestZramMaintenance(context, null)
        val params = params(checkStatus = true)

        instrumentation.runOnMainSync { service.onStartJob(params) }
        instrumentation.waitForIdleSync()

        verify(jobCallback).jobFinished(ZramMaintenance.JOB_ID, false)
        verify(mockJobScheduler).schedule(jobInfoCaptor.capture())
        assertThat(jobInfoCaptor.value.id).isEqualTo(ZramMaintenance.JOB_ID)
        assertThat(jobInfoCaptor.value.extras.getBoolean(ZramMaintenance.KEY_CHECK_STATUS)).isTrue()
    }
}