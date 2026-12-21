package logic

import finance.wallet.PayWalletFreezeRules
import finance.wallet.PayWalletRechargeStateMachine
import finance.withdrawal.WithdrawStateMachine

import dto.PageResponse
import model.PayWallet
import model.PayWalletFreeze
import model.PayWalletTransaction
import model.PayWalletRecharge
import model.PaySensitiveAuditLog
import table.PaySensitiveAuditLogTable
import table.PayWalletTable
import table.PayWalletTransactionTable
import table.PayWalletRechargeTable
import table.PayWalletRechargePackageTable
import neton.database.dsl.*
import neton.database.api.DbContext
import neton.database.dbContext
import neton.logging.Logger

@neton.core.annotations.Logic(logger = "logic.pay-wallet")
class PayWalletLogic(
    private val log: Logger,
    private val db: DbContext = dbContext()
) {
    /**
     * 冻结记录（真源）。提现的 freeze/unfreeze/deduct 通过它维护记录并重算
     * `freeze_price` 缓存——缓存只能有一个写入者，见 [freezeInTx] 内注释。
     */
    private val freezes = WalletFreezeLogic(log, db)

    companion object {
        const val BIZ_TYPE_RECHARGE = 1
        const val BIZ_TYPE_RECHARGE_REFUND = 2
        const val BIZ_TYPE_ADMIN_ADJUST = 200
        // 提现资金动作（P4-B0）。这些 biz_type 在 finance_wallet_transactions 上有
        // (biz_type, biz_id) 部分唯一索引保证幂等（V003）；biz_id = 提现单 id。
        const val BIZ_TYPE_WITHDRAW_FREEZE = 300
        const val BIZ_TYPE_WITHDRAW_UNFREEZE = 301
        const val BIZ_TYPE_WITHDRAW_DEDUCT = 302
        const val BIZ_TYPE_WITHDRAW_REFUND = 303

        // 红包 + 转账（PrivChat Money Message, RP-2）。幂等索引见 V008。
        const val BIZ_TYPE_RED_PACKET_CREATE_DEDUCT = 400  // 发红包扣发送方（biz_id=red_packet_id）
        const val BIZ_TYPE_RED_PACKET_RECEIVE_INCOME = 401 // 领取入账（biz_id=claim_id）
        const val BIZ_TYPE_RED_PACKET_REFUND = 402         // 过期退款回发送方（biz_id=red_packet_id）
        const val BIZ_TYPE_TRANSFER_OUT = 500              // 转账扣发送方（biz_id=transfer_id）
        const val BIZ_TYPE_TRANSFER_IN = 501               // 转账入账接收方（biz_id=transfer_id）
        const val BIZ_TYPE_TRANSFER_REFUND = 502           // 转账异常回滚（biz_id=transfer_id）
    }

    private suspend fun requireWalletByUserId(userId: Long): PayWallet {
        // 404 而不是 500：查无此钱包是事实，不是故障。
        return PayWalletTable.oneWhere { PayWallet::userId eq userId }
            ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
    }

    suspend fun getWallet(userId: Long): PayWallet? {
        return PayWalletTable.oneWhere {
            PayWallet::userId eq userId
        }
    }

    suspend fun getWalletById(id: Long): PayWallet? {
        return PayWalletTable.get(id)
    }

    suspend fun getWalletByUserId(userId: Long): PayWallet? {
        finance.FinanceAccess.check(finance.Feature.WALLET)
        return PayWalletTable.oneWhere { PayWallet::userId eq userId }
    }

    suspend fun adjustBalance(op: OperatorContext, userId: Long, balance: Long) {
        val wallet = requireWalletByUserId(userId)
        val diff = balance - wallet.balance
        updateBalance(wallet.id, diff, BIZ_TYPE_ADMIN_ADJUST, 0L, "Admin adjust")
        auditManualMove(op, "WALLET_ADJUST", wallet.id, userId, diff, "校正为 $balance")
    }

    /**
     * admin 手动充值（银行汇款、异常手动到账等线下入账）：正数入账，
     * 备注写进 ledger title 供审计追溯。无钱包用户懒创建（与充值同语义）。
     */
    suspend fun manualRecharge(op: OperatorContext, userId: Long, amount: Long, remark: String) {
        requireParam(amount > 0, PaymentErrorCodes.AMOUNT_INVALID, "amount")
        val wallet = getWalletByUserId(userId) ?: db.transaction { getOrCreateWalletInTx(userId) }
        updateBalance(wallet.id, amount, BIZ_TYPE_ADMIN_ADJUST, 0L, "手动充值：$remark")
        log.info("wallet.manual-recharge", mapOf("userId" to userId, "amount" to amount, "remark" to remark))
        auditManualMove(op, "WALLET_MANUAL_RECHARGE", wallet.id, userId, amount, remark)
    }

    /**
     * admin 手动划扣：[manualRecharge] 的逆操作，用于冲正充错、重复到账这类人工失误。
     *
     * 三处与充值不对称，都是有意的：
     *
     *  - **钱包不存在直接失败**，不像充值那样懒创建。没有钱包就没有钱可扣，
     *    顺手建一个空钱包再报余额不足，只会让人以为扣过了。
     *  - **不允许扣成负数、也不许侵占冻结资金**。两条闸门都在 [applyBalanceUpdate]
     *    里，走同一条路径，不在这里重复判——重复判早晚会和那边分叉。
     *  - **备注必填**（controller 校验）：冲正的是哪一笔、依据是什么，
     *    事后只能从这里看。
     */
    suspend fun manualDeduct(op: OperatorContext, userId: Long, amount: Long, remark: String) {
        requireParam(amount > 0, PaymentErrorCodes.AMOUNT_INVALID, "amount")
        val wallet = requireWalletByUserId(userId)
        updateBalance(wallet.id, -amount, BIZ_TYPE_ADMIN_ADJUST, 0L, "手动划扣：$remark")
        log.warn("wallet.manual-deduct", mapOf("userId" to userId, "amount" to amount, "remark" to remark))
        auditManualMove(op, "WALLET_MANUAL_DEDUCT", wallet.id, userId, -amount, remark)
    }

    /**
     * 人工改余额的审计（不可抵赖，P0/V007）。
     *
     * 这三个入口能凭空增减用户的钱，此前一条审计都没写——查看银行卡号反而写。
     * ledger 里虽有流水，但那只说明「钱动了多少」，答不出「谁动的、从哪台机器」。
     */
    private suspend fun auditManualMove(
        op: OperatorContext,
        action: String,
        walletId: Long,
        userId: Long,
        delta: Long,
        remark: String,
    ) {
        PaySensitiveAuditLogTable.insert(
            PaySensitiveAuditLog(
                operatorId = op.operatorId,
                operatorName = op.operatorName,
                operatorRole = op.operatorRole,
                action = action,
                targetType = "WALLET",
                targetId = walletId,
                targetUserId = userId,
                ip = op.ip,
                userAgent = op.userAgent,
                traceId = op.traceId,
            )
        )
        log.warn(
            "wallet.manual-move.audit",
            mapOf(
                "operatorId" to op.operatorId, "action" to action, "walletId" to walletId,
                "userId" to userId, "delta" to delta, "remark" to remark,
                "traceId" to (op.traceId ?: ""),
            ),
        )
    }

    suspend fun updateBalance(walletId: Long, price: Long, bizType: Int, bizId: Long, title: String) {
        db.transaction {
            applyBalanceUpdate(walletId, price, bizType, bizId, title)
        }
    }

    private suspend fun applyBalanceUpdate(walletId: Long, price: Long, bizType: Int, bizId: Long, title: String) {
        // 先按冻结记录刷新缓存，再拿它做判断。
        //
        // 下面的借记闸门读的是 `freezePrice` 这个缓存，而缓存会因为**时间**而变旧：
        // 司法冻结一过 expires_at 就不再生效，但缓存要等到有人动这个钱包才会重算。
        // 不先刷新的话，冻结到期了用户的钱照样花不出去，一直等到巡检跑过——
        // 而巡检是记账用的，不该成为「钱什么时候能花」的判据。
        freezes.recomputeFreezePriceInTx(walletId)
        val wallet = PayWalletTable.get(walletId)
            ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)

        val newBalance = wallet.balance + price
        if (newBalance < 0) {
            // 400 而不是 500：余额不够是调用方的事实，不是服务端故障。
            // 抛 IllegalArgumentException 会被兜成 Internal Server Error，
            // 既污染错误率、又让后台只看到「服务器内部错误」而不知道是钱不够。
            walletBadRequest(PaymentErrorCodes.WALLET_BALANCE_INSUFFICIENT)
        }
        // 普通借记不得侵占被冻结资金（R2：可用余额 = balance − freezePrice）。
        // freezePrice 默认 0 时此判定退化为无影响，对存量消费路径向后兼容。
        // 提现实扣走 deductFrozen（同时减 balance 与 freezePrice），不经此路径。
        if (price < 0 && !PayWalletFreezeRules.debitKeepsFrozenSafe(newBalance, wallet.freezePrice)) {
            walletBadRequest(PaymentErrorCodes.WALLET_AVAILABLE_BALANCE_INSUFFICIENT)
        }

        // Update wallet balance
        val updatedWallet = if (price > 0) {
            wallet.copy(
                balance = newBalance,
                totalRecharge = wallet.totalRecharge + price
            )
        } else {
            wallet.copy(
                balance = newBalance,
                totalExpense = wallet.totalExpense + (-price)
            )
        }
        PayWalletTable.update(updatedWallet)

        // 余额一变就重算冻结缓存。**司法冻结的冻结额跟着余额走**（「到账即冻」），
        // 所以入账后不重算的话，缓存偏小 = 新到的钱立刻变成可用余额，冻结形同虚设——
        // 本机实测过：全额司法冻结下手动充值 2000，balance 7584 而 freeze_price 还是 5584。
        // 金额型冻结不随余额变，但余额跌破时封顶值也要跟着降，所以借贷两个方向都重算。
        freezes.recomputeFreezePriceInTx(walletId)

        // Create transaction record
        val transaction = PayWalletTransaction(
            walletId = walletId,
            bizType = bizType,
            bizId = bizId,
            title = title,
            price = price,
            balance = newBalance
        )
        val entry = PayWalletTransactionTable.insert(transaction)
        if (price > 0) collectInTx(walletId, creditId=entry.id)
        log.info("wallet.balance.updated", mapOf("walletId" to walletId, "price" to price, "newBalance" to newBalance))
    }

    // ==================== 提现资金动作（P4-B0）====================
    // 提现专用 money movers：申请只冻结、打款才实扣。提现绝不走 raw updateBalance。
    // 每个动作单独事务 + (biz_type, biz_id=提现单id) 幂等：重复调用是 no-op，
    // 并发由 V003 部分唯一索引兜底。

    // public 版各自开事务（独立调用）；xxxInTx 版不开事务，供调用方（如提现建单）
    // 把「建单 + 冻结 + 审计」合进同一事务——表操作走协程内环境事务（与 applyBalanceUpdate 同）。

    /** 冻结资金（创建提现单时）：校验 available≥amount，freezePrice+=amount，balance 不变。幂等。 */
    suspend fun freeze(walletId: Long, amount: Long, bizId: Long, title: String) =
        db.transaction { freezeInTx(walletId, amount, bizId, title) }

    suspend fun freezeInTx(walletId: Long, amount: Long, bizId: Long, title: String) {
        if (withdrawLedgerExists(BIZ_TYPE_WITHDRAW_FREEZE, bizId)) return
        val wallet = PayWalletTable.get(walletId)
            ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
        PayWalletFreezeRules.ensureCanFreeze(wallet.balance, wallet.freezePrice, amount)
        // 落一条冻结记录再重算缓存，而不是直接 `freezePrice += amount`。
        //
        // 两者对「只有提现在冻结」的钱包结果完全一样，但缓存只能有**一个写入者**：
        // 账户冻结那条路径是按记录重算的，这边再自己加减，两个写法会互相覆盖，
        // 表现为冻结额忽大忽小。
        freezes.placeInTx(
            PayWalletFreeze(
                walletId = walletId,
                userId = wallet.userId,
                freezeType = WalletFreezeType.WITHDRAW,
                amount = amount,
                refType = WalletFreezeRefType.WITHDRAW_ORDER,
                refId = bizId.toString(),
                reasonCode = "withdraw",
            ),
        )
        insertWithdrawLedger(walletId, BIZ_TYPE_WITHDRAW_FREEZE, bizId, title, price = 0, balance = wallet.balance)
        log.info("wallet.freeze", mapOf("walletId" to walletId, "amount" to amount, "bizId" to bizId))
    }

    /** 解冻资金（驳回/取消/打款失败）：freezePrice-=amount，balance 不变。幂等。 */
    suspend fun unfreeze(walletId: Long, amount: Long, bizId: Long, title: String) =
        db.transaction { unfreezeInTx(walletId, amount, bizId, title) }

    suspend fun unfreezeInTx(walletId: Long, amount: Long, bizId: Long, title: String) {
        if (withdrawLedgerExists(BIZ_TYPE_WITHDRAW_UNFREEZE, bizId)) return
        val wallet = PayWalletTable.get(walletId)
            ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
        PayWalletFreezeRules.ensureCanUnfreeze(wallet.freezePrice, amount)
        // RELEASED = 放行，钱回到可用余额（与打款实扣的 CONSUMED 区分开）。
        freezes.finishByRefInTx(
            WalletFreezeType.WITHDRAW, WalletFreezeRefType.WITHDRAW_ORDER, bizId.toString(),
            WalletFreezeStatus.RELEASED,
        )
        insertWithdrawLedger(walletId, BIZ_TYPE_WITHDRAW_UNFREEZE, bizId, title, price = 0, balance = wallet.balance)
        log.info("wallet.unfreeze", mapOf("walletId" to walletId, "amount" to amount, "bizId" to bizId))
    }

    /** 从冻结实扣（打款成功）：balance-=amount 且 freezePrice-=amount，可用余额不变。幂等。 */
    suspend fun deductFrozen(walletId: Long, amount: Long, bizId: Long, title: String) =
        db.transaction { deductFrozenInTx(walletId, amount, bizId, title) }

    suspend fun deductFrozenInTx(walletId: Long, amount: Long, bizId: Long, title: String) {
        freezes.recomputeFreezePriceInTx(walletId)
        if (withdrawLedgerExists(BIZ_TYPE_WITHDRAW_DEDUCT, bizId)) return
        val wallet = PayWalletTable.get(walletId)
            ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
        PayWalletFreezeRules.ensureCanDeductFrozen(wallet.balance, wallet.freezePrice, amount)
        val newBalance = wallet.balance - amount
        PayWalletTable.update(
            wallet.copy(
                balance = newBalance,
                totalExpense = wallet.totalExpense + amount
            )
        )
        // CONSUMED 而不是 RELEASED：钱是被扣走了，不是解冻回可用余额。
        // 合并成一个「已结束」会让用户以为钱回来了。
        freezes.finishByRefInTx(
            WalletFreezeType.WITHDRAW, WalletFreezeRefType.WITHDRAW_ORDER, bizId.toString(),
            WalletFreezeStatus.CONSUMED,
        )
        insertWithdrawLedger(walletId, BIZ_TYPE_WITHDRAW_DEDUCT, bizId, title, price = -amount, balance = newBalance)
        log.info("wallet.deductFrozen", mapOf("walletId" to walletId, "amount" to amount, "bizId" to bizId))
    }

    private suspend fun withdrawLedgerExists(bizType: Int, bizId: Long): Boolean =
        PayWalletTransactionTable.oneWhere {
            and(
                PayWalletTransaction::bizType eq bizType,
                PayWalletTransaction::bizId eq bizId
            )
        } != null

    private suspend fun insertWithdrawLedger(
        walletId: Long, bizType: Int, bizId: Long, title: String, price: Long, balance: Long
    ): PayWalletTransaction {
        return PayWalletTransactionTable.insert(
            PayWalletTransaction(
                walletId = walletId,
                bizType = bizType,
                bizId = bizId,
                title = title,
                price = price,
                balance = balance
            )
        )
    }

    /** (bizType,bizId) 是否已有账变（通用幂等检查，红包/转账/提现共用）。 */
    suspend fun ledgerExists(bizType: Int, bizId: Long): Boolean = withdrawLedgerExists(bizType, bizId)

    /**
     * 通用带幂等的余额变更（红包/转账等 Money Message 复用，RP-2）。**在调用方事务内**执行，
     * 让「订单 + 动钱 + 审计」合成同一原子事务。
     * - (bizType,bizId) 已存在 → no-op（幂等，防重复入账/扣款，并发由 V008 唯一索引兜底）。
     * - price<0 借记受可用余额保护（不侵占冻结资金）；余额不足 → 409（非 500）。
     * - **不改** totalRecharge/totalExpense（红包/转账非充值非消费计数；账变真相以 ledger 为准）。
     */
    suspend fun applyMoneyMoveInTx(walletId: Long, price: Long, bizType: Int, bizId: Long, title: String) {
        finance.FinanceAccess.check(finance.Feature.WALLET)
        freezes.recomputeFreezePriceInTx(walletId)
        if (withdrawLedgerExists(bizType, bizId)) return
        val wallet = PayWalletTable.get(walletId) ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
        val newBalance = wallet.balance + price
        requireState(newBalance >= 0, PaymentErrorCodes.WALLET_BALANCE_INSUFFICIENT)
        if (price < 0) {
            requireState(
                PayWalletFreezeRules.debitKeepsFrozenSafe(newBalance, wallet.freezePrice),
                PaymentErrorCodes.WALLET_AVAILABLE_BALANCE_INSUFFICIENT,
            )
        }
        PayWalletTable.update(wallet.copy(balance = newBalance))
        freezes.recomputeFreezePriceInTx(walletId)
        val entry = insertWithdrawLedger(walletId, bizType, bizId, title, price = price, balance = newBalance)
        if (price > 0) collectInTx(walletId, creditId=entry.id)
        log.info("wallet.money.move", mapOf("walletId" to walletId, "price" to price, "bizType" to bizType, "bizId" to bizId))
    }

    /** 取用户钱包（无则懒创建零钱包，红包领取/转账入账目标复用）。在调用方事务内安全。 */
    suspend fun getOrCreateWalletInTx(userId: Long): PayWallet {
        PayWalletTable.oneWhere { PayWallet::userId eq userId }?.let { return it }
        val created = PayWalletTable.insert(PayWallet(userId = userId))
        log.info("wallet.lazy_created", mapOf("userId" to userId, "walletId" to created.id))
        return created
    }

    /** 当前处于账户冻结的钱包 id，供后台列表判断显不显示「账户解冻」。 */
    suspend fun judiciallyFrozenWalletIds(): Set<Long> = freezes.judiciallyFrozenWalletIds()

    /**
     * 按用户属性（用户名/昵称/手机号）找出对应的用户 id。
     *
     * 三者都为空时返回 null，表示「这次不按用户属性筛」——与「筛了但没匹配到任何人」
     * （返回空列表）是两回事，后者必须筛出空结果，不能退化成全量。
     *
     * 钱包表只有 user_id，这些字段在 member 那边。payment 已经依赖 member，
     * 这里只读它的用户表；不为了一次后台搜索去建一层端口加适配器。
     */
    private suspend fun matchingUserIds(
        username: String?,
        nickname: String?,
        mobile: String?,
    ): List<Long>? {
        if (username.isNullOrBlank() && nickname.isNullOrBlank() && mobile.isNullOrBlank()) return null
        return table.AccountTable.query {
            where {
                and(
                    whenNotBlank(nickname) { model.Account::nickname like "%$it%" },
                    whenNotBlank(mobile) { model.Account::mobile like "%$it%" },
                    whenNotBlank(username) { model.Account::username like "%$it%" },
                )
            }
        }.list().map { m -> m.id }
    }

    suspend fun walletsForUsers(userIds: List<Long>): Map<Long, PayWallet> =
        if (userIds.isEmpty()) emptyMap() else PayWalletTable.query {
            where { PayWallet::userId `in` userIds }
        }.list().associateBy { it.userId }

    suspend fun pageWallets(
        page: Int,
        size: Int,
        userId: Long? = null,
        username: String? = null,
        nickname: String? = null,
        mobile: String? = null,
    ): PageResponse<PayWallet> {
        val uids = matchingUserIds(username, nickname, mobile)
        val result = PayWalletTable.query {
            where {
                and(
                    whenPresent(userId) { PayWallet::userId eq it },
                    // uids 为空列表时生成 `1 = 0`（SqlBuilder 的 In 分支），
                    // 搜不到人就该是零条，而不是把筛选条件悄悄丢掉
                    whenPresent(uids) { PayWallet::userId `in` it },
                )
            }
            orderBy(PayWallet::id.desc())
        }.page(page, size)
        return PageResponse(result.items, result.total, page, size,
            if (size > 0) ((result.total + size - 1) / size).toInt() else 0)
    }

    suspend fun ownersForWallets(ids: List<Long>): Map<Long, Long> =
        if (ids.isEmpty()) emptyMap() else PayWalletTable.query {
            where { PayWallet::id `in` ids }
        }.list().associate { it.id to it.userId }

    suspend fun pageTransactions(
        page: Int,
        size: Int,
        walletId: Long? = null,
        bizType: Int? = null,
        bizId: Long? = null,
    ): PageResponse<PayWalletTransaction> {
        val result = PayWalletTransactionTable.query {
            where {
                and(
                    whenPresent(walletId) { PayWalletTransaction::walletId eq it },
                    whenPresent(bizId) { PayWalletTransaction::bizId eq it },
                    whenPresent(bizType) { PayWalletTransaction::bizType eq it }
                )
            }
            orderBy(PayWalletTransaction::id.desc())
        }.page(page, size)
        return PageResponse(result.items, result.total, page, size,
            if (size > 0) ((result.total + size - 1) / size).toInt() else 0)
    }

    suspend fun recharge(recharge: PayWalletRecharge): Long {
        val inserted = PayWalletRechargeTable.insert(recharge)
        log.info("wallet.recharge.created", mapOf("rechargeId" to inserted.id, "walletId" to recharge.walletId))
        return inserted.id
    }

    suspend fun rechargeForUser(
        userId: Long,
        totalPrice: Long,
        payPrice: Long,
        bonusPrice: Long = 0,
        packageId: Long? = null
    ): Long {
        // Client prices are a quote. Only the active server package can grant bonus funds.
        val plan = packageId?.let { PayWalletRechargePackageTable.get(it) }
        requireParam(validRechargeQuote(packageId, payPrice, bonusPrice, totalPrice, plan),
            PaymentErrorCodes.AMOUNT_INVALID, "payPrice")
        // 充值是资金入口：无钱包用户懒创建（与红包领取/转账入账同语义），不能 500 挡住首充。
        val wallet = getWalletByUserId(userId) ?: db.transaction { getOrCreateWalletInTx(userId) }
        val recharge = PayWalletRecharge(
            walletId = wallet.id,
            totalPrice = totalPrice,
            payPrice = payPrice,
            bonusPrice = bonusPrice,
            packageId = packageId
        )
        return recharge(recharge)
    }

    suspend fun pageRecharges(
        page: Int,
        size: Int,
        walletId: Long? = null,
        payStatus: Int? = null,
        refundStatus: Int? = null,
        id: Long? = null,
        payOrderId: Long? = null,
    ): PageResponse<PayWalletRecharge> {
        val result = PayWalletRechargeTable.query {
            where {
                and(
                    whenPresent(walletId) { PayWalletRecharge::walletId eq it },
                    whenPresent(id) { PayWalletRecharge::id eq it },
                    whenPresent(payOrderId) { PayWalletRecharge::payOrderId eq it },
                    whenPresent(refundStatus) { PayWalletRecharge::refundStatus eq it },
                    whenPresent(payStatus) { PayWalletRecharge::payStatus eq it }
                )
            }
            orderBy(PayWalletRecharge::id.desc())
        }.page(page, size)
        return PageResponse(result.items, result.total, page, size,
            if (size > 0) ((result.total + size - 1) / size).toInt() else 0)
    }

    suspend fun getRecharge(id: Long): PayWalletRecharge? {
        return PayWalletRechargeTable.get(id)
    }

    suspend fun markRechargePaid(id: Long, payChannelCode: String, paidOrder: model.PayOrder? = null) {
        db.transaction {
            val recharge = PayWalletRechargeTable.get(id)
                ?: walletNotFound(PaymentErrorCodes.WALLET_RECHARGE_NOT_FOUND)
            if (paidOrder != null && (paidOrder.price != recharge.payPrice ||
                    paidOrder.merchantOrderId != WalletRechargePaidListener.merchantOrderId(id) ||
                    (recharge.payOrderId != null && paidOrder.id != recharge.payOrderId) ||
                    (recharge.payChannelCode != null && payChannelCode != recharge.payChannelCode))) {
                walletConflict(PaymentErrorCodes.WALLET_RECHARGE_ORDER_MISMATCH)
            }
            if (paidOrder == null && recharge.payOrderId != null) {
                walletConflict(PaymentErrorCodes.WALLET_RECHARGE_ORDER_MISMATCH)
            }
            if (recharge.payStatus == PayWalletRechargeStateMachine.PAY_STATUS_PAID) {
                return@transaction
            }
            PayWalletRechargeStateMachine.ensureCanMarkPaid(recharge)

            // Optimistic lock: only update if payStatus is still the expected value.
            // If a concurrent request already set payStatus = PAID, this returns 0 and we abort.
            val updated = PayWalletRechargeTable.query {
                where {
                    and(
                        PayWalletRecharge::id eq id,
                        PayWalletRecharge::payStatus eq recharge.payStatus
                    )
                }
            }.update {
                set(PayWalletRecharge::payStatus, PayWalletRechargeStateMachine.PAY_STATUS_PAID)
                set(PayWalletRecharge::payChannelCode, payChannelCode)
                if (paidOrder != null) set(PayWalletRecharge::payOrderId, paidOrder.id)
            }
            if (updated == 0L) {
                walletConflict(PaymentErrorCodes.WALLET_RECHARGE_CONCURRENT_MODIFIED)
            }

            applyBalanceUpdate(
                walletId = recharge.walletId,
                price = recharge.totalPrice,
                bizType = BIZ_TYPE_RECHARGE,
                bizId = recharge.id,
                title = "Wallet recharge"
            )
        }
    }

    // Called only under the original order lock. Lock recharge -> wallet before reading availability.
    internal suspend fun refundInTx(order: model.PayOrder, refund: model.PayRefund, status: Int, recover: Boolean = false) {
        if (!order.merchantOrderId.startsWith("wallet:recharge:")) return
        val id = order.merchantOrderId.substringAfterLast(':').toLong()
        db.fetchAll("SELECT id FROM finance_wallet_recharges WHERE id=:id FOR UPDATE", mapOf("id" to id))
        val r = PayWalletRechargeTable.get(id) ?: walletNotFound(PaymentErrorCodes.WALLET_RECHARGE_NOT_FOUND)
        if (r.payOrderId != order.id || r.payPrice != refund.refundPrice || order.price != r.payPrice || r.payStatus != 1)
            walletConflict(PaymentErrorCodes.AMOUNT_INVALID)
        db.fetchAll("SELECT id FROM finance_wallets WHERE id=:id FOR UPDATE", mapOf("id" to r.walletId))
        val ref = refund.id.toString()
        if (status == 1) {
            PayWalletRechargeStateMachine.ensureCanRequestRefund(r)
            freezes.recomputeFreezePriceInTx(r.walletId)
            val wallet = PayWalletTable.get(r.walletId) ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
            PayWalletFreezeRules.ensureCanFreeze(wallet.balance, wallet.freezePrice, r.totalPrice)
            freezes.placeInTx(PayWalletFreeze(walletId=r.walletId, userId=wallet.userId,
                freezeType=WalletFreezeType.RECHARGE_REFUND, amount=r.totalPrice,
                refType=WalletFreezeRefType.REFUND, refId=ref, reasonCode="refund"))
            PayWalletRechargeTable.update(r.copy(refundStatus=1, refundTotalPrice=r.totalPrice))
            return
        }
        if (recover) {
            check(status == 2 && r.refundStatus == 0)
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            db.execute("""INSERT INTO finance_refund_recoveries(refund_id,recharge_id,wallet_id,due,opened_at,updated_at)
                VALUES (:id,:rid,:wid,:due,:ts,:ts)""",
                mapOf("id" to refund.id,"rid" to id,"wid" to r.walletId,"due" to r.totalPrice,"ts" to now))
            PayWalletRechargeTable.update(r.copy(refundStatus=1, refundTotalPrice=0))
            collectInTx(r.walletId)
            return
        }
        check(r.refundStatus == 1 && r.refundTotalPrice == r.totalPrice)
        check(freezes.finishByRefInTx(WalletFreezeType.RECHARGE_REFUND, WalletFreezeRefType.REFUND, ref,
            if (status == 2) WalletFreezeStatus.CONSUMED else WalletFreezeStatus.RELEASED))
        if (status == 2) {
            applyBalanceUpdate(r.walletId, -r.totalPrice, BIZ_TYPE_RECHARGE_REFUND, id, "Wallet recharge refund")
            PayWalletRechargeTable.update(r.copy(refundStatus=2))
        } else PayWalletRechargeTable.update(r.copy(refundStatus=0, refundTotalPrice=0))
    }

    // Wallet first, then debt rows in a stable order. No order lock is taken by the credit path.
    internal suspend fun collectInTx(walletId: Long, creditId: Long? = null, only: Long? = null, actor: Long? = null) {
        if (db.fetchAll("SELECT refund_id FROM finance_refund_recoveries WHERE wallet_id=:wid AND paid<due LIMIT 1",
                mapOf("wid" to walletId)).isEmpty()) return
        freezes.recomputeFreezePriceInTx(walletId)
        var wallet = PayWalletTable.get(walletId) ?: walletNotFound(PaymentErrorCodes.WALLET_NOT_FOUND)
        val debts = db.fetchAll("""SELECT * FROM finance_refund_recoveries WHERE wallet_id=:wid AND paid<due
            ORDER BY opened_at,refund_id FOR UPDATE""",mapOf("wid" to walletId))
        for (d in debts) {
            val id = d.long("refund_id")
            if (only != null && only != id) continue
            val due = d.long("due")
            val paid = d.long("paid")
            val amount = RecoveryPolicy.collectible(wallet.balance,wallet.freezePrice,due,paid)
            if (amount == 0L) break
            val rid = d.long("recharge_id")
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            val total = paid + amount
            wallet = wallet.copy(balance=wallet.balance-amount,totalExpense=wallet.totalExpense+amount)
            PayWalletTable.update(wallet)
            val entry = insertWithdrawLedger(walletId,BIZ_TYPE_RECHARGE_REFUND,rid,"充值退款追缴", -amount,wallet.balance)
            db.execute("""UPDATE finance_refund_recoveries SET paid=:total,updated_at=:ts WHERE refund_id=:id""",
                mapOf("total" to total,"ts" to now,"id" to id))
            val changed = db.fetchAll("""UPDATE finance_wallet_recharges SET refund_total_price=:total,
                refund_status=:state,updated_at=:ts WHERE id=:rid AND wallet_id=:wid AND refund_status=1
                AND refund_total_price=:paid RETURNING id""",mapOf("total" to total,"state" to (if (total==due) 2 else 1),
                "ts" to now,"rid" to rid,"wid" to walletId,"paid" to paid))
            check(changed.size == 1)
            db.execute("""INSERT INTO finance_refund_events(refund_id,outcome,actor,amount,ledger_id,credit_id,occurred_at)
                VALUES (:id,:outcome,:actor,:amount,:ledger,:credit,:ts)""",
                mapOf("id" to id,"outcome" to (if (total==due) "COLLECTED" else "PARTIAL"),
                    "actor" to actor,"amount" to amount,"ledger" to entry.id,"credit" to creditId,"ts" to now))
            db.execute("""INSERT INTO finance_refund_notices(ledger_id,refund_id,user_id,amount,remaining,created_at)
                VALUES (:ledger,:refund,:user,:amount,:remaining,:ts)""",
                mapOf("ledger" to entry.id,"refund" to id,"user" to wallet.userId,
                    "amount" to amount,"remaining" to due-total,"ts" to now))
        }
    }

    suspend fun markRechargeRefundRequested(id: Long) {
        db.transaction {
            val recharge = PayWalletRechargeTable.get(id)
                ?: walletNotFound(PaymentErrorCodes.WALLET_RECHARGE_NOT_FOUND)
            if (recharge.payOrderId != null) walletConflict(PaymentErrorCodes.WALLET_RECHARGE_CONCURRENT_MODIFIED)
            PayWalletRechargeStateMachine.ensureCanRequestRefund(recharge)
            PayWalletRechargeTable.update(
                recharge.copy(
                    refundStatus = PayWalletRechargeStateMachine.REFUND_STATUS_REQUESTED,
                    refundTotalPrice = recharge.totalPrice
                )
            )
        }
    }

    suspend fun markRechargeRefunded(id: Long) {
        db.transaction {
            val recharge = PayWalletRechargeTable.get(id)
                ?: walletNotFound(PaymentErrorCodes.WALLET_RECHARGE_NOT_FOUND)
            if (recharge.refundStatus == PayWalletRechargeStateMachine.REFUND_STATUS_REFUNDED) {
                return@transaction
            }
            if (recharge.payOrderId != null) walletConflict(PaymentErrorCodes.WALLET_RECHARGE_CONCURRENT_MODIFIED)
            PayWalletRechargeStateMachine.ensureCanMarkRefunded(recharge)

            // Optimistic lock: only update if refundStatus hasn't changed concurrently.
            val updated = PayWalletRechargeTable.query {
                where {
                    and(
                        PayWalletRecharge::id eq id,
                        PayWalletRecharge::refundStatus eq recharge.refundStatus
                    )
                }
            }.update {
                set(PayWalletRecharge::refundStatus, PayWalletRechargeStateMachine.REFUND_STATUS_REFUNDED)
            }
            if (updated == 0L) {
                walletConflict(PaymentErrorCodes.WALLET_RECHARGE_CONCURRENT_MODIFIED)
            }

            applyBalanceUpdate(
                walletId = recharge.walletId,
                price = -recharge.totalPrice,
                bizType = BIZ_TYPE_RECHARGE_REFUND,
                bizId = recharge.id,
                title = "Wallet recharge refund"
            )
        }
    }

    suspend fun getTransactionSummary(walletId: Long): Pair<Long, Long> {
        val transactions = PayWalletTransactionTable.query {
            where {
                PayWalletTransaction::walletId eq walletId
            }
        }.list()

        val totalIncome = transactions.filter { it.price > 0 }.sumOf { it.price }
        val totalExpense = transactions.filter { it.price < 0 }.sumOf { -it.price }
        return Pair(totalIncome, totalExpense)
    }

    suspend fun pageTransactionsForUser(
        userId: Long,
        page: Int,
        size: Int,
        bizType: Int? = null
    ): PageResponse<PayWalletTransaction> {
        // 只读路径：钱包懒创建（首次动钱才建行），新用户无钱包 = 无账变，返回空页而非 500。
        val wallet = getWalletByUserId(userId)
            ?: return PageResponse(emptyList(), 0, page, size, 0)
        return pageTransactions(page, size, wallet.id, bizType)
    }

    suspend fun pageRechargesForUser(
        userId: Long,
        page: Int,
        size: Int,
        payStatus: Int? = null
    ): PageResponse<PayWalletRecharge> {
        // 只读路径：无钱包 = 无充值单，返回空页（钱包懒创建语义，见 pageTransactionsForUser）。
        val wallet = getWalletByUserId(userId)
            ?: return PageResponse(emptyList(), 0, page, size, 0)
        return pageRecharges(page, size, wallet.id, payStatus)
    }

    suspend fun getTransactionSummaryForUser(userId: Long): Pair<Long, Long> {
        // 只读路径：无钱包 = 零支出零充值（钱包懒创建语义）。
        val wallet = getWalletByUserId(userId) ?: return 0L to 0L
        return getTransactionSummary(wallet.id)
    }

    /**
     * 财务总览轻量版（P1）：钱包资金聚合 + 提现分状态聚合。
     * 走 DB SUM/COUNT 聚合（不 list 全表，随规模可扩展）；只 embed postgresql，用 `::bigint`
     * 保证 SUM(numeric) 映射回 Long。金额单位=分。
     */
    suspend fun getFinanceOverview(): controller.admin.wallet.dto.WalletOverviewVO {
        val w = db.fetchAll(
            "SELECT COUNT(*) AS c, " +
                "COALESCE(SUM(balance),0)::bigint AS bal, " +
                "COALESCE(SUM(freeze_price),0)::bigint AS frz, " +
                "COALESCE(SUM(total_recharge),0)::bigint AS rec, " +
                "COALESCE(SUM(total_expense),0)::bigint AS exp " +
                "FROM finance_wallets"
        ).firstOrNull()
        val walletCount = w?.long("c") ?: 0L
        val totalBalance = w?.long("bal") ?: 0L
        val totalFrozen = w?.long("frz") ?: 0L
        val totalRecharge = w?.long("rec") ?: 0L
        val totalExpense = w?.long("exp") ?: 0L

        // 提现按状态聚合（pending=0 / approved=1 / paid=3）
        val rows = if (!finance.FinanceAccess.current.withdrawal) emptyList() else db.fetchAll(
            "SELECT status, COUNT(*) AS c, COALESCE(SUM(amount),0)::bigint AS amt " +
                "FROM finance_wallet_withdraw_orders GROUP BY status"
        )
        var pc = 0L; var pa = 0L; var ac = 0L; var aa = 0L; var dc = 0L; var da = 0L
        var hc = 0L; var ha = 0L
        for (r in rows) {
            val c = r.long("c"); val amt = r.long("amt")
            when (r.int("status")) {
                WithdrawStateMachine.PENDING -> { pc = c; pa = amt }
                WithdrawStateMachine.APPROVED -> { ac = c; aa = amt }
                WithdrawStateMachine.ON_HOLD -> { hc = c; ha = amt }
                WithdrawStateMachine.PAID -> { dc = c; da = amt }
            }
        }

        return controller.admin.wallet.dto.WalletOverviewVO(
            walletCount = walletCount,
            totalBalance = totalBalance,
            totalFrozen = totalFrozen,
            totalAvailable = totalBalance - totalFrozen,
            totalRecharge = totalRecharge,
            totalExpense = totalExpense,
            withdrawPendingCount = pc, withdrawPendingAmount = pa,
            withdrawApprovedCount = ac, withdrawApprovedAmount = aa,
            withdrawOnHoldCount = hc, withdrawOnHoldAmount = ha,
            withdrawPaidCount = dc, withdrawPaidAmount = da,
        )
    }
}

internal fun validRechargeQuote(
    id: Long?, pay: Long, bonus: Long, total: Long, plan: model.PayWalletRechargePackage?,
): Boolean {
    if (pay <= 0 || bonus < 0 || pay > Long.MAX_VALUE - bonus || total != pay + bonus) return false
    if (id == null) return bonus == 0L
    return plan != null && plan.id == id && plan.status == 1 && plan.payPrice == pay && plan.bonusPrice == bonus
}
