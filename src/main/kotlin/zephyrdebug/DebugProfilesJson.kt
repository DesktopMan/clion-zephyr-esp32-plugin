package zephyrdebug

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure read-modify-write of the CLion debug profile JSON format
 * (https://www.jetbrains.com/help/clion/debug-profiles.html):
 * `{"debug-profiles": [ {"id": ..., "type": ..., "name": ..., <type specific keys>} ]}`.
 * Profiles we don't own are preserved as-is.
 */
object DebugProfilesJson {
    private const val KEY = "debug-profiles"

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    /** Returns the new file content, or null if [existing] already contains exactly this state. */
    fun upsert(existing: String?, profile: JsonObject): String? =
        update(existing) { profiles ->
            val id = profile.id()
            val index = profiles.indexOfFirst { it.id() == id }
            if (index >= 0) profiles[index] = profile else profiles.add(profile)
        }

    /** Removes the profile with [id]; returns null if nothing changed. */
    fun remove(existing: String?, id: String): String? =
        update(existing) { profiles -> profiles.removeAll { it.id() == id } }

    private fun update(existing: String?, change: (MutableList<JsonElement>) -> Unit): String? {
        val root: JsonObject = if (existing.isNullOrBlank()) JsonObject(emptyMap())
        else json.parseToJsonElement(existing) as? JsonObject
            ?: throw IllegalArgumentException("debug profiles file is not a JSON object")
        val before = (root[KEY] as? JsonArray).orEmpty()
        val profiles = before.toMutableList()
        change(profiles)
        if (profiles == before && !existing.isNullOrBlank()) return null
        val updated = JsonObject(root.toMutableMap().apply { put(KEY, JsonArray(profiles)) })
        return json.encodeToString(JsonElement.serializer(), updated) + "\n"
    }

    private fun JsonElement.id(): String? =
        (this as? JsonObject)?.get("id")?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
}
