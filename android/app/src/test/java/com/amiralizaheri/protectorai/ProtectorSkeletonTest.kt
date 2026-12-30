package com.amiralizaheri.protectorai

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProtectorSkeletonTest {
    @Test
    fun responseControlsKeepRequestedOrder() {
        assertEquals(
            listOf(
                "کپی",
                "پاسخ خوب",
                "پاسخ بد",
                "خواندن با صدای بلند",
                "اشتراک‌گذاری",
                "گزینه‌های بیشتر",
                "گفتار به نوشتار",
                "کادر ویرایش پیام",
                "شروع چت صوتی زنده",
            ),
            responseControlOrder,
        )
    }

    @Test
    fun privateModeResponseSaysNothingIsStored() {
        assertTrue(sampleResponse("سلام", privateMode = true).contains("ذخیره نمی‌شه"))
    }

    @Test
    fun feedbackIsSavedVerifiedAndCanChange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("protector-ai.db")
        val db = ProtectorDatabase(context)
        val decision = db.recordExchange("سلام", "پاسخ", privateMode = false)
        val key = decision.assistantMessageId!!
        assertEquals(ResponseRating.GOOD, db.saveResponseFeedback(key, ResponseRating.GOOD).rating)
        assertEquals(ResponseRating.GOOD, db.responseFeedback(key)?.rating)
        assertEquals(ResponseRating.BAD, db.saveResponseFeedback(key, ResponseRating.BAD).rating)
        assertEquals(ResponseRating.BAD, db.responseFeedback(key)?.rating)
    }

    @Test
    fun separateMessageTextIsExtractedWithoutWholeResponse() {
        val blocks = ResponseTextBlocks.extract(
            "توضیح کلی\nمتن پیام:\nسلام دوست من\n\nپایان پاسخ",
        )
        assertEquals(1, blocks.size)
        assertEquals("متن پیام", blocks.single().title)
        assertEquals("سلام دوست من", blocks.single().text)
    }
}
