package com.azurpilot.ghio.provision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证热更后的当前版本和 AP 相同时跳过整包更新的规则。
 *
 * Verifies current versions after hot updates and skips full updates when AP commits match.
 */
class RuntimeUpdateCheckTest {
    private val oldCommit = "65b5c271b01d" + "a".repeat(28)
    private val currentCommit = "93844113db12" + "b".repeat(28)
    private val oldVersion = "${oldCommit.take(12)}-a283a2161a"
    private val latestVersion = "${currentCommit.take(12)}-77bde9b306"

    @Test
    fun `same AP commit ignores changed runtime build inputs from device logs`() {
        val installed = "93844113db12-a283a2161a"
        assertFalse(runtimeUpdateNeeded(installed, latestVersion))
        val result = RuntimeUpdateCheck(
            checked = true, installedVersion = installed, latestVersion = latestVersion,
        )
        assertFalse(result.available)
        assertFalse(result.commitOnly)
    }

    @Test
    fun `hot update uses current manifest commit with original deployed inputs`() {
        val current = runtimeVersionWithSource(oldVersion, oldVersion, currentCommit)
        assertEquals("93844113db12-a283a2161a", current)
        assertFalse(runtimeUpdateNeeded(current, latestVersion))
    }

    @Test
    fun `settled hot update clears cached update without replacing queried release`() {
        val before = RuntimeUpdateCheck(
            checked = true, installedVersion = oldVersion, latestVersion = latestVersion,
        )
        assertTrue(before.available)
        val after = before.copy(
            installedVersion = runtimeVersionWithSource(oldVersion, oldVersion, currentCommit),
        )
        assertEquals(latestVersion, after.latestVersion)
        assertFalse(after.available)
        assertFalse(after.commitOnly)
    }

    @Test
    fun `different AP commit with same inputs can use hot update`() {
        val result = RuntimeUpdateCheck(
            checked = true, installedVersion = oldVersion,
            latestVersion = "93844113db12-a283a2161a",
        )
        assertTrue(result.available)
        assertTrue(result.commitOnly)
    }

    @Test
    fun `different AP commit and inputs keeps full update available`() {
        val result = RuntimeUpdateCheck(
            checked = true, installedVersion = oldVersion, latestVersion = latestVersion,
        )
        assertTrue(result.available)
        assertFalse(result.commitOnly)
    }

    @Test
    fun `rollback restores update availability`() {
        val updated = RuntimeUpdateCheck(
            checked = true, installedVersion = "93844113db12-a283a2161a",
            latestVersion = latestVersion,
        )
        assertFalse(updated.available)
        assertTrue(updated.copy(installedVersion = oldVersion).available)
    }

    @Test
    fun `missing runtime still requires initial deployment`() {
        assertNull(runtimeVersionWithSource(null, oldVersion, currentCommit))
        assertTrue(runtimeUpdateNeeded(null, latestVersion))
    }

    @Test
    fun `invalid source or mismatched deployment retains original version`() {
        listOf(null, "", "null", "not-a-commit", currentCommit.take(12)).forEach { commit ->
            assertEquals(oldVersion, runtimeVersionWithSource(oldVersion, oldVersion, commit))
        }
        assertEquals(oldVersion, runtimeVersionWithSource(oldVersion, latestVersion, currentCommit))
    }

    @Test
    fun `legacy versions keep complete version comparison`() {
        assertEquals("legacy-image", runtimeVersionWithSource("legacy-image", "legacy-image", currentCommit))
        assertFalse(runtimeUpdateNeeded("legacy-image", "legacy-image"))
        assertTrue(runtimeUpdateNeeded("legacy-image", "legacy-image-next"))
        assertTrue(runtimeUpdateNeeded("legacy-image", latestVersion))
    }

    @Test
    fun `release equal to deployed image never rolls back hot updated source`() {
        // 设备实测：镜像 a1cf1b541a36 热更到 6e285a72，发布版仍是该镜像。
        val deployed = "a1cf1b541a36-9115218cfb"
        val installed = runtimeVersionWithSource(deployed, deployed, "6e285a72a43c" + "c".repeat(28))
        assertEquals("6e285a72a43c-9115218cfb", installed)
        assertFalse(runtimeUpdateNeeded(installed, deployed, deployed))
        val result = RuntimeUpdateCheck(
            checked = true, installedVersion = installed, latestVersion = deployed,
            deployedVersion = deployed,
        )
        assertFalse(result.available)
        assertFalse(result.commitOnly)
    }

    @Test
    fun `new release after a hot update is still offered`() {
        val installed = runtimeVersionWithSource(oldVersion, oldVersion, currentCommit)
        val sameInputs = "${"c".repeat(12)}-a283a2161a"
        val newInputs = RuntimeUpdateCheck(
            checked = true, installedVersion = installed, latestVersion = "${"c".repeat(12)}-77bde9b306",
            deployedVersion = oldVersion,
        )
        assertTrue(newInputs.available)
        assertFalse(newInputs.commitOnly)
        val newCommit = newInputs.copy(latestVersion = sameInputs)
        assertTrue(newCommit.available)
        assertTrue(newCommit.commitOnly)
    }

    @Test
    fun `fresh install without hot update keeps prior behavior`() {
        assertTrue(runtimeUpdateNeeded(oldVersion, latestVersion, oldVersion))
        assertFalse(runtimeUpdateNeeded(oldVersion, oldVersion, oldVersion))
        assertTrue(runtimeUpdateNeeded(null, latestVersion, null))
    }

    @Test
    fun `unchecked failed or missing release does not show update`() {
        val pending = RuntimeUpdateCheck(installedVersion = oldVersion, latestVersion = latestVersion)
        assertFalse(pending.available)
        assertFalse(pending.copy(checked = true, error = "network failed").available)
        assertFalse(pending.copy(checked = true, latestVersion = null).available)
        assertFalse(runtimeUpdateNeeded(oldVersion, null))
    }
}
