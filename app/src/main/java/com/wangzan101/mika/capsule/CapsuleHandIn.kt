package com.wangzan101.mika.capsule

import com.wangzan101.mika.chat.UserScreenSend
import com.wangzan101.mika.core.screen.user.CapturedScreen
import kotlinx.coroutines.launch

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.ui.ScreenCopy
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** System-assistant hand-off is independent of the visual task island. */
internal fun CapsuleController.handIn(shot: CapturedScreen?, words: String, sent: (CardInputKind) -> Unit): Boolean {
    if (sendBlocked()) return false
    scope.launch {
        val chat = loadIdle()
        if (sendBlocked()) return@launch
        val model = CapsuleModel()
        val active = tasks.runs.value.map { run ->
            CapsuleRun(run.key, run.conversationId, run.state.value, run.takeoverStage.value, run.goal,
                onScreen = run.displayId.value >= 0 || run.webOpen.value)
        }
        model.update(CapsuleInputs(active, CapsuleMode.Off, false, true, false), System.currentTimeMillis())
        val card = CapsuleCards.of(model.cardRuns(), follow, chat)
        val input = card?.let(CapsuleCards::input)?.kind
        val (target, kind) = if (card != null && input != null) card to input else chat to CardInputKind.Start
        if (shot == null) {
            submit(target, kind, words, CapsuleCards.conversationOf(target))
            sent(kind)
            return@launch
        }
        UserScreenSend.send(
            context, scope, shot, words,
            conversationId = { CapsuleCards.conversationOf(target) ?: com.wangzan101.mika.chat.ConversationStore.shared(context).newConversation() },
            onExpired = {},
        ) { text, conversationId ->
            submit(target, kind, text, conversationId)
            sent(kind)
        }
    }
    return true
}

internal suspend fun CapsuleController.loadIdle(): CardView.Chat = withContext(Dispatchers.IO) {
    runCatching {
        val store = ConversationStore.shared(context)
        val recent = store.list().firstOrNull()?.let { CardView.Chat(it.id, title = it.title?.let(ScreenCopy::plain)) }
        CapsuleIdle.chat(store.currentChat(), recent) { id ->
            // 和侧栏一样:用户起的名字或第一句话
            (store.title(id) ?: store.turns(id).firstOrNull()?.userText)?.let(ScreenCopy::plain)
        }
    }.getOrElse { CardView.Chat(null) }
}

internal fun CapsuleController.sendBlocked(): Boolean {
    val app = context.applicationContext as? com.wangzan101.mika.MikaApp
    if (com.wangzan101.mika.settings.MikaPause.get(context).paused()) {
        android.widget.Toast.makeText(context, com.wangzan101.mika.i18n.tr(com.wangzan101.mika.R.string.pause_blocked_task), android.widget.Toast.LENGTH_LONG).show()
        return true
    }
    if (app != null && app.teachReady && app.teach.blocksTasks()) {
        android.widget.Toast.makeText(context, com.wangzan101.mika.i18n.tr(com.wangzan101.mika.R.string.teach_blocked_task), android.widget.Toast.LENGTH_LONG).show()
        return true
    }
    return false
}

/** 按输入框此刻交给谁([kind])发出 [text];开始说时进 [conversationId](为 null 时新开一个)。 */
private fun CapsuleController.submit(c: CardView, kind: CardInputKind, text: String, conversationId: String?) {
    val run = when (c) {
        is CardView.Detail -> c.run.run
        is CardView.Chat -> c.run?.run
        is CardView.Kept -> null
    }
    when (kind) {
        CardInputKind.Steer -> run?.let {
            TaskService.start(context, text, it.conversationId, messageId = UUID.randomUUID().toString())
        }
        CardInputKind.Answer -> run?.let { TaskService.answer(context, text, it.key) }
        CardInputKind.Continue -> run?.let { startIn(it.conversationId, text) }
        CardInputKind.Start -> {
            val convStore = ConversationStore.shared(context)
            val targetId = conversationId ?: convStore.activeOrLatestId(respectFresh = false) ?: convStore.newConversation()
            startIn(targetId, text)
        }
    }
}

private fun CapsuleController.startIn(conversationId: String, text: String) {
    TaskService.start(context, text, conversationId)
    follow = conversationId
}
