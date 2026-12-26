package com.nmoi.agent.ui

/**
 * 草稿文字的一层（正式实现是 `DraftStore`，单测里是内存表）。
 *
 * 抽成接口是为了让 [ChatDraftController] 能在 JVM 单测里跑：`DraftStore` 要 `Context`，
 * 而 `android.content.Context` 在单测里是桩。
 */
internal interface DraftTextBacking {
    fun load(key: String): String
    fun save(key: String, text: String)
}

/** 待发附件的一层（正式实现是 `NewChatDraft`，单测里是内存表）。 */
internal interface DraftAttachmentBacking {
    fun load(bucket: String): NewChatDraft.Snapshot
    fun save(bucket: String, snapshot: NewChatDraft.Snapshot)
    fun clear(bucket: String)
}

/**
 * 草稿与「发送前后」的状态（D599，GitHub issue #3 的第一步）。
 *
 * 这几件事原来散在 ChatScreen 的三处：进会话装载（`LaunchedEffect(draftKey)`）、
 * 停手 100 ms 写回、发送那一刻同步清两份草稿、建会话失败再放回去。
 * 散着写的时候「哪一步用哪个 key」只能靠读代码看出来——`__new__` 与 session id
 * 各有一份桶，写错一个就是「切会话串草稿」或者「发完又回填」。
 *
 * 收进这里之后每条路径都先过 [keyOf] / [bucketOf]；行为可以在 JVM 单测里跑
 * （`ChatDraftControllerTest`）。ChatScreen 只负责把它接到 Compose 状态上。
 */
internal class ChatDraftController(
    private val texts: DraftTextBacking,
    private val attachments: DraftAttachmentBacking,
) {

    /** 文字落在哪个键：有会话用会话 id，空白会话用 `__new__`。 */
    fun keyOf(sessionId: String?): String = sessionId ?: DraftStore.NEW_DRAFT_KEY

    /** 附件落在哪个桶：与 [keyOf] 同一套名字。 */
    fun bucketOf(sessionId: String?): String = sessionId ?: NewChatDraft.NEW

    fun loadText(sessionId: String?): String = texts.load(keyOf(sessionId))

    fun saveText(sessionId: String?, text: String) {
        texts.save(keyOf(sessionId), text)
    }

    fun loadAttachments(sessionId: String?): NewChatDraft.Snapshot =
        attachments.load(bucketOf(sessionId))

    fun saveAttachments(
        sessionId: String?,
        text: String,
        images: List<PendingImage>,
        files: List<PendingFile>,
    ) {
        attachments.save(
            bucketOf(sessionId),
            NewChatDraft.Snapshot(text = text, images = images, files = files),
        )
    }

    /**
     * 这一轮发出去的正文：只有附件没有字时给一句占位。
     *
     * 空正文会被 `Message::validate` 拒掉；这句话是**用户那条消息的正文**，
     * 界面上能看见，不是藏在别处的元数据。
     */
    fun bodyOf(text: String, images: List<PendingImage>, files: List<PendingFile>): String =
        text.ifEmpty {
            when {
                files.isNotEmpty() -> "（文件）"
                images.isNotEmpty() -> "（图片）"
                else -> ""
            }
        }

    /**
     * 发送那一刻：同步清掉这一桶的文字与附件（D450）。
     *
     * 只靠 `draft = ""` 让写回 effect 下一帧再存是不够的：新建会话那条路
     * 先建会话、再回来重新装载草稿，慢一拍就会把刚发出去的字读回来。
     */
    fun clearOnSend(sessionId: String?) {
        texts.save(keyOf(sessionId), "")
        attachments.clear(bucketOf(sessionId))
    }

    /** 建会话失败：把刚清掉的文字与附件放回去，别吞掉用户刚打的。 */
    fun restoreOnFailure(
        sessionId: String?,
        text: String,
        images: List<PendingImage>,
        files: List<PendingFile>,
    ) {
        texts.save(keyOf(sessionId), text)
        attachments.save(
            bucketOf(sessionId),
            NewChatDraft.Snapshot(text = text, images = images, files = files),
        )
    }
}
