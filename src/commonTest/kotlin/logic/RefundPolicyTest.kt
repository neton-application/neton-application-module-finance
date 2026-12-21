package logic

import kotlin.test.*
import model.PayRefund

class RefundPolicyTest {
    @Test fun releaseRequiresAgedUnacceptedReviewAndFreshEvidence() {
        val now = 100_000_000L
        val r = PayRefund(orderId=1,merchantRefundId="rf_test",payPrice=100,refundPrice=100,
            createdAt=1,checkedAt=now,status=6,checkCount=3,lastResult="NOT_FOUND")
        assertTrue(RefundPolicy.releasable(r,now))
        for (blocked in listOf(r.copy(createdAt=now),r.copy(checkedAt=now-60001),r.copy(channelRefundNo="accepted"),
            r.copy(status=2),r.copy(status=4),r.copy(checkCount=2),r.copy(lastResult="MISMATCH"),r.copy(lastResult="ERROR"),r.copy(lastResult="UNKNOWN")))
            assertFalse(RefundPolicy.releasable(blocked,now))
    }
}
