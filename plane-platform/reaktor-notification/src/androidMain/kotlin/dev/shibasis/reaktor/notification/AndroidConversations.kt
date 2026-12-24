package dev.shibasis.reaktor.notification

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

internal const val ConversationTag = "reaktor.conversation"
private const val SelfKey = "reaktor.self"
private const val ConversationShortcutCategory = "android.shortcut.conversation"
private const val MaxConversationMessages = 15
private const val MessageIdExtraKey = "reaktor.notification.messageId"
private const val EpochSecondsCutoff = 10_000_000_000L

internal fun AndroidNotificationRenderer.clearConversation(id: String) {
    context.cancelConversation(id)
}

internal fun Context.cancelConversation(id: String) {
    getSystemService(NotificationManager::class.java).cancel(ConversationTag, id.notificationRequestCode())
}

internal suspend fun AndroidNotificationRenderer.showConversation(
    request: LocalNotificationRequest,
    sender: NotificationPerson,
    conversation: NotificationConversation,
): LocalNotificationId {
    val shown = LocalNotificationId(request.id)
    if (conversation.id == NotificationFocus.conversation && inForeground()) return shown
    val channelId = request.android?.channelId ?: request.categoryId
    channelRegistry.ensure(channelId)
    if (!canPost()) return shown

    val envelope = request.toEnvelope()
    val avatar = avatars.of(sender)
    val icon = IconCompat.createWithBitmap(avatar)
    val person = Person.Builder().setKey(sender.id).setName(sender.name).setIcon(icon).build()
    val code = conversation.id.notificationRequestCode()
    val manager = context.getSystemService(NotificationManager::class.java)
    val style = buildMessagingStyle(manager, code, request, person, conversation)
    publishShortcut(conversation, person, icon, envelope)

    val smallIcon = resolveSmallIcon(request)
    val groupKey = request.android?.groupKey ?: request.content.groupId ?: "$ConversationTag.$channelId"
    val builder = NotificationCompat.Builder(context, channelId)
        .setSmallIcon(smallIcon)
        .setLargeIcon(avatar)
        .setStyle(style)
        .setShortcutId(conversation.id)
        .setLocusId(LocusIdCompat(conversation.id))
        .setGroup(groupKey)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setContentIntent(tapPendingIntent(envelope))
        .setDeleteIntent(responsePendingIntent(envelope, actionId = "dismiss", dismissed = true))
        .setAutoCancel(true)
        .setOnlyAlertOnce(request.android?.onlyAlertOnce == true)
        .setShowWhen(true)
    request.content.badge?.takeIf { it >= 0 }?.let(builder::setNumber)
    request.android?.colorArgb?.let { builder.setColor(it.toInt()) }
    when (request.content.sound) {
        NotificationSound.Default -> builder.setDefaults(NotificationCompat.DEFAULT_SOUND)
        NotificationSound.Silent -> builder.setSilent(true)
        is NotificationSound.Named -> Unit
    }
    (request.android?.actions ?: emptyList()).forEach { action ->
        val button = NotificationCompat.Action.Builder(smallIcon, action.title, actionPendingIntent(envelope, action))
        if (action.kind == NotificationActionKind.TextInput) {
            val input = action.textInput ?: NotificationTextInputOptions()
            button.addRemoteInput(RemoteInput.Builder(input.resultKey).setLabel(input.placeholder).build())
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
        }
        builder.addAction(button.build())
    }
    manager.notify(ConversationTag, code, builder.build())
    return shown
}

private fun AndroidNotificationRenderer.buildMessagingStyle(
    manager: NotificationManager,
    code: Int,
    request: LocalNotificationRequest,
    person: Person,
    conversation: NotificationConversation,
): NotificationCompat.MessagingStyle {
    val earlier = manager.activeNotifications
        .firstOrNull { it.tag == ConversationTag && it.id == code }
        ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
    val previous = earlier?.messages?.firstOrNull { it.extras.getString(MessageIdExtraKey) == request.id }
    val selfUser = earlier?.user ?: Person.Builder().setKey(SelfKey).setName(config.selfName).build()
    val style = NotificationCompat.MessagingStyle(selfUser)
    earlier?.messages
        .orEmpty()
        .filter { it.extras.getString(MessageIdExtraKey) != request.id }
        .takeLast(MaxConversationMessages - 1)
        .forEach(style::addMessage)
    val timestamp = request.messageTimestampMillis(previous?.timestamp)
    style.addMessage(
        NotificationCompat.MessagingStyle.Message(request.content.body, timestamp, person).apply {
            extras.putString(MessageIdExtraKey, request.id)
        },
    )
    if (conversation.group) {
        style.setConversationTitle(conversation.title)
        style.setGroupConversation(true)
    }
    return style
}

private fun LocalNotificationRequest.messageTimestampMillis(previousTimestamp: Long?): Long {
    if (previousTimestamp != null) return previousTimestamp
    val data = content.data
    val raw = data["timestampMillis"]
        ?: data["sentAtMillis"]
        ?: data["timestamp"]
        ?: data["sentAt"]
        ?: data["createdAt"]
    val parsed = raw?.toLongOrNull()?.takeIf { it > 0L } ?: return System.currentTimeMillis()
    return if (parsed < EpochSecondsCutoff) parsed * 1000L else parsed
}

private fun inForeground(): Boolean {
    val process = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(process)
    return process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}

private fun AndroidNotificationRenderer.publishShortcut(
    conversation: NotificationConversation,
    person: Person,
    icon: IconCompat,
    envelope: NotificationEnvelope,
) {
    val deepLink = envelope.shortcutUri()
    val intent = if (deepLink != null) {
        Intent(Intent.ACTION_VIEW, deepLink)
            .setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    } else {
        (context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent(Intent.ACTION_MAIN))
            .setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .apply {
                putRoute(this, envelope.route)
                putExtra(EXTRA_CATEGORY_ID, envelope.categoryId)
            }
    }
    val shortcut = ShortcutInfoCompat.Builder(context, conversation.id)
        .setShortLabel(conversation.title ?: person.name ?: conversation.id)
        .setIcon(icon)
        .setLongLived(true)
        .setLocusId(LocusIdCompat(conversation.id))
        .setCategories(setOf(ConversationShortcutCategory))
        .setIntent(intent)
        .apply { if (!conversation.group) setPerson(person) }
        .build()
    runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, shortcut) }
}

private fun NotificationEnvelope.shortcutUri(): Uri? {
    val candidate = data["link"]?.takeIf { it.contains("://") }
        ?: (route as? NotificationRoute.OpenPath)?.path?.takeIf { it.contains("://") }
        ?: return null
    return runCatching { Uri.parse(candidate) }.getOrNull()
}
