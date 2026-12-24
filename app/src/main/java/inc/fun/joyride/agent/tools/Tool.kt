package inc.`fun`.joyride.agent.tools

import inc.`fun`.joyride.agent.core.ToolSpec
import inc.`fun`.joyride.agent.core.json
import org.json.JSONArray
import org.json.JSONObject

/** What a tool returns. [changedScreen] tells the engine to verify the screen afterwards. */
data class ToolResult(
    val ok: Boolean,
    val text: String,
    val changedScreen: Boolean = false,
    val finish: Boolean = false,
    val askUser: Boolean = false,
)

interface Tool {
    val spec: ToolSpec
    val group: String
    /** Asks the user before running, regardless of arguments. */
    val alwaysConfirm: Boolean get() = false
    /** A short line for the live status, e.g. "Tapping Search". */
    fun describe(args: JSONObject): String = spec.name
    /** A reason to confirm for these arguments, or null. Called before [run]. */
    suspend fun sensitivity(args: JSONObject): String? = null
    suspend fun run(args: JSONObject): ToolResult
}

/** Tiny schema builder that emits only keywords every provider accepts. */
class Schema {
    private val props = JSONObject()
    private val required = JSONArray()
    fun int(name: String, desc: String, req: Boolean = true) = prop(name, json("type" to "integer", "description" to desc), req)
    fun str(name: String, desc: String, req: Boolean = true, enum: List<String>? = null) =
        prop(name, json("type" to "string", "description" to desc).apply { enum?.let { put("enum", JSONArray(it)) } }, req)
    fun bool(name: String, desc: String, req: Boolean = false) = prop(name, json("type" to "boolean", "description" to desc), req)
    private fun prop(name: String, o: JSONObject, req: Boolean): Schema {
        props.put(name, o); if (req) required.put(name); return this
    }
    fun build(): JSONObject = json("type" to "object", "properties" to props).apply { if (required.length() > 0) put("required", required) }
}

fun spec(name: String, desc: String, schema: Schema.() -> Unit = {}) = ToolSpec(name, desc, Schema().apply(schema).build())

fun JSONObject.intOrNull(name: String): Int? = if (has(name) && !isNull(name)) optInt(name) else null
