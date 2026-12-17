package net.assaga.hub

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders the hub to PNGs (app/build/outputs/roborazzi) so the design can be checked without a phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest {
    @get:Rule val rule = createComposeRule()

    private val sample = mapOf(
        "noc" to Health.Up(38), "tv" to Health.Up(52), "music" to Health.Up(41), "drive" to Health.Up(29),
        "control" to Health.Up(63), "tracks" to Health.Down("לא עונה"), "i8" to Health.Up(47), "forwarder" to Health.Up(35), "guard" to Health.Up(44), "wheel" to Health.Up(39), "rentpass" to Health.Up(51), "printer" to Health.Up(33),
    )

    private val status = mapOf(
        "guard" to AppStatus("4 מחוברים · אתה בבית", "ok"),
        "tracks" to AppStatus("2 מכשירים לא דיווחו", "warn"),
    )

    private fun ev(id: Long, minAgo: Int, app: String, name: String, level: String, title: String, body: String) =
        HubEvent(id, System.currentTimeMillis() / 1000.0 - minAgo * 60, app, name, "k", level, title, body, "", "", false)

    private val events = listOf(
        ev(9, 1, "guard", "HOME GUARD", "info", "📱 Nothing-Phone-2 התחבר", "10.0.0.4 · היה מנותק 6:12 ש'"),
        ev(8, 14, "guard", "HOME GUARD", "alert", "🆕 מכשיר חדש ברשת", "Galaxy-S24 · 10.0.0.23 · MAC פרטי"),
        ev(7, 52, "guard", "HOME GUARD", "info", "💻 pop-os התנתק", "היה מחובר 9:41 ש'"),
        ev(6, 180, "drive", "ASSAGA DRIVE", "info", "ההעלאה הסתיימה", "24 קבצים · 1.2 GB"),
        ev(5, 600, "noc", "NOC", "warn", "תזכורת", "לחדש את הביטוח של הרכב"),
    )

    private fun shot(name: String, health: Map<String, Health>, inbox: Boolean = false) {
        rule.mainClock.autoAdvance = false
        rule.setContent { HubTheme { HomeScreen(live = false, previewHealth = health, previewStatus = status, previewEvents = events, startInInbox = inbox) } }
        rule.mainClock.advanceTimeBy(600)
        rule.onRoot().captureRoboImage("build/shots/$name.png")
    }

    @Test @Config(sdk = [35], qualifiers = "w411dp-h891dp-night-xxhdpi")
    fun phoneDark() = shot("phone-dark", sample)

    @Test @Config(sdk = [35], qualifiers = "w411dp-h891dp-notnight-xxhdpi")
    fun phoneLight() = shot("phone-light", sample)

    @Test @Config(sdk = [35], qualifiers = "w891dp-h411dp-night-xxhdpi")
    fun landscapeDark() = shot("landscape-dark", sample)

    @Test @Config(sdk = [35], qualifiers = "w411dp-h891dp-night-xxhdpi")
    fun inboxDark() = shot("inbox-dark", sample, inbox = true)

    @Test @Config(sdk = [35], qualifiers = "w411dp-h891dp-night-xxhdpi")
    fun offline() = shot("offline", sample.mapValues { Health.Down("אין Tailscale") })
}
