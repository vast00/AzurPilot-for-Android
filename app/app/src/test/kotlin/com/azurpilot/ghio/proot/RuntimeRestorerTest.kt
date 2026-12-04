package com.azurpilot.ghio.proot

import android.app.ApplicationExitInfo
import com.azurpilot.ghio.proot.RuntimeRestorer.Companion.shouldRestoreRuntime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证进程被系统杀掉后只在应当恢复时拉起 Runtime。
 *
 * Verifies the Runtime is restored after a system kill only when it should be.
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
}
