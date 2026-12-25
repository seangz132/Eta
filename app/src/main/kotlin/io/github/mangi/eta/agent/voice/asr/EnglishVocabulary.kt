package io.github.mangi.eta.agent.voice.asr

import java.util.Locale

/**
 * Built-in English glossary used to normalize dictated commands before the agent runs.
 * Matching is case-insensitive and prefers longer phrases so "google maps" wins over "maps".
 */
internal object EnglishVocabulary {
    val BUILTIN_TERMS: List<String> = listOf(
        "Gmail", "Chrome", "Google Maps", "Google", "Waze", "YouTube", "Spotify",
        "DoorDash", "Uber", "Lyft", "Messages", "WhatsApp", "Discord", "Slack",
        "X", "Grok", "Gemini", "Gemma", "Pixel", "Wi-Fi", "Bluetooth", "Do Not Disturb",
        "Play Store", "Google Play", "Photos", "Calendar", "Clock", "Settings",
        "Phone", "Contacts", "Camera", "Files", "Drive", "Meet", "ChatGPT", "OpenAI",
        "Anthropic", "Claude", "Copilot", "Outlook", "Teams", "Zoom", "Telegram",
        "Signal", "Instagram", "Facebook", "TikTok", "Reddit", "Netflix", "Amazon",
        "Maps", "Waze", "Android Auto", "Assistant", "Eta", "hotspot", "airplane mode",
        "flashlight", "brightness", "volume", "alarm", "timer", "screenshot",
        "navigate home", "navigate to work", "call mom", "text", "directions",
        "play music", "pause music", "next song", "previous song", "read notifications",
        "open settings", "turn on Wi-Fi", "turn off Wi-Fi", "turn on Bluetooth",
        "turn off Bluetooth", "enable Do Not Disturb", "disable Do Not Disturb",
    )

    private val ALIASES: Map<String, String> = mapOf(
        "g mail" to "Gmail",
        "gee mail" to "Gmail",
        "google mail" to "Gmail",
        "you tube" to "YouTube",
        "what's app" to "WhatsApp",
        "whats app" to "WhatsApp",
        "door dash" to "DoorDash",
        "wi fi" to "Wi-Fi",
        "wifi" to "Wi-Fi",
        "blue tooth" to "Bluetooth",
        "do not disturb" to "Do Not Disturb",
        "dnd" to "Do Not Disturb",
        "google map" to "Google Maps",
        "playstore" to "Play Store",
        "play store" to "Play Store",
        "chat gpt" to "ChatGPT",
        "tik tok" to "TikTok",
        "linked in" to "LinkedIn",
    )

    fun normalize(transcript: String, customTerms: List<String> = emptyList()): String {
        var text = transcript.trim()
        if (text.isEmpty()) return transcript
        val replacements = buildList {
            ALIASES.forEach { (alias, canonical) -> add(alias to canonical) }
            (BUILTIN_TERMS + customTerms.map { it.trim() }.filter { it.isNotEmpty() })
                .distinctBy { it.lowercase(Locale.US) }
                .forEach { term -> add(term.lowercase(Locale.US) to term) }
        }.sortedByDescending { it.first.length }

        replacements.forEach { (needle, canonical) ->
            val pattern = Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(needle)}(?![A-Za-z0-9])")
            text = pattern.replace(text, canonical)
        }
        return text
    }
}
