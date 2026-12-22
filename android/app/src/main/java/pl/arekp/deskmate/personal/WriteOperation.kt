package pl.arekp.deskmate.personal

import org.json.JSONArray
import org.json.JSONObject
import pl.arekp.deskmate.ai.ToolResult
import java.security.MessageDigest
import java.util.Base64

/** Oba magazyny obsługują tylko właściciela i płaskie argumenty narzędzi. */
internal class WriteOperation(val id: String, tool: String, args: JSONObject) {
    val fingerprint: String
    init {
        require(id.isNotBlank())
        val fields = JSONArray().put("owner").put(tool)
        for (key in args.keys().asSequence().sorted()) fields.put(key).put(args.get(key))
        fingerprint = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray())
        )
    }

    fun memoryResult(
        previous: JSONObject?, store: (JSONObject) -> Unit, write: () -> ToolResult
    ): ToolResult {
        if (previous != null) {
            if (previous.getString("hash") != fingerprint)
                return ToolResult.text("Konflikt identyfikatora operacji.", true)
            return ToolResult.text(previous.getString("result"), previous.getBoolean("error"))
        }
        // Wyniki zapisów zawierają tylko stały komunikat i opcjonalnie ID, nigdy treść.
        val result = write()
        store(JSONObject().put("hash", fingerprint).put("result", result.text).put("error", result.isError))
        return result
    }
}
