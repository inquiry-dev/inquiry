package io.github.inquirydev.host

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.RadioButton
import android.widget.TextView
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class, qualifiers = "w411dp-h820dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApprovalDialogTest {
    @Test
    fun changingANoteRequiresAnExplicitChoiceEvenAfterRecreation() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val app = controller.get().application as HostApplication
            val original = app.notes.all()
            fun start() {
                val demo = controller.get().findViewById<Button>(R.id.approval_demo)
                assertNotNull("The note edit demo must be available", demo)
                demo.performClick()
            }
            fun waitForDialog(): Dialog {
                awaitUi { ShadowDialog.getLatestDialog()?.isShowing == true }
                return ShadowDialog.getLatestDialog()
            }
            fun finished() = controller.get().findViewById<TextView>(R.id.result).text.startsWith("Completed")
            start()
            val first = waitForDialog()
            assertEquals(original, app.notes.all())
            first.labels().single { it.text == "Reject" }.performClick()
            awaitUi { finished() }
            assertEquals(original, app.notes.all())

            start()
            val before = waitForDialog()
            controller.recreate()
            awaitUi { !before.isShowing }
            val current = waitForDialog()
            val labels = current.labels()
            assertTrue(labels.any { it.text.contains("Pick up prints" + "\u201d") && it.text.contains("Pick up prints at 4 PM") })
            val choices = labels.filterIsInstance<RadioButton>()
            assertEquals(listOf("Just once", "This task", "Always"), choices.map { it.text.toString() })
            assertEquals(listOf(true, false, false), choices.map { it.isChecked })
            assertEquals(original, app.notes.all())
            System.getenv("INQUIRY_APPROVAL_PREVIEW")?.let { current.render(File(it)) }
            labels.single { it.text == "Allow" }.performClick()
            awaitUi { finished() }
            assertFalse(current.isShowing)
            assertEquals(Note("2026-12-10", "Pick up prints at 4 PM"), app.notes.all()[2])
            val notes = controller.get().findViewById<ViewGroup>(R.id.notes)
            assertTrue((notes.getChildAt(2) as Button).text.contains("Pick up prints at 4 PM"))
        }
    }

    @Test
    fun theUserCanRevokeAlwaysFromTheNotesScreen() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            fun start() = activity.findViewById<Button>(R.id.approval_demo).performClick()
            fun hasPrompt() = ShadowDialog.getLatestDialog()?.isShowing == true
            start()
            awaitUi { hasPrompt() }
            val labels = ShadowDialog.getLatestDialog().labels()
            labels.single { it.text == "Always" }.performClick()
            labels.single { it.text == "Allow" }.performClick()
            awaitUi { activity.findViewById<TextView>(R.id.result).text.startsWith("Completed") }
            val forget = activity.findViewById<Button>(R.id.forget_edit)
            assertNotNull("Remembered edits can be revoked on the screen", forget)
            awaitUi { forget.visibility == View.VISIBLE }
            forget.performClick()
            awaitUi { forget.visibility == View.GONE }
            start()
            awaitUi { hasPrompt() }
            ShadowDialog.getLatestDialog().labels().single { it.text == "Reject" }.performClick()
            awaitUi { !hasPrompt() }
        }
    }

    private fun Dialog.labels(): List<TextView> {
        fun children(view: View): List<TextView> = when (view) {
            is TextView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { children(view.getChildAt(it)) }
            else -> emptyList()
        }
        return children(requireNotNull(window).decorView)
    }

    // Draw the SDK's live dialog content at a fixed phone width, without the surrounding Activity.
    private fun Dialog.render(file: File) {
        val content = findViewById<View>(android.R.id.content)
        val width = (336 * context.resources.displayMetrics.density).toInt()
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        content.layout(0, 0, width, content.measuredHeight)
        val bitmap = Bitmap.createBitmap(width, content.height, Bitmap.Config.ARGB_8888)
        content.draw(Canvas(bitmap))
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun awaitUi(condition: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for the screen", condition())
    }
}
