package com.azurpilot.ghio.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证两条桥共用的装备码校验只放行有界的 Base64 文本。
 *
 * Verifies the equipment-code validation shared by both bridges accepts only bounded Base64 text.
 */
class EquipmentCodeTest {
    @Test
    fun acceptsBase64CodesWithinBounds() {
        assertTrue(EquipmentCode.isValid("MC8wLzAvMC8wXDA="))
        assertTrue(EquipmentCode.isValid("AbCdEf012345+/=="))
        assertTrue(EquipmentCode.isValid("A".repeat(EquipmentCode.MAX_LENGTH)))
    }

    @Test
    fun rejectsShortMisalignedOversizedOrInjectedText() {
        assertFalse(EquipmentCode.isValid(""))
        assertFalse(EquipmentCode.isValid("MC8wLzAvMC8w"))
        assertFalse(EquipmentCode.isValid("MC8wLzAvMC8wXDA"))
        assertFalse(EquipmentCode.isValid("A".repeat(EquipmentCode.MAX_LENGTH + 4)))
        assertFalse(EquipmentCode.isValid("MC8wLzAvMC8wXDA=;reboot"))
        assertFalse(EquipmentCode.isValid("MC8wLzAv MC8wXDA="))
    }
}
