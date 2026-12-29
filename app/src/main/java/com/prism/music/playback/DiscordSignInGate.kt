package com.prism.music.playback

/**
 * Whether a session found on Discord's sign-in page is one to sign in with (I545, #974). The page still holds the old
 * session of an account saved in it, and taking that one closed the page at once; Discord then refused the connection,
 * every time. So each one is put to Discord first ([accepts]: true taken, false refused, null no answer). One per visit
 * of the page, asked from one thread.
 */
class DiscordSignInGate(private val accepts: suspend (String) -> Boolean?) {
    enum class Verdict {
        /** Sign in with it and leave. No answer counts too: offline or Discord's trouble says nothing about the session. */
        SIGN_IN,

        /** Discord refused it: the page stays, and forgets its saved sign-in. */
        REFUSED,

        /** Refused before, or another one is being asked about: nothing to do. */
        WAIT,
    }

    private val refused = HashSet<String>()
    private var asking = false

    suspend fun offer(token: String): Verdict {
        if (asking || token in refused) return Verdict.WAIT
        asking = true
        try {
            if (accepts(token) != false) return Verdict.SIGN_IN
            refused += token
            return Verdict.REFUSED
        } finally {
            asking = false
        }
    }
}
