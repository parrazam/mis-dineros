package com.parra.misdineros.notifications

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test

class NotificationSchedulerPolicyTest {
    private val context = mockk<Context>()
    private val workManager = mockk<WorkManager>(relaxed = true)
    private val scheduler = NotificationScheduler(context)

    @Before
    fun setUp() {
        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(context) } returns workManager
    }

    @After
    fun tearDown() = unmockkObject(WorkManager.Companion)

    private fun verifyBoth(policy: ExistingWorkPolicy) =
        listOf(NotificationScheduler.RENEWAL_WORK_NAME, NotificationScheduler.SUMMARY_WORK_NAME).forEach { name ->
            verify(exactly = 1) { workManager.enqueueUniqueWork(name, policy, any<OneTimeWorkRequest>()) }
        }

    @Test
    fun `el arranque conserva los avisos ya encolados`() {
        scheduler.schedule(9, 0, enabled = true, replace = false)
        verifyBoth(ExistingWorkPolicy.KEEP)
    }

    @Test
    fun `cambiar los ajustes los reemplaza`() {
        scheduler.schedule(9, 0, enabled = true)
        verifyBoth(ExistingWorkPolicy.REPLACE)
    }

    @Test
    fun `desactivarlos los cancela tambien en el arranque`() {
        scheduler.schedule(9, 0, enabled = false, replace = false)
        verify { workManager.cancelUniqueWork(NotificationScheduler.RENEWAL_WORK_NAME) }
        verify { workManager.cancelUniqueWork(NotificationScheduler.SUMMARY_WORK_NAME) }
    }
}
