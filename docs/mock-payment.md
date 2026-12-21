# 模拟支付（沙箱）联调

在没接真实支付平台时，跑通「下单 → 收银台 → 回调 → 业务解锁」，**包括失败路径**。

## 一次性开启

模拟支付默认关闭。只允许在 Neton 的 `dev` 或 `test` 环境使用。
先用部署环境变量 `NETON_PAYMENT_ALLOW_MOCK=true` 启动，再打开数据库全局设置：

```bash
# 1) 把各模块的配置定义同步进 system_settings（缺失项按默认值建行）
curl -X POST http://127.0.0.1:8180/admin/system/setting/sync -H "Authorization: Bearer <admin token>"

# 2) 打开模拟支付
curl -X POST http://127.0.0.1:8180/admin/system/setting/update \
  -H "Authorization: Bearer <admin token>" -H "Content-Type: application/json" \
  -d '{"key":"payment.mock.enabled","value":"true"}'
```

也可以直接在后台「系统设置」里找到**模拟支付模式**打开。

> 生产环境不会启用模拟收银台或回调，即使错误打开部署变量和数据库设置。
> 开发和测试环境开启模拟模式后，真实渠道不可用；联调真实渠道前请关闭模拟模式。
>
> 收银台通道列表（`/app/pay/channel/list`、`/app/pay/channel/get-enable-code-list`）与下单走同一条互斥：
> 开着只列沙箱通道，关着只列真实通道 —— 用户能看到的通道都真能下单。

## 跑一遍

```bash
# 1) 取可用通道（沙箱开启时只会看到 sandbox_* 通道）
curl http://127.0.0.1:8180/app/pay/channel/list
# → [{"code":"sandbox_alipay","method":"ALIPAY","displayMode":"REDIRECT_URL",...}]

# 2) 下单（以单条内容购买为例），channelCode 必传
curl -X POST "http://127.0.0.1:8180/app/content/purchase/create?itemId=1&channelCode=sandbox_alipay" \
  -H "Authorization: Bearer <user token>"
# → { "orderId":1, "displayMode":"REDIRECT_URL", "payload":"/app/pay/mock/checkout?...", ... }
```

3. 浏览器打开返回的 `payload`，会看到只有两个按钮的收银台：

- **支付成功** → 触发回调 → 订单置为已支付 → 发 `PayOrderPaidEvent` → 业务解锁；
- **支付失败** → 订单**保持待支付**。这是刻意的：真实渠道里一次失败不代表单子作废，
  用户可能换个方式再付，订单应继续等待，直到超时由关单任务处理。

## 验证解锁

```sql
select id, merchant_order_id, status from finance_orders order by id desc limit 5;  -- status: 0待支付 1已支付 2已退款 3已关闭
select * from content_purchase order by id desc limit 5;                        -- 单条内容购买
select * from content_member_vip order by id desc limit 5;                      -- VIP 开通
```

## 常见问题

**收银台 404** —— 模拟支付没开。关闭时相关端点一律 404（不是 403，403 等于告诉对方这里有后门）。

**下单报「不可用的支付通道」** —— 三种可能：通道码不存在、通道 `status != 1`、
或**沙箱开关与通道所属平台不匹配**（沙箱开着却用真实平台的通道，反之亦然）。

**点了成功但没解锁** —— 看 `merchant_order_id` 的业务前缀是否被某个监听者认领
（content 认 `content:item:` 与 `content:vip:`）。前缀不匹配时监听者会跳过，
订单仍会变成已支付。

## 掉单：同步支付状态（真实渠道与隔离沙箱）

用户付了钱但回调没到时，不要改库、也没有「手动标记已支付」——没有平台凭证改订单状态等于凭空发钱。

- 定时任务 `pay-order-reconcile` 每轮对超过 2 分钟的待支付订单向平台查单，确认已付且金额相符才置为已支付。
- 后台「支付订单」对待支付订单有「同步支付状态」（`POST /admin/pay/order/sync/{id}`，权限 `pay:order:sync`）：立即查这一笔。
  结果：`PAID` 已确认并入账 / `WAITING` 平台显示未付 /
  `QUERY_FAILED` 查单出错 / `AMOUNT_MISMATCH` 已付但金额不符（不入账，人工核查）/ `ALREADY_FINAL` 已不是待支付。
- 沙箱选择「已付款，模拟丢失回调」只存渠道回执。同步支付状态或运行对账任务后，核对钱包只入账一次。
- 线下收款（对公转账等）由业务方自己的手动入账功能处理，不经过支付订单。

## 钱包充值与回调重放

仅在隔离测试库启用模拟支付。创建实付 1000 分、赠送 100 分的启用套餐，用空钱包选择 sandbox_alipay 下单。在模拟收银台选择支付成功，返回客户端查看账变明细。在另一浏览器重新打开同一收银台地址，再点一次支付成功。

- 充值订单应只有一条，实付 10 元、赠送 1 元、到账 11 元，状态为已支付。
- 钱包流水应只有一条充值记录，业务 ID 为充值单 ID，可用余额为 11 元。
- 通用支付接口保留 `wallet:recharge:` 前缀供钱包专用。钱包在预支付前绑定支付单和渠道，回调按支付单、商户单号、渠道和实付金额核对。只有同渠道待支付的沙箱订单可重复打开收银台。

## 真实渠道准备与超时处理

1. 支付宝 WAP 渠道的平台代码用 `alipay`。通过受控渠道配置维护 appId、privateKey、alipayPublicKey 和 sellerId，私钥不要写入版本库。默认网关为支付宝 HTTPS 网关。
2. 设置进程环境变量 `NETON_PAYMENT_PUBLIC_ORIGIN=https://<公网域名>`，不带路径。显式注入 PayCallbackHooks 时该配置由宿主管理。通知路径为 `/app/pay/channel-notify/<渠道代码>`。缺少 HTTPS 通知地址或必要配置时，不展示支付宝渠道，也不接受新单。配置检查无法证明密钥有效，应单独联调真实商户。
3. 默认过期时间为创建后 30 分钟。每 10 分钟查两分钟前的待支付单，每 5 分钟检查过期单。过期先查单，已付走同一入账事务。支付宝待付调用 alipay.trade.close，验签、业务码和商户单号都通过后关单。查单已确认关闭也可关单。其他渠道未提供可靠关单能力时保留待支付，人工核查。
4. 查单失败、金额不符或关单未确认时，保留待支付并轮转重试。按最近检查时间从早到晚选单，未查过的优先。用以下只读查询查看最近结果及充值账差，禁止依据本地超时手工加钱。

```sql
SELECT o.id, o.channel_code, o.expire_time, c.result, c.attempts, c.checked_at
FROM finance_orders o LEFT JOIN finance_order_checks c ON o.id=c.order_id
WHERE o.status=0 ORDER BY c.checked_at NULLS FIRST;
SELECT * FROM finance_recharge_discrepancies;
```

差异视图核对已绑定支付单的充值记录、金额、赠送、渠道和钱包流水。此处为逐单查证与内部对账，渠道结算日账单、手续费及退款清算需另行核对。

V008 对已关闭支付单回填关联充值状态。支付单状态 3 对应充值单状态 2。检查时在财务中心按支付单 ID 过滤充值订单，确认状态为已关闭，并在钱包流水中按充值单 ID 验证没有入账。
