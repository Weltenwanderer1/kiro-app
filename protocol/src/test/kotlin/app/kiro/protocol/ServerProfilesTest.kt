package app.kiro.protocol

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `profiles.list` (0.10): the live answer as recorded (fixture 27, redacted), the tolerant parser, the cached copy. */
class ServerProfilesTest {
    private fun result(text: String) = GatewayJson.parseToJsonElement(text) as JsonObject

    @Test
    fun theRecordedAnswerGivesEveryProfileOfTheServerWithTheDefaultFirst() {
        val list = ServerProfiles.parse(Fixtures.resultOf("27_profiles_list", "profiles.list"))
        assertEquals(listOf("default", "batman", "forge", "pixel", "sentinel", "voice", "willie"), list.map { it.name })
        assertTrue(list.first { it.name == "default" }.isDefault)
        assertEquals(1, list.count { it.isDefault })
        // The recorded server sets no display names: the app has to fall back to the profile name.
        assertTrue(list.all { it.displayName.isEmpty() })
    }

    @Test
    fun theRequestAsksWithoutSessionPreviews() {
        val sent = Fixtures.sent("27_profiles_list").single { it.first == "profiles.list" }.second
        assertEquals(Rpc.profilesList(), sent)
        assertEquals("false", sent["include_sessions"].toString())
    }

    @Test
    fun aRowWithoutAUsableNameIsSkippedAndNothingElseIsTrusted() {
        val list = ServerProfiles.parse(
            result(
                """{"profiles":[{"name":"default","is_default":true},{"name":""},{"name":"../etc"},{"name":"a b"},{"name":5},{"nope":1},
                    "text",{"name":"Ok_1","display_name":"  Ok   One ","description":"Does\nthings"},{"name":"Ok_1"}]}""",
            ),
        )
        assertEquals(listOf("default", "Ok_1"), list.map { it.name })
        assertEquals("Ok One", list[1].displayName)
        assertEquals("Does things", list[1].description)
    }

    @Test
    fun anAnswerWithoutProfilesIsEmptyNotAnError() {
        assertEquals(emptyList<ServerProfile>(), ServerProfiles.parse(result("""{"nope":1}""")))
        assertEquals(emptyList<ServerProfile>(), ServerProfiles.parse(result("""{"profiles":"x"}""")))
    }

    @Test
    fun theCachedCopyRoundTripsAndGarbageIsEmpty() {
        val list = ServerProfiles.parse(Fixtures.resultOf("27_profiles_list", "profiles.list"))
        assertEquals(list, ServerProfiles.decode(ServerProfiles.encode(list)))
        assertEquals(emptyList<ServerProfile>(), ServerProfiles.decode(null))
        assertEquals(emptyList<ServerProfile>(), ServerProfiles.decode(""))
        assertEquals(emptyList<ServerProfile>(), ServerProfiles.decode("not json"))
        assertEquals(emptyList<ServerProfile>(), ServerProfiles.decode("""{"a":1}"""))
    }

    @Test
    fun avatarAvailabilitySurvivesTheRosterCacheAndOnlyAcceptsABoolean() {
        val list = ServerProfiles.parse(result("""{"profiles":[{"name":"default","has_avatar":true},
            {"name":"older"},{"name":"wrong","has_avatar":"true"}]}"""))
        val cached = ServerProfiles.encode(list)
        assertTrue(cached.contains("\"has_avatar\":true"))
        assertEquals(1, Regex("\"has_avatar\":true").findAll(cached).count())
        assertEquals(listOf(true, false, false), list.map { it.hasAvatar })
        assertEquals(list, ServerProfiles.decode(cached))
        assertFalse(ServerProfiles.decode("""[{"name":"older"}]""").single().hasAvatar)
    }

    @Test
    fun theListIsCapped() {
        val rows = (1..200).joinToString(",") { """{"name":"p$it"}""" }
        assertEquals(64, ServerProfiles.parse(result("""{"profiles":[$rows]}""")).size)
    }

    @Test
    fun aDefaultIsRecognisedByItsNameEvenWithoutTheFlag() {
        assertTrue(ServerProfiles.parse(result("""{"profiles":[{"name":"default"}]}""")).single().isDefault)
        assertFalse(ServerProfiles.parse(result("""{"profiles":[{"name":"x"}]}""")).single().isDefault)
    }
}
