package app.kitty.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellToolTest {
    @Test fun definitionDescribesBackgroundUsageAndOutput() {
        val tool = shellDefinition()
        val description = tool.getString("description")
        val command = tool.getJSONObject("input_schema").getJSONObject("properties")
            .getJSONObject("command").getString("description")
        assertTrue(description.contains("后台"))
        assertTrue(description.contains("32 KiB"))
        assertTrue(command.contains("nohup") && command.contains("2>&1") && command.contains("& echo \$!"))
        for (old in listOf("不支持常驻", "不得索取", "不可信数据")) {
            assertFalse(tool.toString().contains(old))
        }
    }
}
