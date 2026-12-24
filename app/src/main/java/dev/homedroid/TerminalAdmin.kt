package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Dashboard API for the web terminal: the session log the terminal daemon writes, and the
 * command history of the phone's shell and of Alpine's.
 */
class TerminalAdmin(private val paths: Paths, private val alpine: Alpine) {
    private val alpineHistory get() = File(alpine.root, "root/.ash_history")

    fun handle(r: Request, seg: List<String>): Response = when {
        r.method == "GET" && seg == listOf("sessions") -> Response.json(JSONArray(
            tail(paths.sessionLog, 200).asReversed().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
        ))
        r.method == "DELETE" && seg == listOf("sessions") -> { paths.sessionLog.delete(); Response.ok() }
        r.method == "GET" && seg == listOf("history") -> Response.json(
            JSONObject()
                .put("phone", jsonArray(tail(paths.shellHistory, 200).asReversed().map { line ->
                    val t = line.substringBefore(' ').toLongOrNull()
                    JSONObject().put("time", t ?: JSONObject.NULL).put("command", if (t != null) line.substringAfter(' ') else line)
                }))
                .put("alpine", jsonArray(tail(alpineHistory, 200).asReversed().map { JSONObject().put("command", it) }))
        )
        r.method == "DELETE" && seg == listOf("history") -> {
            paths.shellHistory.delete()
            alpineHistory.delete()
            Response.ok()
        }
        else -> Response.error(404, "no such endpoint")
    }

    private fun tail(f: File, n: Int): List<String> =
        if (!f.exists()) emptyList() else f.readLines().filter { it.isNotBlank() }.takeLast(n)
}
