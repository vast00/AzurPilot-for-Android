package com.azurpilot.ghio.core.manage

import android.app.ApplicationExitInfo
import com.azurpilot.ghio.core.manage.RuntimeRestorer.Companion.restorePlan
import com.azurpilot.ghio.core.manage.RuntimeRestorer.Companion.shouldRestoreRuntime
import com.azurpilot.ghio.core.manage.RuntimeRestorer.RestorePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证进程被系统杀掉后只在应当恢复时拉起 Runtime，且只在调度器原本在跑时准备运行环境。
 *
 * Verifies the Runtime is restored after a system kill only when it should be, preparing the run
 * environment only when the scheduler was running.
 */
class RuntimeRestorerTest {
    private fun decide(
        wanted: Boolean = true,
        oobeCompleted: Boolean = true,
        remoteClientMode: Boolean = false,
        installed: Boolean = true,
        exitReason: Int? = ApplicationExitInfo.REASON_LOW_MEMORY,
        exitDescription: String? = null,
    ) = shouldRestoreRuntime(wanted, oobeCompleted, remoteClientMode, installed, exitReason, exitDescription)

    @Test
    fun restoresAfterSystemKills() {
        for (reason in listOf(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_OTHER,
        )) {
            assertTrue("reason=$reason", decide(exitReason = reason))
        }
    }

    @Test
    fun skipsWhenTheUserEndedTheProcess() {
        for (reason in listOf(
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_EXIT_SELF,
        )) {
            assertFalse("reason=$reason", decide(exitReason = reason))
        }
        assertFalse(decide(exitReason = ApplicationExitInfo.REASON_OTHER, exitDescription = "remove task"))
    }

    @Test
    fun skipsWithoutIntentOrRuntime() {
        assertFalse(decide(wanted = false))
        assertFalse(decide(oobeCompleted = false))
        assertFalse(decide(remoteClientMode = true))
        assertFalse(decide(installed = false))
    }

    @Test
    fun fallsBackToIntentWithoutExitReasons() {
        assertTrue(decide(exitReason = null))
        assertFalse(decide(wanted = false, exitReason = null))
    }

    @Test
    fun preparesEnvironmentOnlyWhenTheSchedulerWasRunning() {
        fun plan(wanted: Boolean = true, schedulerWasRunning: Boolean, exitReason: Int? = ApplicationExitInfo.REASON_LOW_MEMORY) =
            restorePlan(wanted, schedulerWasRunning, true, false, true, exitReason, null)

        assertEquals(RestorePlan.SESSION_AND_ENVIRONMENT, plan(schedulerWasRunning = true))
        assertEquals(RestorePlan.SESSION, plan(schedulerWasRunning = false))
        assertEquals(RestorePlan.NONE, plan(wanted = false, schedulerWasRunning = true))
        assertEquals(
            RestorePlan.NONE,
            plan(schedulerWasRunning = true, exitReason = ApplicationExitInfo.REASON_USER_REQUESTED),
        )
    }
}
