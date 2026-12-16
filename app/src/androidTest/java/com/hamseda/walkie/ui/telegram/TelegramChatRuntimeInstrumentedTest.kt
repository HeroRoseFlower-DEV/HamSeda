package com.hamseda.walkie.ui.telegram

import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.telegram.ui.Cells.ChatMessageCell
import org.telegram.ui.Components.ChatActivityEnterView
import com.hamseda.walkie.telegrambridge.TelegramUiMessage

@RunWith(AndroidJUnit4::class)
class TelegramChatRuntimeInstrumentedTest {

    @Test
    fun nativeMessageCellBindsLocalMessageAndBubble() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val cell = ChatMessageCell(context)
            val message = TelegramUiMessage(
                "local-message-1",
                true,
                "Hello from HamSeda",
                System.currentTimeMillis(),
                2,
                null,
                false,
                false,
                emptyList(),
                null,
                null,
                null,
                null,
            )

            cell.bind(
                message,
                false,
                true,
                true,
                (context.resources.displayMetrics.widthPixels * 0.78f).toInt(),
                null,
            )

            assertTrue("native cell must contain its Telegram-derived bubble content", cell.childCount >= 2)
            assertEquals(
                "Sent: Hello from HamSeda",
                cell.contentDescription.toString(),
            )
            val bubbleParams = cell.getChildAt(0).layoutParams as android.widget.FrameLayout.LayoutParams
            assertTrue("outgoing message bubble must stay on the physical right in RTL and LTR",
                bubbleParams.gravity and Gravity.RIGHT == Gravity.RIGHT)
        }
    }

    @Test
    fun nativeComposerTracksTypingAndClearsDraftAfterSuccessfulSend() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val typingEvents = mutableListOf<Boolean>()
            var sentText: String? = null
            val composer = ChatActivityEnterView(
                context,
                object : ChatActivityEnterView.Listener {
                    override fun onSend(text: String) {
                        sentText = text
                    }

                    override fun onAttach() {}

                    override fun onTyping(typing: Boolean) {
                        typingEvents += typing
                    }
                },
                false,
            )

            composer.messageField.setText("  test draft  ")
            assertEquals("  test draft  ", composer.draft)
            assertEquals(true, typingEvents.last())
            composer.messageField.onEditorAction(EditorInfo.IME_ACTION_SEND)
            assertEquals("test draft", sentText)

            composer.setSending(false)
            composer.clearDraft()
            assertEquals("", composer.draft)
            assertEquals(false, typingEvents.last())
        }
    }
}
