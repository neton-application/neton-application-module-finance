package logic

import kotlin.test.*

class RecoveryPolicyTest {
    @Test fun installmentsDoNotSpendHoldsOrExceedDebt() {
        var paid = 0L
        for (available in listOf(0L,200L,300L,800L,900L)) {
            val amount = RecoveryPolicy.collectible(available+500,500,1100,paid)
            assertTrue(amount in 0..available)
            paid += amount
            assertTrue(paid <= 1100)
        }
        assertEquals(1100L,paid)
        assertEquals(0L,RecoveryPolicy.collectible(500,600,1100,0))
        assertEquals(0L,RecoveryPolicy.collectible(500,0,1100,paid))
        assertFails { RecoveryPolicy.collectible(500,0,100,101) }
    }
}
