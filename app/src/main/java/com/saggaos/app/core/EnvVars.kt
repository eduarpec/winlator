/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core

/**
 * Ordered environment variable container derived from Winlator's EnvVars.
 * Used to configure native processes (libllama_server.so and libproot.so).
 */
class EnvVars() : Iterable<String> {

    private val data = LinkedHashMap<String, String>()

    constructor(serialized: String?) : this() {
        putAll(serialized)
    }

    fun put(name: String, value: Any): EnvVars {
        if (name.isNotBlank()) {
            data[name.trim()] = value.toString()
        }
        return this
    }

    fun putAll(items: Array<String>?) {
        items?.forEach { item ->
            val idx = item.indexOf('=')
            if (idx > 0) {
                val key = item.substring(0, idx).trim()
                val value = item.substring(idx + 1)
                if (key.isNotEmpty()) data[key] = value
            }
        }
    }

    fun putAll(serialized: String?) {
        if (serialized.isNullOrBlank()) return
        putAll(serialized.trim().split(Regex("\\s+")).toTypedArray())
    }

    fun putAll(other: EnvVars) {
        data.putAll(other.data)
    }

    fun get(name: String): String = data[name].orEmpty()

    fun has(name: String): Boolean = data.containsKey(name)

    fun remove(name: String) {
        data.remove(name)
    }

    fun clear() {
        data.clear()
    }

    fun isEmpty(): Boolean = data.isEmpty()

    fun toMap(): Map<String, String> = LinkedHashMap(data)

    fun toStringArray(): Array<String> =
        data.entries.map { (k, v) -> "$k=$v" }.toTypedArray()

    fun applyTo(processBuilder: ProcessBuilder) {
        val env = processBuilder.environment()
        data.forEach { (k, v) -> env[k] = v }
    }

    override fun iterator(): Iterator<String> = data.keys.iterator()

    override fun toString(): String = toStringArray().joinToString(" ")
}
