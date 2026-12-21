# Finance 功能配置

在产品的 `config/application.conf` 设置下列开关。模块使用 Neton ConfigLoader 合并环境文件、环境变量和命令行参数，启动时读取一次。每个未配置的布尔值默认开启。显式填写非法布尔值会阻止启动。

```toml
[finance]
enabled = true
payment = true
wallet = true
withdrawal = true
billing = false
jobs = true
recharge = true
red_packet = true
transfer = true
```

| 开关 | 作用范围 | 依赖 |
| --- | --- | --- |
| enabled | 财务根菜单、所有财务功能和任务的总开关 | 无 |
| payment | 渠道、支付订单、退款、渠道转账、回调、模拟支付、支付设置 | enabled |
| wallet | 资金钱包、冻结、流水、后台充值记录与套餐 | enabled |
| withdrawal | 银行卡与提现，关闭时钱包总览跳过提现统计 | wallet |
| billing | 消费账户、预留、流水、人工入账、赠送与撤回 | enabled |
| recharge | 客户端套餐列表、创建充值单和提交支付 | wallet 和 payment |
| red_packet | 个人及群聊红包 | wallet |
| transfer | 个人转账，后台渠道转账仍归 payment | wallet |
| jobs | 订单过期和支付对账，保留原任务 ID 与调度配置 | payment |

在线创建充值、提交渠道支付和支付成功入账监听同时依赖 wallet 和 payment。停用前应先核对在途充值、支付和提现。禁用 jobs 后调度器不会注册两个支付任务，历史任务配置和日志保留。已提交资金事件的 PrivChat 消息投递由产品模块负责。

业务规则按 `finance.payment`、`finance.wallet`、`finance.withdrawal`、`finance.billing` 分包。共享资金操作和产品集成接口仍在 `logic` 下。保留原 API、权限码、迁移历史和 finance_ 数据表。功能开关与已有 RBAC 授权取交集，超级管理员的通配权限也受控制器检查。禁用项在菜单、角色授权列表和控制台页签中过滤，编辑其他授权不会清空禁用项，重开前需复核原授权。变更后重启服务并刷新控制台。

验证时执行 FinanceFeaturesTest 和用户分页 PostgreSQL smoke。后者使用 PrivChat 的 wallet_users.sql 隔离库，检查消费账户关闭、拒绝访问、重开与原余额。

## App 能力发现

已登录的客户端请求 `GET /app/finance/capabilities`，读取响应 data 的 wallet、recharge、withdrawal、redPacket、transfer 五个布尔值。总开关关闭时接口仍可查询，全部返回 false。客户端无需解析服务端配置。billing 只控制消费账户，独立于这五项能力。

关闭 recharge 后保留充值记录查询和已有订单的支付回调。充值套餐的实付和赠送金额以当前有效套餐为准，无套餐时仅支持等额充值。移动端仅展示支持 HTTPS 跳转的网页收银台。
