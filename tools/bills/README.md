# 渠道日账单

本工具作为独立定时任务运行。下载、解压、字符集转换和账单导入均在工作进程中完成。支付服务无需等待文件下载。入口为财务中心 → 支付订单 → 渠道日账单。查询沿用 `pay:order:query`，处理沿用 `pay:order:sync`。核查与重新打开均要求填写原因，保留操作人、时间和历史，数据变化后旧结论不再适用。核查不会改支付状态、触发入账或调整余额。

## 配置

1. 在隔离库验证 V009 和 `tests/daily_bills.sql`。在此目录执行 `go test ./...`、`go vet ./...` 和 `go build -o privchat-finance-bills .`。运行时需要 psql。
2. 将二进制安装到 `/usr/local/libexec/privchat-finance-bills`，两个同名 systemd 单元安装到 /etc/systemd/system。未配置真实商户时保持 timer 停用。
3. 用仅限服务账号读取的 `/etc/privchat/finance-bills.env` 设置 PGHOST、PGPORT、PGUSER、PGDATABASE、PGPASSFILE。数据库角色仅需 TEMP、读取渠道及模拟支付设置、查询及插入日账单与明细、使用日账单序列。不要授予修改订单或钱包的权限。密钥文件使用 0600，PKCS#8 或 PKCS#1 私钥，PKIX 公钥。
4. 在 `/etc/privchat/finance-bills.json` 配置商户数组。Channel 必须与后台渠道编码相同，每个账单主体对应一条独立渠道。共享商户号的多条支付通道需要事先统一订单归属，避免全商户账单产生误差。微信采用普通商户、微信支付公钥模式。支付宝采用 RSA2 公钥模式。

```json
[
  {"Provider":"wechatpay","Channel":"wechat_h5","AppID":"wxAPP","Merchant":"商户号","Serial":"商户证书序列号","PublicKeyID":"PUB_KEY_ID_...","PrivateKeyFile":"/etc/privchat/wx-private.pem","PublicKeyFile":"/etc/privchat/wx-public.pem"},
  {"Provider":"alipay","Channel":"alipay_wap","AppID":"支付宝应用编号","PrivateKeyFile":"/etc/privchat/ali-private.pem","PublicKeyFile":"/etc/privchat/ali-public.pem"}
]
```

5. 真实商户验收通过后才启用定时器。北京时间每天 11:15、15:15 拉取前一天，补采可指定 `-day YYYY-MM-DD`。当天的生产账单不允许导入。相同归一化内容重复执行无副作用，同日不同内容会报错，保留原记录。检查 systemd 日志并向渠道确认差异，禁止直接覆盖。

## 收银台与核查

微信渠道 platformCode 为 wechatpay，method 为 WECHAT，displayMode 为 REDIRECT_URL。配置 appId、mchId、serialNo、apiV3Key、privateKey、publicKeyId、publicKey。需开通 H5 支付并配置允许的域名，设置 NETON_PAYMENT_PUBLIC_ORIGIN 和可信代理的客户端地址解析。实际唤起微信需要在商户允许的移动网页环境验证。微信回调必须保留请求原文和 Wechatpay 签名头。钱包单号在渠道侧转换为 WALLET_R_加数值 ID，回调、查单和账单恢复原号。无有效签名或不能确认付款时不入账。

金额统一用分。费率用万分数，下单后保持快照。单笔预期手续费按微信应结金额或支付宝订单金额乘费率，四舍五入到分。旧单费率未知、特殊优惠、阶梯费率及退款退费交由人工核查。退款以负金额和负退费显示。此处核对交易账单，银行实际结算独立核对。原始文件不落库，单个下载和解压明细上限 128 MiB。

沙箱可用 `-fixture` 指定微信 CSV 或支付宝 ZIP，分别限定 sandbox_wechat、sandbox_alipay，数据库须显式启用模拟支付。仅在测试库使用。微信校验签名、账单散列和合计，支付宝校验签名和 HTTPS 下载域名，读取 GB18030 或 UTF-8 交易明细。
