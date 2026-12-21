// Daily reconciliation worker. Output contains counts only. PostgreSQL credentials use libpq.
package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/csv"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

type Line struct {
	Merchant, Trade, Kind string
	Amount, Base, Fee     int64
	RefundNo              string `json:",omitempty"`
}

var money = regexp.MustCompile(`^-?[0-9]{1,12}(\.[0-9]{1,2})?$`)

func cents(s string) int64 {
	demand(money.MatchString(s), "invalid money")
	whole, frac, _ := strings.Cut(strings.TrimPrefix(s, "-"), ".")
	n := must(strconv.ParseInt(whole+(frac + "00")[:2], 10, 64))
	if strings.HasPrefix(s, "-") {
		return -n
	}
	return n
}
func clean(s string) string { return strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(s), "`")) }
func parse(b []byte, provider, day, merchant string) []Line {
	demand(utf8.Valid(b) && !bytes.Contains(b, []byte("�")), "invalid encoding")
	rd := csv.NewReader(bytes.NewReader(bytes.TrimPrefix(b, []byte("\xef\xbb\xbf"))))
	rd.FieldsPerRecord = -1
	rd.Comment = '#'
	rd.TrimLeadingSpace = true
	var out []Line
	var head map[string]int
	wx := provider == "wechatpay"
	var feeTotal int64
	summary := false
	for {
		row, err := rd.Read()
		if err == io.EOF {
			break
		}
		demand(err == nil, "malformed bill CSV")
		for i, s := range row {
			row[i] = clean(s)
		}
		if head == nil {
			if len(row) < 4 {
				continue
			}
			head = map[string]int{}
			for i, key := range row {
				key = strings.TrimSuffix(strings.TrimSuffix(key, "（元）"), "(元)")
				if key != "" {
					_, exists := head[key]
					demand(!exists, "duplicate column")
					head[key] = i
				}
			}
			continue
		}
		if wx && row[0] == "总交易单数" {
			totals := must(rd.Read())
			demand(len(totals) >= len(row) && clean(totals[0]) == strconv.Itoa(len(out)), "count mismatch")
			for i, key := range row {
				if key == "手续费总金额" {
					demand(cents(clean(totals[i])) == feeTotal, "fee control total mismatch")
					summary = true
				}
			}
			continue
		}
		demand(!summary, "unexpected data after totals")
		get := func(names ...string) string {
			for _, key := range names {
				if i, ok := head[key]; ok && i < len(row) && row[i] != "" {
					return row[i]
				}
			}
			panic("missing CSV field " + names[0])
		}
		optional := func(names ...string) string {
			for _, k := range names {
				if i, ok := head[k]; ok && i < len(row) && row[i] != "" {
					return row[i]
				}
			}
			return ""
		}
		l := Line{Kind: "PAY", Merchant: get("商户订单号")}
		if wx {
			demand(get("商户号") == merchant && get("货币种类") == "CNY", "wrong merchant or currency")
			demand(strings.HasPrefix(get("交易时间"), day), "wrong bill date")
			l.Trade = get("微信支付订单号", "微信订单号")
			if strings.HasPrefix(l.Merchant, "WALLET_R_") {
				l.Merchant = "wallet:recharge:" + strings.TrimPrefix(l.Merchant, "WALLET_R_")
			}
			switch get("交易状态") {
			case "SUCCESS":
				l.Amount = cents(get("订单金额"))
				l.Base = cents(get("应结订单金额", "订单金额"))
			case "REFUND":
				l.Kind = "REFUND"
				l.Amount = -abs(cents(get("申请退款金额", "退款金额")))
				l.Base = -abs(cents(get("退款金额", "申请退款金额")))
				l.RefundNo = optional("商户退款单号")
			default:
				panic("unsupported WeChat transaction")
			}
			l.Fee = cents(get("手续费"))
		} else {
			l.Trade = get("支付宝交易号")
			demand(strings.HasPrefix(get("完成时间", "交易完成时间", "付款时间"), day), "wrong bill date")
			l.Amount = cents(get("订单金额"))
			l.Fee = abs(cents(get("服务费")))
			switch get("业务类型") {
			case "交易", "收款":
				l.Base = l.Amount
			case "退款":
				l.Kind = "REFUND"
				l.Amount = -abs(l.Amount)
				l.Fee = -cents(get("服务费"))
				l.Base = l.Amount
				l.RefundNo = optional("退款批次号", "商户退款单号", "退款请求号")
			default:
				panic("unsupported Alipay transaction")
			}
		}
		demand(len(l.Merchant) <= 128 && len(l.Trade) <= 128, "invalid order number")
		if l.Kind == "PAY" {
			demand(l.Amount > 0 && l.Base >= 0 && l.Fee >= 0, "invalid payment")
		}
		feeTotal += l.Fee
		out = append(out, l)
	}
	demand(head != nil && (!wx || summary), "missing headers or totals")
	demand(len(out) > 0 || summary, "unverified empty statement")
	return out
}
func abs(n int64) int64 {
	if n < 0 {
		return -n
	}
	return n
}

func importRows(c Config, day string, lines []Line, fixture bool) {
	provider := c.Provider
	if fixture {
		provider = "sandbox"
	}
	data := must(json.Marshal(lines))
	digest := sha256.Sum256(data)
	enc := base64.StdEncoding.EncodeToString(data)
	// Only base64 crosses the SQL boundary. Fail before writing on a changed statement.
	sql := `BEGIN;
CREATE TEMP TABLE incoming(payload text);
COPY incoming FROM STDIN;
` + enc + "\n\\.\n" + `
CREATE TEMP TABLE args AS SELECT :'code' AS channel, :'day'::date AS day, :'provider' AS provider,
 :'merchant' AS merchant, :'app' AS app, :'digest' AS digest;
SELECT pg_advisory_xact_lock(hashtext(channel),day-DATE '2000-01-01') FROM args;
DO $do$
DECLARE a args%ROWTYPE; b bigint;
BEGIN
 SELECT * INTO STRICT a FROM args;
 IF NOT EXISTS (SELECT FROM finance_channels c WHERE c.code=a.channel AND c.platform_code=a.provider
  AND (a.provider='sandbox' OR (c.config::jsonb->>'appId'=a.app AND
       (a.provider='alipay' OR c.config::jsonb->>'mchId'=a.merchant))))
 THEN RAISE EXCEPTION 'channel mapping mismatch'; END IF;
 IF a.provider='sandbox' AND NOT EXISTS (SELECT FROM system_settings WHERE setting_key='payment.mock.enabled' AND value='true')
 THEN RAISE EXCEPTION 'sandbox disabled'; END IF;
 SELECT id INTO b FROM finance_daily_bills WHERE channel_code=a.channel AND bill_day=a.day;
 IF FOUND THEN
   IF NOT EXISTS(SELECT FROM finance_daily_bills WHERE id=b AND digest=a.digest AND provider=a.provider)
     THEN RAISE EXCEPTION 'conflicting bill, investigate before replacement'; END IF;
   RETURN;
 END IF;
 INSERT INTO finance_daily_bills(channel_code,bill_day,provider,digest) VALUES(a.channel,a.day,a.provider,a.digest) RETURNING id INTO b;
 INSERT INTO finance_bill_lines(bill_id,line_no,merchant,trade_no,amount,fee,fee_base,kind,refund_no)
 SELECT b,n,x->>'Merchant',x->>'Trade',(x->>'Amount')::bigint,(x->>'Fee')::bigint,(x->>'Base')::bigint,x->>'Kind',x->>'RefundNo'
 FROM incoming, jsonb_array_elements(convert_from(decode(payload,'base64'),'UTF8')::jsonb) WITH ORDINALITY AS item(x,n);
END $do$;
COMMIT;`
	args := []string{"-Xq", "-v", "ON_ERROR_STOP=1"}
	for k, v := range map[string]string{"code": c.Channel, "day": day, "provider": provider, "merchant": c.Merchant, "app": c.AppID, "digest": fmt.Sprintf("%x", digest)} {
		args = append(args, "-v", k+"="+v)
	}
	cmd := exec.Command("psql", args...)
	cmd.Stdin = strings.NewReader(sql)
	cmd.Stderr = os.Stderr
	demand(cmd.Run() == nil, "bill import failed")
}
func run(c Config, day, fixture string) (ok bool) {
	defer func() {
		if r := recover(); r != nil {
			fmt.Fprintln(os.Stderr, c.Channel, day, "failed:", r)
		}
	}()
	demand(c.Provider == "wechatpay" || c.Provider == "alipay", "unknown provider")
	var b []byte
	if fixture != "" {
		demand(c.Channel == "sandbox_"+map[string]string{"wechatpay": "wechat", "alipay": "alipay"}[c.Provider], "fixture requires sandbox channel")
		f := must(os.Open(fixture))
		defer f.Close()
		b = bounded(f)
		if c.Provider == "alipay" {
			b = detail(b)
		}
	} else {
		g := gateway(c)
		if c.Provider == "wechatpay" {
			b = g.wechat(day)
		} else {
			b = g.alipay(day)
		}
	}
	lines := parse(b, c.Provider, day, c.Merchant)
	importRows(c, day, lines, fixture != "")
	fmt.Println(c.Channel, day, len(lines), "rows verified")
	return true
}
func main() {
	file := flag.String("config", "", "JSON array of merchant configurations")
	day := flag.String("day", time.Now().In(cst).AddDate(0, 0, -1).Format("2006-01-02"), "Beijing day")
	fixture := flag.String("fixture", "", "local sandbox bill only")
	flag.Parse()
	d := must(time.ParseInLocation("2006-01-02", *day, cst))
	demand(*fixture != "" || !d.AddDate(0, 0, 1).After(time.Now()), "only completed days")
	var configs []Config
	demand(json.Unmarshal(must(os.ReadFile(*file)), &configs) == nil && len(configs) > 0, "invalid config")
	demand(*fixture == "" || len(configs) == 1, "one fixture at a time")
	ok := true
	for _, c := range configs {
		if !run(c, *day, *fixture) {
			ok = false
		}
	}
	if !ok {
		os.Exit(1)
	}
}
