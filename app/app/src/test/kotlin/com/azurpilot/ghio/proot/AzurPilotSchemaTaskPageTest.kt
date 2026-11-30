package com.azurpilot.ghio.proot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证任务计划只为菜单里的任务提供配置页入口。
 *
 * Verifies that the task plan links only menu tasks to a config page.
 */
class AzurPilotSchemaTaskPageTest {
    private val schema = AzurPilotSchema(
        menu = listOf(
            AzurPilotMenuGroup(key = "Event", menu = "Event", page = "setting", tasks = listOf("Coalition", "CoalitionSp")),
            AzurPilotMenuGroup(key = "Tool", menu = "Tool", page = "tool", tasks = listOf("GemsFarming")),
        ),
        args = emptyMap(),
        translations = emptyMap(),
    )

    @Test
    fun `setting and tool tasks in the menu have a page`() {
        assertTrue(schema.hasTaskPage("Coalition"))
        assertTrue(schema.hasTaskPage("CoalitionSp"))
        assertTrue(schema.hasTaskPage("GemsFarming"))
    }

    @Test
    fun `tasks outside the menu have no page`() {
        assertFalse(schema.hasTaskPage("Unknown"))
        assertFalse(schema.hasTaskPage(""))
    }
}
