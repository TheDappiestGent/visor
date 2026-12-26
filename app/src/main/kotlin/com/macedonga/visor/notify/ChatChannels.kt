package com.macedonga.visor.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How the person set each conversation of the SMS app in Android's notification settings: silenced, or a priority one.
 * Google Messages gives its own pins to no other app, so a priority conversation stands for a pinned one.
 */
@Singleton
class ChatChannels @Inject constructor(@ApplicationContext context: Context) {
    // The app's own id for each thread, as its notifications give it: a conversation's channel carries the same one.
    private val conversations = context.getSharedPreferences("chat_conversations", Context.MODE_PRIVATE)

    /** A notification of [thread] came with the app's [conversation] id. */
    fun saw(thread: String, conversation: String) {
        if (conversations.getString(thread, null) != conversation) conversations.edit().putString(thread, conversation).apply()
    }

    inner class Chat(private val name: String, private val conversation: String?, val muted: Boolean, val priority: Boolean) {
        /** Whether Android keeps this channel for one conversation, not for the whole app. */
        val own get() = conversation != null

        /** Whether this is the chat with [id], called [title], with the people [names] at [numbers]. */
        fun isFor(id: String, title: String, names: List<String>, numbers: List<String>): Boolean =
            conversation != null && (conversation == id || conversation == conversations.getString(id, null)) || name.isNotEmpty() && name == title || names.size > 1 && name.split(", ").toSet() == names.toSet() ||
                numbers.size == 1 && name.none(Char::isLetter) && RecentChats.sameNumber(name, numbers[0])
    }

    /** The SMS app's channels, while the notification listener is up. Android gives them only to a companion app. */
    @Volatile var source: (() -> List<NotificationChannel>)? = null

    /** The SMS app's channels, or why there are none. */
    fun read(): Result<List<Chat>> = runCatching {
        val read = source ?: error("no notification access")
        read().map {
            Chat(it.name?.toString().orEmpty(), it.conversationId, it.importance < NotificationManager.IMPORTANCE_DEFAULT, it.isImportantConversation)
        }
    }
}
