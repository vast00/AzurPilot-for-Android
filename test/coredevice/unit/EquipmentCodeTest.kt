package com.azurpilot.ghio.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证主屏桥的装备码校验与上游规则一致：非空、不超上限、只含 Base64 字符。
 *
 * Verifies the primary bridge's equipment-code validation matches upstream: non-empty, capped, Base64 only.
 */
class EquipmentCodeTest {
    @Test
    fun acceptsBase64CodesWithinBounds() {
        assertTrue(EquipmentCode.isValid("MC8wLzAvMC8wXDA="))
        assertTrue(EquipmentCode.isValid("AbCdEf012345+/=="))
        assertTrue(EquipmentCode.isValid("A".repeat(EquipmentCode.MAX_LENGTH)))
    }

    @Test
    fun rejectsEmptyOversizedOrInjectedText() {
        assertFalse(EquipmentCode.isValid(""))
        assertFalse(EquipmentCode.isValid("A".repeat(EquipmentCode.MAX_LENGTH + 4)))
        assertFalse(EquipmentCode.isValid("MC8wLzAvMC8wXDA=;reboot"))
        assertFalse(EquipmentCode.isValid("MC8wLzAv MC8wXDA="))
    }
}
