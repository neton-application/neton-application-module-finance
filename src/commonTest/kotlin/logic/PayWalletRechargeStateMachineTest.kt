package logic

import finance.wallet.PayWalletRechargeStateMachine

import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import model.PayWalletRecharge

class PayWalletRechargeStateMachineTest {
    @Test
    fun closedRechargeCannotBeCredited() {
        val closed = paidRecharge(payStatus = PayWalletRechargeStateMachine.PAY_STATUS_CLOSED, refundStatus = 0)
        val error = assertFailsWith<HttpException> { PayWalletRechargeStateMachine.ensureCanMarkPaid(closed) }
        assertEquals(PaymentErrorCodes.PAY_ORDER_EXPIRED, error.message)
    }


    @Test
    fun `mark refunded requires refund request first`() {
        val recharge = paidRecharge(refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_NONE)

        val error = assertFailsWith<HttpException> {
            PayWalletRechargeStateMachine.ensureCanMarkRefunded(recharge)
        }
        assertEquals(PaymentErrorCodes.WALLET_RECHARGE_REFUND_NOT_REQUESTED, error.message)
    }

    @Test
    fun `refund request requires paid recharge`() {
        val recharge = paidRecharge(
            payStatus = PayWalletRechargeStateMachine.PAY_STATUS_PENDING,
            refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_NONE
        )

        val error = assertFailsWith<HttpException> {
            PayWalletRechargeStateMachine.ensureCanRequestRefund(recharge)
        }
        assertEquals(PaymentErrorCodes.WALLET_RECHARGE_NOT_PAID, error.message)
    }

    @Test
    fun `mark paid rejects recharge already in refund flow`() {
        val recharge = paidRecharge(
            payStatus = PayWalletRechargeStateMachine.PAY_STATUS_PENDING,
            refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_REQUESTED
        )

        val error = assertFailsWith<HttpException> {
            PayWalletRechargeStateMachine.ensureCanMarkPaid(recharge)
        }
        assertEquals(PaymentErrorCodes.WALLET_RECHARGE_REFUND_IN_PROGRESS, error.message)
    }

    @Test
    fun `mark refunded allows requested refund`() {
        val recharge = paidRecharge(refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_REQUESTED)

        PayWalletRechargeStateMachine.ensureCanMarkRefunded(recharge)
    }

    @Test
    fun `duplicate refund request is rejected`() {
        val recharge = paidRecharge(refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_REQUESTED)

        val error = assertFailsWith<HttpException> {
            PayWalletRechargeStateMachine.ensureCanRequestRefund(recharge)
        }

        assertEquals(NetonErrorCode.OPERATION_CONFLICT, error.code)
        assertEquals(PaymentErrorCodes.WALLET_RECHARGE_REFUND_ALREADY_REQUESTED, error.message)
    }

    @Test
    fun `already refunded recharge is idempotent for mark refunded`() {
        val recharge = paidRecharge(refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_REFUNDED)

        PayWalletRechargeStateMachine.ensureCanMarkRefunded(recharge)
    }

    private fun paidRecharge(
        payStatus: Int = PayWalletRechargeStateMachine.PAY_STATUS_PAID,
        refundStatus: Int = PayWalletRechargeStateMachine.REFUND_STATUS_NONE
    ): PayWalletRecharge = PayWalletRecharge(
        id = 1,
        walletId = 10,
        totalPrice = 100,
        payPrice = 100,
        bonusPrice = 0,
        payStatus = payStatus,
        payChannelCode = "alipay",
        refundStatus = refundStatus
    )
}
