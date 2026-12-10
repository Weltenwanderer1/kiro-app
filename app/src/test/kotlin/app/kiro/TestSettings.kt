package app.kiro

import app.kiro.data.Settings

/**
 * Most flow tests describe an owner who updated from 0.9.x: the three agents, push on at the old port with the old topics.
 * A fresh 0.10 install starts empty instead (see SettingsMigration), so these tests say what they assume.
 */
fun Settings.as0912Owner(): Settings = apply {
    agentsAll = false
    pushEnabled = true
    pushPort = 2586
    pushTopic = "kiro"
    pushActionTopic = "kiro-act"
}
