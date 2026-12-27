package com.scroop.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class Nip51MuteListTest {
    private val everything = MuteList(
        pubkeys = setOf("aa", "bb"),
        words = setOf("spam", "say \"hi\""),
        threads = setOf("ee"),
        hashtags = setOf("nsfw")
    )

    @Test
    fun rebuildingAListKeepsEveryKindOfMute() {
        assertEquals(everything, Nip51.parsePrivateTags(Nip51.buildMuteListContent(everything)))
    }

    @Test
    fun publicTagsAreReadLikePrivateOnes() {
        val event = NostrEvent(
            id = "id", pubkey = "me", created_at = 1, kind = Nip51.KIND_MUTE_LIST,
            tags = listOf(listOf("p", "aa"), listOf("e", "ee", "wss://relay"), listOf("t", "nsfw"), listOf("client", "x"), listOf("p")),
            content = "", sig = "sig"
        )
        assertEquals(
            MuteList(pubkeys = setOf("aa"), threads = setOf("ee"), hashtags = setOf("nsfw")),
            Nip51.parseMuteList(event)
        )
    }

    @Test
    fun unreadableContentIsAnEmptyList() {
        assertEquals(MuteList(), Nip51.parsePrivateTags("not json"))
        assertEquals(MuteList(), Nip51.parsePrivateTags("{}"))
    }
}
