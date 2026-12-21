package job

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class RefundNoticeTest {
    @Test fun progressUsesTheLedgerSnapshot() {
        val text = refundNoticeText(24, 201, 899)
        assertContains(text, "尚需追缴¥8.99")
        assertContains(text, "本次扣回¥2.01")
        assertContains(text, "#24")
        assertFalse("已结清" in text)
    }

    @Test fun settledDoesNotPromiseAnotherDebit() {
        val text = refundNoticeText(28, 5, 0)
        assertContains(text, "已结清")
        assertContains(text, "¥0.05")
        assertFalse("自动抵扣" in text)
    }
}
