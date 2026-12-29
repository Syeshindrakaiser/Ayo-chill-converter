package com.example.database

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses JSON files (array of objects or single object) into header + row lists
 * so both MariaDB and SQLite modes can import .json datasets directly.
 */
object JsonTableImporter {

    fun parseToTableRows(rawJson: String): List<List<String>> {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()

        val objects = mutableListOf<JSONObject>()
        when {
            trimmed.startsWith("[") -> {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    when (item) {
                        is JSONObject -> objects.add(item)
                        else -> objects.add(JSONObject().put("value", item?.toString() ?: "NULL"))
                    }
                }
            }
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                // Support common wrapper like { "data": [ ... ] } or { "rows": [ ... ] }
                val wrappedKey = listOf("data", "rows", "items", "records", "results")
                    .firstOrNull { obj.optJSONArray(it) != null }
                if (wrappedKey != null && obj.length() <= 3) {
                    val arr = obj.getJSONArray(wrappedKey)
                    for (i in 0 until arr.length()) {
                        val item = arr.opt(i)
                        if (item is JSONObject) objects.add(item)
                        else objects.add(JSONObject().put("value", item?.toString() ?: "NULL"))
                    }
                } else {
                    objects.add(obj)
                }
            }
            else -> throw IllegalArgumentException("JSON must be an object or array of objects.")
        }

        if (objects.isEmpty()) return emptyList()

        val keyOrder = linkedSetOf<String>()
        for (obj in objects) {
            val keys = obj.keys()
            while (keys.hasNext()) keyOrder.add(keys.next())
        }
        val headers = keyOrder.toList()
        val rows = mutableListOf<List<String>>()
        rows.add(headers)
        for (obj in objects) {
            rows.add(
                headers.map { key ->
                    if (!obj.has(key) || obj.isNull(key)) ""
                    else obj.get(key).toString()
                }
            )
        }
        return rows
    }
}
