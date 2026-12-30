package com.prism.music.data.innertube

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One comment on a video's YouTube watch page. [likes] and [repliesLabel] are YouTube's own words ("74K", "742
 * replies"), in the language the request asked for, so they need no translation here.
 */
data class Comment(
    val id: String,
    val author: String,
    val avatar: String?,
    val content: String,
    val publishedTime: String? = null,
    val likes: String? = null,
    val repliesLabel: String? = null,
    /** The continuation that loads this comment's replies; null when it has none. */
    val repliesToken: String? = null,
    /** Written by the video's own channel (YouTube marks it in the answer). */
    val isCreator: Boolean = false,
)

/** One page of a video's comments: the comments, YouTube's count line and where the next page starts. */
data class CommentsPage(
    /** YouTube's count line ("2,463,082 Comments"), in its own language; null on pages that don't carry it. */
    val total: String? = null,
    val comments: List<Comment> = emptyList(),
    /** The token for the next page, or for a comment's next replies; null when there is no more. */
    val continuation: String? = null,
)

/**
 * Reads the comments out of youtube.com's `next` answers (the watch page the website itself loads). Comments aren't part
 * of YouTube Music's answer: the first watch-page answer only carries the token of the comments section, and the pages
 * after it carry the comments themselves.
 */
object YouTubeComments {
    /** The section of a watch-page answer that holds the comments' first continuation. */
    private const val SECTION = "comment-item-section"
    /** The side panel the watch page uses for comments when it doesn't draw them in the column. */
    private const val PANEL = "engagement-panel-comments-section"

    /** The token that asks for the comments of the video this watch-page answer is about; null when it has none. */
    fun initialToken(res: JsonObject): String? {
        val section = res.findAll("itemSectionRenderer").firstOrNull { it.str("sectionIdentifier") == SECTION }
        section?.arr("contents")?.forEach { item ->
            token(item.obj("continuationItemRenderer"))?.let { return it }
        }
        val panel = res.findAll("engagementPanelSectionListRenderer").firstOrNull { it.str("panelIdentifier") == PANEL }
        val inPanel = panel?.findFirst("continuationItemRenderer") as? JsonObject
        return token(inPanel)
    }

    /** One page of comments (or of a comment's replies) from a `next` answer to a continuation. */
    fun page(res: JsonObject): CommentsPage {
        val items = items(res)
        val payloads = payloads(res)
        val comments = ArrayList<Comment>()
        for (item in items) {
            item.obj("commentThreadRenderer")?.let { thread ->
                parseThread(thread, payloads)?.let(comments::add)
            }
            item.obj("commentViewModel")?.let { model ->
                parseModel(model, payloads)?.let(comments::add)
            }
        }
        val total = res.findFirst("commentsHeaderRenderer")?.obj("countText")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val continuation = items.lastOrNull()?.obj("continuationItemRenderer")?.let(::token)
        return CommentsPage(total, comments, continuation)
    }

    private fun items(res: JsonObject): List<JsonElement> {
        val out = ArrayList<JsonElement>()
        res.arr("onResponseReceivedEndpoints")?.forEach { endpoint ->
            val action = endpoint.obj("reloadContinuationItemsCommand") ?: endpoint.obj("appendContinuationItemsAction")
            action?.arr("continuationItems")?.let { out.addAll(it) }
        }
        return out
    }

    /**
     * Every comment's content is in `commentEntityPayload`, away from the thread that names it (YouTube's current
     * answer). The payload names itself by its key and by its comment id; both are indexed, as either may be what a
     * thread carries.
     */
    private fun payloads(res: JsonObject): Map<String, JsonObject> {
        val map = HashMap<String, JsonObject>()
        for (payload in res.findAll("commentEntityPayload")) {
            payload.str("key")?.let { map[it] = payload }
            payload.str("properties", "commentId")?.let { map[it] = payload }
        }
        return map
    }

    private fun parseThread(thread: JsonObject, payloads: Map<String, JsonObject>): Comment? {
        val replies = thread.obj("replies", "commentRepliesRenderer")
        val repliesToken = replies?.arr("contents")?.firstNotNullOfOrNull { token(it.obj("continuationItemRenderer")) }
        val repliesLabel = replies?.obj("viewReplies", "buttonRenderer", "text")?.text()?.trim()?.takeIf { it.isNotBlank() }
        thread.obj("commentViewModel", "commentViewModel")?.let { model -> parseModel(model, payloads, repliesToken, repliesLabel)?.let { return it } }
        thread.obj("commentViewModel")?.let { model -> parseModel(model, payloads, repliesToken, repliesLabel)?.let { return it } }
        // Older answers put the comment itself in the thread, without the entity payloads.
        thread.obj("comment", "commentRenderer")?.let { renderer -> return parseRenderer(renderer, repliesToken, repliesLabel) }
        return null
    }

    private fun parseModel(
        model: JsonObject,
        payloads: Map<String, JsonObject>,
        repliesToken: String? = null,
        repliesLabel: String? = null,
    ): Comment? {
        val key = model.str("commentKey") ?: model.str("commentId")
        val payload = key?.let(payloads::get) ?: return null
        val properties = payload.obj("properties") ?: return null
        val author = payload.obj("author")
        val toolbar = payload.obj("toolbar")
        val id = properties.str("commentId") ?: model.str("commentId") ?: key
        val content = properties.obj("content")?.str("content")
            ?: properties.obj("content")?.text()
            ?: properties.str("content")
            ?: ""
        return Comment(
            id = id,
            author = author.str("displayName").orEmpty(),
            avatar = author.str("avatarThumbnailUrl") ?: author.bestThumbnail(),
            content = content,
            publishedTime = properties.str("publishedTime"),
            likes = toolbar.str("likeCountNotliked")?.takeIf { it.isNotBlank() && it != "0" },
            repliesLabel = repliesLabel,
            repliesToken = repliesToken,
            isCreator = author?.str("isCreator") == "true",
        )
    }

    private fun parseRenderer(renderer: JsonObject, repliesToken: String?, repliesLabel: String?): Comment? {
        val id = renderer.str("commentId") ?: return null
        return Comment(
            id = id,
            author = renderer.obj("authorText")?.text().orEmpty(),
            avatar = renderer.obj("authorThumbnail")?.bestThumbnail(),
            content = renderer.obj("contentText")?.text().orEmpty(),
            publishedTime = renderer.obj("publishedTimeText")?.text(),
            likes = renderer.obj("voteCount")?.text()?.takeIf { it.isNotBlank() && it != "0" },
            repliesLabel = repliesLabel,
            repliesToken = repliesToken,
            isCreator = renderer.at("authorIsChannelOwner")?.let { (it as? JsonPrimitive)?.content == "true" } == true,
        )
    }

    private fun token(item: JsonObject?): String? =
        item?.str("continuationEndpoint", "continuationCommand", "token")
}
