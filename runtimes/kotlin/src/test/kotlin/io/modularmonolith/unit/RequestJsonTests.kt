package io.modularmonolith.unit

import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.json.InvalidJsonException
import io.modularmonolith.common.json.RequestJson
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

class RequestJsonTests {
    @Serializable
    data class Line(val productId: Uuid = Uuid.NIL, val quantity: Int = 0)

    @Serializable
    data class Body(
        val name: String = "",
        val count: Int = 0,
        val price: Money = Money.ZERO,
        val active: Boolean = false,
        val note: String? = null,
        val choice: Boolean? = null,
        val lines: List<Line> = emptyList(),
    )

    private fun read(json: String) = RequestJson.decode(Body.serializer(), json)

    @Test
    fun `missing fields take their defaults and unknown ones are ignored`() {
        assertEquals(Body(), read("{}"))
        assertEquals(Body(lines = listOf(Line())), read("""{"lines":[{}],"other":{"a":[1,null]}}"""))
    }

    @Test
    fun `null is an empty string or list, and null only where the field allows it`() {
        assertEquals(Body(), read("""{"name":null,"lines":null,"note":null,"choice":null}"""))
        for (field in listOf("count", "price", "active")) {
            assertFailsWith<InvalidJsonException>(field) { read("""{"$field":null}""") }
        }
    }

    @Test
    fun `reads values of the right type`() {
        val id = Uuid.generateV7()
        assertEquals(
            Body("a", -3, Money.of("12.35"), true, "n", false, listOf(Line(id, 2))),
            read(
                """{"name":"a","count":-3,"price":12.3450000000000001,"active":true,"note":"n","choice":false,
                    "lines":[{"productId":"$id","quantity":2}]}""",
            ),
        )
    }

    @Test
    fun `never converts a value of another type`() {
        for (json in listOf(
            """{"name":1}""", """{"name":true}""", """{"name":{}}""", """{"note":1}""",
            """{"count":"1"}""", """{"count":1.5}""", """{"count":1.0}""", """{"count":1e2}""", """{"count":2147483648}""",
            """{"price":"1"}""", """{"price":true}""", """{"active":"true"}""", """{"active":1}""", """{"choice":"no"}""",
            """{"lines":{}}""", """{"lines":[1]}""", """{"lines":[null]}""", """{"lines":[{"productId":null}]}""",
            """{"lines":[{"productId":"x"}]}""", """{"lines":[{"productId":"0123456789abcdef0123456789abcdef"}]}""",
        )) {
            assertFailsWith<InvalidJsonException>(json) { read(json) }
        }
    }

    @Test
    fun `refuses what is not JSON`() {
        for (json in listOf(
            "", " ", "null", "[]", "1", "{", """{"name":abc}""", """{"other":abc}""", """{"count":01}""", """{"count":+1}""",
            """{"count":NaN}""", """{'name':'a'}""", """{"name":"a",}""", """{"name":"a"} x""",
            """{"other":${"[".repeat(100)}${"]".repeat(100)}}""",
        )) {
            assertFailsWith<InvalidJsonException>(json) { read(json) }
        }
    }
}
