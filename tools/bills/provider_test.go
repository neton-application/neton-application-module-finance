package main

import (
	"archive/zip"
	"bytes"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha1"
	"fmt"
	"golang.org/x/text/encoding/simplifiedchinese"
	"io"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"
)

type transport func(*http.Request) *http.Response

func (t transport) RoundTrip(r *http.Request) (*http.Response, error) { return t(r), nil }
func reply(s string) *http.Response {
	return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(s))}
}
func rejects(t *testing.T, fn func()) {
	t.Helper()
	defer func() {
		if recover() == nil {
			t.Error("invalid input accepted")
		}
	}()
	fn()
}

const day = "2026-12-21"
const wxBill = "交易时间,商户号,微信支付订单号,商户订单号,交易状态,货币种类,订单金额,应结订单金额,手续费\n" +
	"2026-12-21 10:10:10,10001,WX1,WALLET_R_15,SUCCESS,CNY,10.00,9.00,0.05\n总交易单数,手续费总金额\n1,0.05\n"

func fake() Gateway {
	key := must(rsa.GenerateKey(rand.Reader, 2048))
	return Gateway{Config: Config{AppID: "app", Merchant: "10001", PublicKeyID: "PUB1", Serial: "ABC"}, client: &http.Client{}, key: key, public: &key.PublicKey}
}
func TestSignedWechatDownload(t *testing.T) {
	g := fake()
	raw := wxBill
	badSig := false
	g.client.Transport = transport(func(r *http.Request) *http.Response {
		if !strings.HasPrefix(r.Header.Get("Authorization"), "WECHATPAY2-SHA256-RSA2048 ") {
			t.Fatal("missing auth")
		}
		if r.URL.Path == "/v3/billdownload/file" {
			return reply(raw)
		}
		if r.URL.Path != "/v3/bill/tradebill" || r.URL.Query().Get("bill_date") != day {
			t.Fatal("unexpected URL")
		}
		payload := fmt.Sprintf(`{"download_url":"https://api.mch.weixin.qq.com/v3/billdownload/file?token=fixture","hash_type":"SHA1","hash_value":"%x"}`, sha1.Sum([]byte(wxBill)))
		res := reply(payload)
		ts := strconv.FormatInt(time.Now().Unix(), 10)
		res.Header.Set("Wechatpay-Timestamp", ts)
		res.Header.Set("Wechatpay-Serial", "PUB1")
		res.Header.Set("Wechatpay-Nonce", "N")
		if badSig {
			payload += "x"
		}
		res.Header.Set("Wechatpay-Signature", g.sign(ts+"\nN\n"+payload+"\n"))
		return res
	})
	lines := parse(g.wechat(day), "wechatpay", day, "10001")
	if len(lines) != 1 || lines[0].Merchant != "wallet:recharge:15" || lines[0].Fee != 5 || lines[0].Base != 900 {
		t.Fatal(lines)
	}
	raw += "changed"
	rejects(t, func() { g.wechat(day) })
	raw = wxBill
	badSig = true
	rejects(t, func() { g.wechat(day) })
}
func TestSignedAlipayDownload(t *testing.T) {
	g := fake()
	var buf bytes.Buffer
	z := zip.NewWriter(&buf)
	detail := must(z.Create("data.csv"))
	csv := "#测试\n支付宝交易号,商户订单号,业务类型,完成时间,订单金额（元）,服务费（元）,退款批次号\nA,order01,交易,2026-12-21 11:01:00,10.00,-0.06,\nB,order01,退款,2026-12-21 12:01:00,-1.00,0.01,RF0001\n"
	must(detail.Write(must(simplifiedchinese.GBK.NewEncoder().Bytes([]byte(csv)))))
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	bad := false
	g.client.Transport = transport(func(r *http.Request) *http.Response {
		if r.URL.Host == "billdownload.alipay.com" {
			return reply(buf.String())
		}
		if r.Method != "POST" || r.FormValue("method") != "alipay.data.dataservice.bill.downloadurl.query" || r.FormValue("sign") == "" {
			t.Fatal("missing request")
		}
		payload := `{"code":"10000","bill_download_url":"https://billdownload.alipay.com/file"}`
		sig := g.sign(payload)
		if bad {
			sig = g.sign("{}")
		}
		return reply(fmt.Sprintf(`{"alipay_data_dataservice_bill_downloadurl_query_response":%s,"sign":"%s"}`, payload, sig))
	})
	lines := parse(g.alipay(day), "alipay", day, "")
	if len(lines) != 2 || lines[0].Fee != 6 || lines[1].Fee != -1 || lines[1].Amount != -100 || lines[1].RefundNo != "RF0001" || lines[1].Base != -100 {
		t.Fatal(lines)
	}
	bad = true
	rejects(t, func() { g.alipay(day) })
}
func TestControls(t *testing.T) {
	for _, s := range []string{"0.001", "1e3", "", "NaN"} {
		rejects(t, func() { cents(s) })
	}
	for _, s := range []string{"http://api.mch.weixin.qq.com/a", "https://invalid.example/b"} {
		rejects(t, func() { downloadURL(s, "api.mch.weixin.qq.com") })
	}
	for _, s := range []string{strings.Replace(wxBill, "10001", "10002", 1), strings.Replace(wxBill, "1,0.05", "2,0.05", 1), strings.Replace(wxBill, "1,0.05", "1,0.04", 1), strings.Replace(wxBill, "CNY", "USD", 1), strings.Replace(wxBill, day, "2026-12-20", 1)} {
		rejects(t, func() { parse([]byte(s), "wechatpay", day, "10001") })
	}
}
