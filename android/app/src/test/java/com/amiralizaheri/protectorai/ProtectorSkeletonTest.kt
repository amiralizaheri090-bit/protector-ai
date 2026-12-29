package com.amiralizaheri.protectorai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectorSkeletonTest {
    @Test
    fun responseControlsKeepRequestedOrder() {
        assertEquals(
            listOf(
                "کپی",
                "اشتراک‌گذاری",
                "گزینه‌های بیشتر",
                "خواندن با صدای بلند",
                "کادر ویرایش پیام",
                "دیکتیشن",
                "شروع چت صوتی زنده",
            ),
            responseControlOrder,
        )
    }

    @Test
    fun privateModeResponseSaysNothingIsStored() {
        assertTrue(sampleResponse("سلام", privateMode = true).contains("ذخیره نمی‌شه"))
    }
}
