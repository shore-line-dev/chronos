package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.fromJson
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.model.toJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TaskDataJsonTest {

    @Test
    fun testBasicSerializationAndDeserialization() {
        val original = taskDataOf(
            "str" to "value",
            "int" to 123,
            "long" to 9876543210L,
            "double" to 2.718,
            "bool" to true
        )
        val json = original.toJson()
        val restored = TaskData.fromJson(json)

        assertEquals("value", restored.getString("str"))
        assertEquals(123, restored.getInt("int", 0))
        assertEquals(9876543210L, restored.getLong("long", 0L))
        assertEquals(2.718, restored.getDouble("double", 0.0))
        assertEquals(true, restored.getBoolean("bool", false))
    }

    @Test
    fun testSpecialCharacters() {
        val original = taskDataOf(
            "quote" to "Hello \"World\"",
            "multiline" to "Line 1\nLine 2\r\nLine 3",
            "slash" to "C:\\path\\to\\dir"
        )
        val json = original.toJson()
        val restored = TaskData.fromJson(json)

        assertEquals("Hello \"World\"", restored.getString("quote"))
        assertEquals("Line 1\nLine 2\r\nLine 3", restored.getString("multiline"))
        assertEquals("C:\\path\\to\\dir", restored.getString("slash"))
    }

    @Test
    fun testNestedAndNullValuesIgnoredGracefully() {
        val jsonWithNested = """
            {
                "validKey": "validValue",
                "intKey": 42,
                "nullKey": null,
                "nestedObj": { "inner": "data" },
                "nestedArr": [1, 2, 3]
            }
        """.trimIndent()

        val restored = TaskData.fromJson(jsonWithNested)
        assertEquals("validValue", restored.getString("validKey"))
        assertEquals(42, restored.getInt("intKey", 0))
        assertEquals(null, restored.getString("nullKey"))
        assertEquals(null, restored.getString("nestedObj"))
        assertEquals(null, restored.getString("nestedArr"))
    }

    @Test
    fun testEmptyAndMalformedJson() {
        assertTrue(TaskData.fromJson("").isEmpty())
        assertTrue(TaskData.fromJson("   ").isEmpty())
        assertTrue(TaskData.fromJson("not-a-json").isEmpty())
        assertTrue(TaskData.fromJson("{invalid json").isEmpty())
    }

    @Test
    fun testVeryLargeValues() {
        val largeString = "a".repeat(100_000)
        val original = taskDataOf(
            "large" to largeString,
            "int" to 99999
        )
        val json = original.toJson()
        val restored = TaskData.fromJson(json)

        assertEquals(largeString, restored.getString("large"))
        assertEquals(99999, restored.getInt("int", 0))
    }

    @Test
    fun testUnicodeCharacters() {
        val unicodePayload = "🚀 Hello 世界 مرحبا بالعالم äöüß ∑ π"
        val original = taskDataOf(
            "unicodeKey" to unicodePayload,
            "emojiOnly" to "🔥🎉🤖💯"
        )
        val json = original.toJson()
        val restored = TaskData.fromJson(json)

        assertEquals(unicodePayload, restored.getString("unicodeKey"))
        assertEquals("🔥🎉🤖💯", restored.getString("emojiOnly"))
    }

    @Test
    fun testDeeplyNestedStructuresIgnoredWithoutCrashing() {
        val complexJson = """
            {
                "scalar": "valid",
                "nestedObject": {
                    "level1": {
                        "level2": {
                            "array": [1, {"deep": true}, [2, 3]]
                        }
                    }
                },
                "nestedArray": [
                    {"a": 1},
                    {"b": [2, 3, 4]}
                ],
                "validNumber": 42
            }
        """.trimIndent()

        val restored = TaskData.fromJson(complexJson)
        assertEquals("valid", restored.getString("scalar"))
        assertEquals(42, restored.getInt("validNumber", 0))
        assertEquals(null, restored.getString("nestedObject"))
        assertEquals(null, restored.getString("nestedArray"))
    }

    @Test
    fun testPrimitiveListsAndDslBuilders() {
        val original =
            io.github.shorelinedev.chronos.task.request.buildTaskData {
                put("title", "batch")
                putStringList("ids", listOf("a", "b", "c"))
                putIntList("counts", listOf(1, 2, 3))
                putLongList("timestamps", listOf(100L, 200L))
                putDoubleList("scores", listOf(1.5, 2.5))
                putBooleanList("flags", listOf(true, false))
            }

        val json = original.toJson()
        val restored = TaskData.fromJson(json)

        assertEquals("batch", restored.getString("title"))
        assertEquals(listOf("a", "b", "c"), restored.getStringList("ids"))
        assertEquals(listOf(1, 2, 3), restored.getIntList("counts"))
        assertEquals(listOf(100L, 200L), restored.getLongList("timestamps"))
        assertEquals(listOf(1.5, 2.5), restored.getDoubleList("scores"))
        assertEquals(listOf(true, false), restored.getBooleanList("flags"))

        val merged = original.mergeWith(taskDataOf("title" to "override", "extra" to 7))
        assertEquals("override", merged.getString("title"))
        assertEquals(7, merged.getInt("extra", 0))
        assertEquals(listOf("a", "b", "c"), merged.getStringList("ids"))
    }
}
