package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeComments
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** YouTube's watch-page answers, as the comments sheet reads them. */
class CommentsTest {
    private fun json(text: String) = InnerTube.json.parseToJsonElement(text).jsonObject

    @Test fun findsTheCommentsSectionToken() {
        val next = json(
            """
            {"contents":{"twoColumnWatchNextResults":{"results":{"results":{"contents":[
              {"itemSectionRenderer":{"sectionIdentifier":"related-items"}},
              {"itemSectionRenderer":{"sectionIdentifier":"comment-item-section","contents":[
                {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"comments"}}}}
              ]}}
            ]}}}}}
            """,
        )
        assertEquals("comments", YouTubeComments.initialToken(next))
        assertNull(YouTubeComments.initialToken(json("""{"contents":{}}""")))
    }

    @Test fun readsCommentsRepliesAndTheNextPage() {
        val page = YouTubeComments.page(
            json(
                """
                {"onResponseReceivedEndpoints":[
                  {"reloadContinuationItemsCommand":{"continuationItems":[
                    {"commentsHeaderRenderer":{"countText":{"runs":[{"text":"2 comments"}]}}}
                  ]}},
                  {"reloadContinuationItemsCommand":{"continuationItems":[
                    {"commentThreadRenderer":{
                      "replies":{"commentRepliesRenderer":{
                        "contents":[{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"replies"}}}}],
                        "viewReplies":{"buttonRenderer":{"text":{"simpleText":"3 replies"}}}
                      }},
                      "commentViewModel":{"commentViewModel":{"commentKey":"key-1","commentId":"comment-1"}}
                    }},
                    {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"next-page"}}}}
                  ]}}
                ],
                "frameworkUpdates":{"entityBatchUpdate":{"mutations":[
                  {"payload":{"commentEntityPayload":{
                    "key":"key-1",
                    "properties":{"commentId":"comment-1","content":{"content":"What a song"},"publishedTime":"1 day ago"},
                    "author":{"displayName":"Ann","avatarThumbnailUrl":"https://example.test/a.jpg","isCreator":false},
                    "toolbar":{"likeCountNotliked":"74K","replyCount":"3"}
                  }}}
                ]}}}
                """,
            ),
        )
        assertEquals("2 comments", page.total)
        assertEquals("next-page", page.continuation)
        assertEquals(1, page.comments.size)
        val comment = page.comments.single()
        assertEquals("comment-1", comment.id)
        assertEquals("Ann", comment.author)
        assertEquals("What a song", comment.content)
        assertEquals("1 day ago", comment.publishedTime)
        assertEquals("74K", comment.likes)
        assertEquals("3 replies", comment.repliesLabel)
        assertEquals("replies", comment.repliesToken)
    }

    @Test fun readsAReplyPage() {
        val page = YouTubeComments.page(
            json(
                """
                {"onResponseReceivedEndpoints":[{"appendContinuationItemsAction":{"continuationItems":[
                  {"commentViewModel":{"commentKey":"key-2","commentId":"comment-2"}}
                ]}}],
                "frameworkUpdates":{"entityBatchUpdate":{"mutations":[
                  {"payload":{"commentEntityPayload":{
                    "key":"key-2",
                    "properties":{"commentId":"comment-2","content":{"content":"A reply"},"publishedTime":"2 hours ago","replyLevel":1},
                    "author":{"displayName":"Ben","avatarThumbnailUrl":null,"isCreator":true},
                    "toolbar":{"likeCountNotliked":"0","replyCount":"0"}
                  }}}
                ]}}}
                """,
            ),
        )
        assertEquals(1, page.comments.size)
        assertNull(page.continuation)
        val reply = page.comments.single()
        assertEquals("A reply", reply.content)
        assertEquals(true, reply.isCreator)
        assertNull("no likes to show", reply.likes)
    }
}
