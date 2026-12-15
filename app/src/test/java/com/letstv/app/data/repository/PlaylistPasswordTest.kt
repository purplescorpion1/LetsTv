package com.letstv.app.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistPasswordTest {

    @Test
    fun verifyAcceptsOnlyTheOriginalPassword() {
        val stored = PlaylistPassword.hash("correct horse battery staple")

        assertTrue(PlaylistPassword.verify("correct horse battery staple", stored.salt, stored.hash))
        assertFalse(PlaylistPassword.verify("correct horse battery stapl", stored.salt, stored.hash))
        assertFalse(PlaylistPassword.verify("Correct Horse Battery Staple", stored.salt, stored.hash))
        assertFalse(PlaylistPassword.verify("", stored.salt, stored.hash))
    }

    @Test
    fun eachHashUsesAFreshSalt() {
        val first = PlaylistPassword.hash("same password")
        val second = PlaylistPassword.hash("same password")

        assertNotEquals(first.salt, second.salt)
        assertNotEquals(first.hash, second.hash)
        assertTrue(PlaylistPassword.verify("same password", first.salt, first.hash))
        assertTrue(PlaylistPassword.verify("same password", second.salt, second.hash))
    }

    @Test
    fun movedHashDoesNotVerifyAgainstAnotherSalt() {
        val first = PlaylistPassword.hash("password one")
        val second = PlaylistPassword.hash("password two")

        // The same password digest under a different salt is a different stored value; a copied
        // hash must not unlock a playlist whose salt belongs to another password.
        assertFalse(PlaylistPassword.verify("password one", second.salt, first.hash))
        assertFalse(PlaylistPassword.verify("password two", first.salt, second.hash))
    }

    @Test
    fun malformedSaltOrHashIsRejectedWithoutThrowing() {
        val stored = PlaylistPassword.hash("secret")

        assertFalse(PlaylistPassword.verify("secret", "not-base64!!", stored.hash))
        assertFalse(PlaylistPassword.verify("secret", stored.salt, "not-base64!!"))
        assertFalse(PlaylistPassword.verify("secret", "", stored.hash))
        assertFalse(PlaylistPassword.verify("secret", stored.salt, ""))
    }
}
