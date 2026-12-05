package app.kiro.actions

import app.kiro.push.NtfyMessage

/**
 * Messages exactly as `~/.hermes/scripts/kiro-phone.py <type> ... --dry-run` prints them (spaces after `:` and `,`),
 * plus the first real probe of the server (docs/SPEC-0.4.md, live example, `media pause`).
 */
object ActionFixtures {
    /** The server's clock in the fixtures: `created`. `expires` is 600 s later (the script's TTL). */
    const val CREATED = 1796482225L
    const val EXPIRES = CREATED + 600

    private fun env(id: String, type: String, params: String, v: String = "1", created: Long = CREATED, expires: Long = EXPIRES) =
        """{"v": $v, "id": "$id", "type": "$type", "created": $created, "expires": $expires, "params": $params}"""

    val timer = env("94d92853-cd05-46e3-909c-c9163f405a34", "timer", """{"seconds": 600, "label": "Nudeln"}""")
    val timerNoLabel = env("8c1d0575-fbb1-4fa8-9b79-e4cc8c206e65", "timer", """{"seconds": 45, "label": ""}""")
    val alarm = env("46a0a968-167e-4a59-a53d-6a8b68a5caf6", "alarm", """{"hour": 6, "minute": 30, "days": ["mo", "di", "mi"], "label": "Aufstehen"}""")
    val alarmOnce = env("2dc73651-9b49-425a-be78-65742745cc18", "alarm", """{"hour": 7, "minute": 5, "days": [], "label": ""}""")
    val navigateWalk = env("b159f3ef-ad1d-458d-be58-7b46c95b3755", "navigate", """{"to": "Albertgasse 18, 1080 Wien", "mode": "walk"}""")
    val navigateTransit = env("e18263ef-97f6-42cc-b2b1-aca38a45697e", "navigate", """{"to": "Wien", "mode": "transit"}""")
    val openApp = env("c0767ca6-ca5a-493b-a763-90627aab1238", "open_app", """{"app": "Spotify"}""")
    val openUrl = env("63c664d4-3e1c-4f94-9027-add1d420f470", "open_url", """{"url": "https://example.org/a?b=c"}""")
    val torchOn = env("6afd9b0c-7ef3-4c4a-b68d-f2e835ac85fe", "torch", """{"on": true}""")
    val torchOff = env("4a7df498-76a6-43a6-8b74-0212774d230d", "torch", """{"on": false}""")
    val mediaPause = env("39e1b0f2-5c7e-4c1e-9b7a-0d6f3a8e2c11", "media", """{"cmd": "pause"}""")
    val dial = env("93f2f922-5d6c-479a-8f0e-cb44493472d3", "dial", """{"number": "+43 1 234567"}""")
    val smsDraft = env("c007ee15-1c77-4da6-b0e7-9226b67ad296", "sms_draft", """{"to": "+436641234567", "text": "Hallo Käse"}""")
    val dndOn60 = env("3e897836-9454-47d4-900a-696a6f5dc19d", "dnd", """{"on": true, "minutes": 60}""")
    val dndOnOpen = env("6bf5500e-7779-4655-9370-fcd105fce888", "dnd", """{"on": true, "minutes": null}""")
    val dndOff = env("70269c54-fa7a-4aae-aa68-ae9d401fcd70", "dnd", """{"on": false, "minutes": null}""")

    /** All of the above that are valid. */
    val all = listOf(
        timer, timerNoLabel, alarm, alarmOnce, navigateWalk, navigateTransit, openApp, openUrl, torchOn, torchOff,
        mediaPause, dial, smsDraft, dndOn60, dndOnOpen, dndOff,
    )

    /** Builds a message of [type] with raw [params] JSON, for the limit tests. */
    fun make(type: String, params: String, id: String = "t-${type}-${params.hashCode()}", expires: Long = EXPIRES) = env(id, type, params, expires = expires)

    /** The ntfy event around it, as the live server sends it for topic `kiro-act` (message is a JSON string). */
    fun ntfyLine(ntfyId: String, action: String, topic: String = "kiro-act"): String {
        val escaped = action.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"id":"$ntfyId","time":$CREATED,"event":"message","topic":"$topic","title":"Kiro-Aktion","message":"$escaped","tags":["kiro-act"]}"""
    }

    fun message(ntfyId: String, action: String, topic: String = "kiro-act", time: Long = CREATED) =
        NtfyMessage(ntfyId, time, "Kiro-Aktion", action, 3, topic)
}
