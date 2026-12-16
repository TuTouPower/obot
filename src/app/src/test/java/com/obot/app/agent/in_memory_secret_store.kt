package com.obot.app.agent

internal class InMemorySecretStore : SecretStore {
    val values = mutableMapOf<String, String>()
    override fun read(key: String): String? = values[key]

    override fun write(key: String, value: String) {
        values[key] = value
    }
}
