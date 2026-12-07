package app.kiro

/**
 * "Hinweis bei den anderen Agenten" (0.9): the top bar shows one agent, so it must still say that another one has news.
 * An agent has news when its turn FINISHED while another agent was on screen ([unseen]); looking at it clears that.
 * Memory only: after an app restart the list starts empty (the chats themselves are all in "Gespräche").
 */
object AgentAttention {
    /** [before]/[now]: the profiles with a running turn at the last and this look; [selected]: the agent on screen. */
    fun next(unseen: Set<String>, before: Set<String>, now: Set<String>, selected: String): Set<String> =
        (unseen + (before - now)) - selected

    /** The other agents that need a hint in the bar: busy or with a new answer, in the order of [Contacts.all]. */
    fun others(selected: String, busy: Set<String>, unseen: Set<String>): List<Contact> =
        Contacts.all.filter { it.profile != selected && (it.profile in busy || it.profile in unseen) }
}
