package ai.pubweb.push

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** CONTRACT.md, the Android permission values and requestPushPermission. */
class PermissionTest {
    private val activity = Activity()

    @Test
    fun `should say authorized only when notifications are on and neither the channel nor its group is blocked`() {
        for (asks in listOf(false, true)) {
            assertEquals(Permission.AUTHORIZED, Permission.of(Platform(true, false, true, asks), asked = false))
            assertEquals(Permission.DENIED, Permission.of(Platform(true, true, true, asks), asked = true))
            assertEquals(Permission.DENIED, Permission.of(Platform(false, false, true, asks), asked = false))
        }
    }

    @Test
    fun `should say not_determined on Android 13 and later until the app asked through requestPushPermission`() {
        assertEquals(Permission.NOT_DETERMINED, Permission.of(Platform(false, false, false, true), asked = false))
        assertEquals(Permission.DENIED, Permission.of(Platform(false, false, false, true), asked = true))
        // Blocked channel, permission not asked yet.
        assertEquals(Permission.NOT_DETERMINED, Permission.of(Platform(false, true, false, true), asked = false))
        // Below Android 13 there is nothing to ask: off is denied.
        assertEquals(Permission.DENIED, Permission.of(Platform(false, false, true, false), asked = false))
    }

    @Test
    fun `should answer at once with the current state when there is no question to show`() {
        for (platform in listOf(
            Platform(true, false, true, false),
            Platform(false, false, true, false),
            Platform(true, false, true, true),
            Platform(true, true, true, true),
        )) {
            val lab = Lab()
            lab.system.platform = platform
            val engine = lab.process()
            val answers = mutableListOf<Boolean>()
            engine.requestPermission(activity) { answers += it }
            assertEquals(listOf(platform.enabled && !platform.channelBlocked), answers)
            assertEquals(0, lab.system.askedCount)
            assertTrue(!lab.file(Files.PERMISSION_ASKED).exists())
        }
    }

    @Test
    fun `should ask on Android 13 and later, remember that it asked, and register what the person chose`() {
        val lab = Lab()
        lab.system.platform = NOT_ASKED
        val engine = lab.launched()
        val answers = mutableListOf<Boolean>()
        engine.requestPermission(activity) { answers += it }
        assertEquals(1, lab.system.askedCount)
        assertTrue(lab.file(Files.PERMISSION_ASKED).exists())
        assertTrue(answers.isEmpty())
        lab.system.platform = AUTHORIZED
        lab.system.asked!!()
        assertEquals(listOf(true), answers)
        assertEquals(listOf("not_determined", "authorized"), lab.analytics.registers.map { field(it.body, "permission") })
    }

    @Test
    fun `should say denied after the person refused, in this launch and the next`() {
        val lab = Lab()
        lab.system.platform = NOT_ASKED
        val engine = lab.launched()
        val answers = mutableListOf<Boolean>()
        engine.requestPermission(activity) { answers += it }
        lab.system.asked!!()
        assertEquals(listOf(false), answers)
        lab.launched()
        assertEquals("denied", field(lab.analytics.registers.single().body, "permission"))
    }

    @Test
    fun `should read the permission at every foreground, without asking`() {
        val lab = Lab()
        lab.system.platform = NOT_ASKED
        lab.launched()
        lab.system.platform = AUTHORIZED
        lab.system.comeBack()
        assertEquals(0, lab.system.askedCount)
        assertEquals(listOf("not_determined", "authorized"), lab.analytics.registers.map { field(it.body, "permission") })
    }
}
