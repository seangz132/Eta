package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.terminal.files.FileToolSearch
import org.json.JSONArray
import org.json.JSONObject

internal object AgentFileToolCatalog {
    val names = setOf("read_file", "write_file", "edit_file", "stat_file", "list_directory", "glob_files", "grep_files")

    fun appendTo(tools: JSONArray) {
        tools.put(tool("read_file", "Read UTF-8 text. If the path is known, read it directly. The returned next_offset_bytes is the exact continuation position; pass expected_revision when continuing. start_line is supported for positioning. Very long lines can be read in segments; use the matching media tool for binary files.", properties()
            .put("path", path())
            .put("offset_bytes", integer("Byte start offset; default 0. For continuation, use the previous next_offset_bytes; do not compute it yourself.", 0))
            .put("max_bytes", integer("Per-call text byte budget; default 16000. Larger values are accepted for older callers, but at most 16000 bytes are actually returned.", 4, 262144))
            .put("start_line", integer("Optional 1-based line number. When reading by line, omit offset_bytes or set it to 0. Long-range positioning is limited by the scan budget; check start_line_reached.", 1))
            .put("max_lines", integer("Maximum number of lines to return; default 200. A single very long line is also limited by the byte budget.", 1, 2000))
            .put("expected_revision", revision()), listOf("path")))
        tools.put(tool("write_file", "Create, fully overwrite, or append a UTF-8 file; parent directories are created. Use edit_file for partial edits. expected_revision can prevent overwriting a file that has changed. atomic reports whether the backend replaced the file atomically.", properties()
            .put("path", path()).put("content", text("Full file content or append content; at most 512 KiB after UTF-8 encoding.", 524288))
            .put("append", JSONObject().put("type", "boolean").put("default", false))
            .put("expected_revision", revision()), listOf("path", "content")))
        tools.put(tool("edit_file", "Exactly replace old_text in a UTF-8 file of at most 512 KiB. By default the match must be unique. If the text is not found or matches more than once, nothing is written; re-read the file or add more context. The old content is checked again before writing. atomic does not mean the file is exclusive against other programs.", properties()
            .put("path", path()).put("old_text", text("Must match the old file content exactly and cannot be empty.", 524288).put("minLength", 1))
            .put("new_text", text("Replacement content; an empty string deletes the matched snippet.", 524288))
            .put("replace_all", JSONObject().put("type", "boolean").put("default", false))
            .put("expected_revision", revision()), listOf("path", "old_text", "new_text")))
        tools.put(tool("stat_file", "Look up the canonical path, type, size, and revision of a known file or directory without reading its contents.", properties()
            .put("path", path()), listOf("path")))
        tools.put(tool("list_directory", "Page through immediate children and return structured entries plus next_offset. The next page must use the same path, next_offset, and expected_revision. Listing is complete only when has_more=false.", properties()
            .put("path", path()).put("show_hidden", JSONObject().put("type", "boolean").put("default", false))
            .put("limit", integer("Raw directory page size; default 80. Hidden-item filtering may return fewer than this.", 1, 200))
            .put("offset", integer("Directory enumeration position; default 0. For continuation, use next_offset.", 0))
            .put("expected_revision", revision()), emptyList()))
        tools.put(tool("glob_files", "Recursively find files in the working directory by path pattern. Supports *, ?, and **. Hidden directories are skipped by default, and directory links are not followed. Results are bounded. Continue with the cursor unchanged. When partial=true, do not claim that every file has been searched.", properties()
            .put("path", path()).put("pattern", text("Pattern relative to the search directory, for example **/*.json.", 500).put("minLength", 1))
            .put("limit", integer("Maximum number of entries to return; default 80.", 1, 200))
            .put("cursor", text("Opaque continuation cursor from the previous query; keep all query conditions unchanged.", FileToolSearch.MAX_CURSOR_CHARS))
            .put("include_hidden", JSONObject().put("type", "boolean").put("default", false)), listOf("pattern")))
        tools.put(tool("grep_files", "Search UTF-8 text in the working directory for literal text and return path, line number, and matching line. Case-sensitive by default. Does not depend on system rg. Scans in segments by entry and byte budget and can continue with a cursor. Binary and inaccessible items are skipped, and incomplete coverage is reported.", properties()
            .put("path", path()).put("query", text("Literal text to find; this is not a regular expression.", 500).put("minLength", 1))
            .put("glob", text("File pattern relative to the directory; default **/*.", 500))
            .put("limit", integer("Maximum number of matches to return; default 50.", 1, 200))
            .put("cursor", text("Continuation cursor from the previous query; keep all query conditions unchanged.", FileToolSearch.MAX_CURSOR_CHARS))
            .put("case_sensitive", JSONObject().put("type", "boolean").put("default", true))
            .put("include_hidden", JSONObject().put("type", "boolean").put("default", false)), listOf("query")))
    }

    private fun properties(): JSONObject = JSONObject()
        .put("environment", JSONObject().put("type", "string").put("enum", JSONArray(listOf("android", "linux")))
            .put("description", "Environment the path belongs to (default android; Linux paths must pass linux; do not use host rootfs paths)."))
        .put("identity", JSONObject().put("type", "string").put("enum", JSONArray(listOf("user", "root")))
            .put("description", "Optional host identity (android defaults to root when Root is granted, otherwise user; linux is decided by the backend)."))
        .put("cwd", text("Optional working directory; defaults to the current environment workspace.", 4096))

    private fun path(): JSONObject = text("Absolute filesystem path, or a path relative to cwd (content URIs are not supported).", 4096)
    private fun revision(): JSONObject = text("revision returned last time (do not mix across environments or identities).", 256)
    private fun text(description: String, max: Int): JSONObject = JSONObject().put("type", "string").put("description", description).put("maxLength", max)
    private fun integer(description: String, minimum: Int, maximum: Int? = null): JSONObject =
        JSONObject().put("type", "integer").put("description", description).put("minimum", minimum)
            .also { if (maximum != null) it.put("maximum", maximum) }

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", properties)
            .put("additionalProperties", false).put("required", JSONArray(required))
        return AgentToolSchema.function(name, description, schema)
    }
}
