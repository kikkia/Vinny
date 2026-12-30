package voice

import com.bot.db.models.OauthClientType
import com.bot.db.models.OauthConfig
import com.bot.i18n.Translator
import com.bot.tasks.OauthPollResponse
import com.bot.utils.Oauth2Utils
import com.bot.utils.VinnyConfig
import com.bot.voice.GuildVoiceConnection
import com.bot.voice.GuildVoiceProvider
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import sun.misc.Unsafe
import java.io.InputStreamReader
import java.time.Instant
import java.util.Random
import java.util.concurrent.ConcurrentHashMap

class VoiceOauthFixesTest {

    @Test
    fun testVoiceLoginTranslationSubstitutesPlaceholdersAndPreservesQuotes() {
        val translator = Translator.getInstance()
        val inputStream = Translator::class.java.getResourceAsStream("/translations.json")
            ?: throw IllegalStateException("translations.json not found")
        val mapType = object : TypeToken<Map<String, Map<String, String>>>() {}.type
        val allTranslations: Map<String, Map<String, String>> =
            Gson().fromJson(InputStreamReader(inputStream), mapType)

        val testUrl = "https://www.google.com/device"
        val testCode = "ABCD-EFGH"

        val voiceLoginLocales = allTranslations["VOICE_LOGIN"]!!.keys
        for (locale in voiceLoginLocales) {
            val formatted = translator.translate("VOICE_LOGIN", locale, testUrl, testCode)
            assertTrue("Missing URL for locale $locale: $formatted", formatted.contains(testUrl))
            assertTrue("Missing code for locale $locale: $formatted", formatted.contains(testCode))
            assertFalse("Unsubstituted {0} for locale $locale: $formatted", formatted.contains("{0}"))
            assertFalse("Unsubstituted {1} for locale $locale: $formatted", formatted.contains("{1}"))
        }

        // Verify apostrophes in fr, it, tr are preserved rather than stripped by MessageFormat
        val fr = translator.translate("VOICE_LOGIN", "fr", testUrl, testCode)
        assertTrue(fr.contains("N'UTILISEZ"))
        assertTrue(fr.contains("C'est"))

        val it = translator.translate("VOICE_LOGIN", "it", testUrl, testCode)
        assertTrue(it.contains("c'è"))
        assertTrue(it.contains("l'accesso"))

        val tr = translator.translate("VOICE_LOGIN", "tr", testUrl, testCode)
        assertTrue(tr.contains("URL'si"))
    }

    @Test
    fun testOauthPollResponseExpiryAndNeedsRefresh() {
        val now = Instant.now()
        val freshJson = JSONObject()
            .put("token_type", "Bearer")
            .put("access_token", "access-123")
            .put("refresh_token", "refresh-123")
            .put("expires_in", 3600L)

        val fresh = OauthPollResponse.fromJson(freshJson)
        assertTrue("Expected expiry after now + 50m, got ${fresh.tokenExpires}", fresh.tokenExpires.isAfter(now.plusSeconds(3000)))
        assertTrue("Expected expiry before now + 65m, got ${fresh.tokenExpires}", fresh.tokenExpires.isBefore(now.plusSeconds(3900)))
        assertFalse(OauthConfig("u1", fresh.refreshToken, fresh.accessToken, fresh.tokenType, fresh.tokenExpires, true).needsRefresh())

        val expiringSoonJson = JSONObject()
            .put("token_type", "Bearer")
            .put("access_token", "access-456")
            .put("refresh_token", "refresh-456")
            .put("expires_in", 300L)

        val expiringSoon = OauthPollResponse.fromJson(expiringSoonJson)
        assertTrue(OauthConfig("u2", expiringSoon.refreshToken, expiringSoon.accessToken, expiringSoon.tokenType, expiringSoon.tokenExpires, true).needsRefresh())
    }

    @Test
    fun testLoginReqRegexContainsMatchInForYoutubeVariants() {
        val regex = Regex(VinnyConfig.instance().voiceConfig.loginReqRegex)

        val shouldMatch = listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ&t=42s",
            "https://youtu.be/dQw4w9WgXcQ?si=abcdef123456",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ?feature=share",
            "https://www.youtube.com/playlist?list=PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI"
        )
        for (url in shouldMatch) {
            assertTrue("Expected regex to match $url", regex.containsMatchIn(url))
        }

        val shouldNotMatch = listOf(
            "ripsearch:never gonna give you up",
            "scsearch:lofi beats",
            "https://soundcloud.com/artist/track",
            "lofiradio:123"
        )
        for (url in shouldNotMatch) {
            assertFalse("Expected regex NOT to match $url", regex.containsMatchIn(url))
        }
    }

    @Test
    fun testUpdateOauthConfigForUserUpdatesMatchingAndEmptyGuildConnections() {
        val provider = GuildVoiceProvider()
        val field = GuildVoiceProvider::class.java.getDeclaredField("guildVoiceConnections")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val connections = field.get(provider) as ConcurrentHashMap<Long, GuildVoiceConnection>

        val oldUser1 = OauthConfig("u1", "r1", "old-access", "Bearer", Instant.now().plusSeconds(3600), true)
        val refreshedUser1 = OauthConfig("u1", "r1", "new-access", "Bearer", Instant.now().plusSeconds(3600), true)
        val otherUser = OauthConfig("u2", "r2", "other-access", "Bearer", Instant.now().plusSeconds(3600), true)

        val matchingGuild1 = mock(GuildVoiceConnection::class.java)
        `when`(matchingGuild1.getOauthConfig(OauthClientType.TV)).thenReturn(oldUser1)

        val matchingGuild2 = mock(GuildVoiceConnection::class.java)
        `when`(matchingGuild2.getOauthConfig(OauthClientType.TV)).thenReturn(oldUser1)

        val otherUserGuild = mock(GuildVoiceConnection::class.java)
        `when`(otherUserGuild.getOauthConfig(OauthClientType.TV)).thenReturn(otherUser)

        val emptyCurrentGuild = mock(GuildVoiceConnection::class.java)
        `when`(emptyCurrentGuild.getOauthConfig(OauthClientType.TV)).thenReturn(null)

        val emptyOtherGuild = mock(GuildVoiceConnection::class.java)
        `when`(emptyOtherGuild.getOauthConfig(OauthClientType.TV)).thenReturn(null)

        connections[1L] = matchingGuild1
        connections[2L] = matchingGuild2
        connections[3L] = otherUserGuild
        connections[4L] = emptyCurrentGuild
        connections[5L] = emptyOtherGuild

        provider.updateOauthConfigForUser(refreshedUser1, 4L)

        verify(matchingGuild1).updateOauthConfig(refreshedUser1)
        verify(matchingGuild2).updateOauthConfig(refreshedUser1)
        verify(emptyCurrentGuild).updateOauthConfig(refreshedUser1)
        verify(otherUserGuild, never()).updateOauthConfig(refreshedUser1)
        verify(emptyOtherGuild, never()).updateOauthConfig(refreshedUser1)
    }

    @Test
    fun testUpdateOauthConfigForUserSeparatesTvAndVrSlots() {
        val provider = GuildVoiceProvider()
        val field = GuildVoiceProvider::class.java.getDeclaredField("guildVoiceConnections")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val connections = field.get(provider) as ConcurrentHashMap<Long, GuildVoiceConnection>

        val tvUser = OauthConfig("u1", "rt-tv", "at-tv", "Bearer", Instant.now().plusSeconds(3600), true, OauthClientType.TV)
        val vrUser = OauthConfig("u2", "rt-vr", "at-vr", "Bearer", Instant.now().plusSeconds(3600), true, OauthClientType.VR)

        val currentGuild = mock(GuildVoiceConnection::class.java)
        `when`(currentGuild.getOauthConfig(OauthClientType.TV)).thenReturn(tvUser)
        `when`(currentGuild.getOauthConfig(OauthClientType.VR)).thenReturn(null)

        connections[10L] = currentGuild

        provider.updateOauthConfigForUser(vrUser, 10L)

        verify(currentGuild).updateOauthConfig(vrUser)
    }

    @Test
    fun testSelectClientTypeForLoginRespectsMissingUnhealthyAndRandom() {
        val tvHealthy = OauthConfig("u1", "r1", "a1", "Bearer", Instant.now().plusSeconds(3600), true, OauthClientType.TV)
        val vrHealthy = OauthConfig("u1", "r2", "a2", "Bearer", Instant.now().plusSeconds(3600), true, OauthClientType.VR)
        val tvUnhealthy = OauthConfig("u1", "r1", "a1", "Bearer", Instant.now().plusSeconds(3600), false, OauthClientType.TV)
        val vrUnhealthy = OauthConfig("u1", "r2", "a2", "Bearer", Instant.now().plusSeconds(3600), false, OauthClientType.VR)

        // Flag off -> always TV
        assertEquals(
            OauthClientType.TV,
            Oauth2Utils.selectClientTypeForLogin(listOf(tvHealthy), listOf(OauthClientType.TV))
        )

        val both = listOf(OauthClientType.TV, OauthClientType.VR)

        // Missing one -> pick missing
        assertEquals(OauthClientType.VR, Oauth2Utils.selectClientTypeForLogin(listOf(tvHealthy), both))
        assertEquals(OauthClientType.TV, Oauth2Utils.selectClientTypeForLogin(listOf(vrHealthy), both))

        // One unhealthy -> pick unhealthy
        assertEquals(OauthClientType.TV, Oauth2Utils.selectClientTypeForLogin(listOf(tvUnhealthy, vrHealthy), both))
        assertEquals(OauthClientType.VR, Oauth2Utils.selectClientTypeForLogin(listOf(tvHealthy, vrUnhealthy), both))

        // Neither configured -> random across TV and VR
        val emptyRng = Random(42L)
        val pickedWhenEmpty = (0..20).map {
            Oauth2Utils.selectClientTypeForLogin(emptyList(), both, emptyRng)
        }.toSet()
        assertEquals(setOf(OauthClientType.TV, OauthClientType.VR), pickedWhenEmpty)

        // Both healthy -> random across TV and VR
        val bothRng = Random(42L)
        val pickedWhenBothHealthy = (0..20).map {
            Oauth2Utils.selectClientTypeForLogin(listOf(tvHealthy, vrHealthy), both, bothRng)
        }.toSet()
        assertEquals(setOf(OauthClientType.TV, OauthClientType.VR), pickedWhenBothHealthy)
    }

    @Test
    fun testVrOauthFlagDefaultsOffAndConfigLoaded() {
        val voiceConfig = VinnyConfig.instance().voiceConfig
        assertFalse(voiceConfig.vrOauthEnabled)
        assertNotNull(voiceConfig.vrOauthConfig)
        assertEquals("PICO4", voiceConfig.vrOauthConfig?.device)
        assertFalse(voiceConfig.isVrOauthActive())
        assertEquals(listOf(OauthClientType.TV), voiceConfig.enabledOauthClientTypes())

        val enabledCopy = voiceConfig.copy(vrOauthEnabled = true)
        assertTrue(enabledCopy.isVrOauthActive())
        assertEquals(listOf(OauthClientType.TV, OauthClientType.VR), enabledCopy.enabledOauthClientTypes())

        val missingCredsCopy = voiceConfig.copy(vrOauthEnabled = true, vrOauthConfig = null)
        assertFalse(missingCredsCopy.isVrOauthActive())
        assertEquals(listOf(OauthClientType.TV), missingCredsCopy.enabledOauthClientTypes())
    }

    @Test
    fun testBuildOauthUserDataAndRemoveUserConfigsRespectFlagAndOwnership() {
        val unsafeField = Unsafe::class.java.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null) as Unsafe
        val conn = unsafe.allocateInstance(GuildVoiceConnection::class.java) as GuildVoiceConnection

        val tv = OauthConfig("u1", "rt-tv", "tv-access", "Bearer", Instant.now().plusSeconds(3600), true, OauthClientType.TV)
        val vr = OauthConfig("u2", "rt-vr", "vr-access", "Bearer", Instant.now().plusSeconds(3600), true, OauthClientType.VR)

        conn.updateOauthConfig(tv)
        conn.updateOauthConfig(vr)

        // Flag off -> only TV userData injected
        assertEquals(mapOf("oauth-token" to "tv-access"), conn.buildOauthUserData(listOf(OauthClientType.TV)))
        assertTrue(conn.hasOauthConfig(listOf(OauthClientType.TV)))

        // Flag on -> both TV and VR userData injected
        assertEquals(
            mapOf("oauth-token" to "tv-access", "vr-oauth-token" to "vr-access"),
            conn.buildOauthUserData(listOf(OauthClientType.TV, OauthClientType.VR))
        )

        // Removing u1 leaves u2's VR token intact
        conn.removeOauthConfigsForUser("u1")
        assertNull(conn.getOauthConfig(OauthClientType.TV))
        assertEquals(vr, conn.getOauthConfig(OauthClientType.VR))
        assertFalse(conn.hasOauthConfig(listOf(OauthClientType.TV)))
        assertTrue(conn.hasOauthConfig(listOf(OauthClientType.TV, OauthClientType.VR)))
        assertEquals(mapOf("vr-oauth-token" to "vr-access"), conn.buildOauthUserData(listOf(OauthClientType.TV, OauthClientType.VR)))
    }
}
