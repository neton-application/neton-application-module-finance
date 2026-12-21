package main

import (
	"archive/zip"
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/text/encoding/simplifiedchinese"
)

type Config struct {
	Provider, Channel, AppID, Merchant, Serial, PublicKeyID, PrivateKeyFile, PublicKeyFile string
}
type Gateway struct {
	Config
	key    *rsa.PrivateKey
	public *rsa.PublicKey
	client *http.Client
}

const limit = 128 << 20

var cst = time.FixedZone("CST", 8*3600)

func demand(ok bool, msg string) {
	if !ok {
		panic(errors.New(msg))
	}
}
func must[T any](v T, e error) T {
	if e != nil {
		panic(e)
	}
	return v
}
func der(path string, secret bool) []byte {
	if secret {
		demand(must(os.Stat(path)).Mode().Perm()&0077 == 0, "private key must be owner-only")
	}
	b := must(os.ReadFile(path))
	p, _ := pem.Decode(b)
	if p != nil {
		return p.Bytes
	}
	return must(base64.StdEncoding.DecodeString(strings.TrimSpace(string(b))))
}
func gateway(c Config) Gateway {
	pk := der(c.PrivateKeyFile, true)
	var key *rsa.PrivateKey
	if x, e := x509.ParsePKCS8PrivateKey(pk); e == nil {
		key = x.(*rsa.PrivateKey)
	} else {
		key = must(x509.ParsePKCS1PrivateKey(pk))
	}
	pub := must(x509.ParsePKIXPublicKey(der(c.PublicKeyFile, false))).(*rsa.PublicKey)
	demand(key.N.BitLen() >= 2048 && pub.N.BitLen() >= 2048, "RSA key size")
	return Gateway{c, key, pub, &http.Client{Timeout: 90 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
}
func (g Gateway) sign(s string) string {
	h := sha256.Sum256([]byte(s))
	return base64.StdEncoding.EncodeToString(must(rsa.SignPKCS1v15(rand.Reader, g.key, crypto.SHA256, h[:])))
}
func (g Gateway) verify(raw []byte, s string) {
	h := sha256.Sum256(raw)
	demand(rsa.VerifyPKCS1v15(g.public, crypto.SHA256, h[:], must(base64.StdEncoding.DecodeString(s))) == nil, "invalid provider signature")
}
func bounded(r io.Reader) []byte {
	b := must(io.ReadAll(io.LimitReader(r, limit+1)))
	demand(len(b) > 0 && len(b) <= limit, "invalid bill size")
	return b
}
func (g Gateway) send(req *http.Request) ([]byte, http.Header) {
	resp, e := g.client.Do(req)
	demand(e == nil, "provider request failed")
	defer resp.Body.Close()
	demand(resp.StatusCode == 200, fmt.Sprintf("provider HTTP %d", resp.StatusCode))
	return bounded(resp.Body), resp.Header
}
func downloadURL(s string, hosts ...string) *url.URL {
	u, e := url.Parse(s)
	demand(e == nil && u.Scheme == "https" && u.User == nil && u.Fragment == "" && u.Path != "", "invalid bill URL")
	for _, h := range hosts {
		if u.Host == h {
			return u
		}
	}
	panic("unexpected bill host")
}
func (g Gateway) wxGet(target string) ([]byte, http.Header) {
	u := downloadURL(target, "api.mch.weixin.qq.com", "api2.mch.weixin.qq.com")
	nonce := hex.EncodeToString(must(randBytes(16)))
	ts := time.Now().Unix()
	sig := g.sign(fmt.Sprintf("GET\n%s\n%d\n%s\n\n", u.RequestURI(), ts, nonce))
	req := must(http.NewRequest("GET", u.String(), nil))
	req.Header.Set("Wechatpay-Serial", g.PublicKeyID)
	req.Header.Set("Authorization", fmt.Sprintf(`WECHATPAY2-SHA256-RSA2048 mchid="%s",nonce_str="%s",timestamp="%d",serial_no="%s",signature="%s"`, g.Merchant, nonce, ts, g.Serial, sig))
	return g.send(req)
}
func randBytes(n int) ([]byte, error) { b := make([]byte, n); _, e := rand.Read(b); return b, e }
func (g Gateway) wechat(day string) []byte {
	demand(g.Merchant != "" && g.Serial != "" && g.PublicKeyID != "", "incomplete WeChat config")
	body, h := g.wxGet("https://api.mch.weixin.qq.com/v3/bill/tradebill?bill_date=" + day + "&bill_type=ALL")
	ts, nonce := h.Get("Wechatpay-Timestamp"), h.Get("Wechatpay-Nonce")
	delta := time.Since(time.Unix(must(strconv.ParseInt(ts, 10, 64)), 0))
	demand(nonce != "" && delta >= -5*time.Minute && delta <= 5*time.Minute && h.Get("Wechatpay-Serial") == g.PublicKeyID, "invalid WeChat headers")
	g.verify([]byte(ts+"\n"+nonce+"\n"+string(body)+"\n"), h.Get("Wechatpay-Signature"))
	var meta map[string]string
	demand(json.Unmarshal(body, &meta) == nil, "invalid tradebill response")
	file, _ := g.wxGet(meta["download_url"])
	var checksum string
	switch meta["hash_type"] {
	case "SHA1":
		sum := sha1.Sum(file)
		checksum = hex.EncodeToString(sum[:])
	case "SHA256":
		sum := sha256.Sum256(file)
		checksum = hex.EncodeToString(sum[:])
	default:
		panic("unknown checksum")
	}
	demand(strings.EqualFold(checksum, meta["hash_value"]), "bill digest mismatch")
	return file
}
func (g Gateway) alipay(day string) []byte {
	demand(g.AppID != "", "missing app ID")
	vals := url.Values{"app_id": {g.AppID}, "method": {"alipay.data.dataservice.bill.downloadurl.query"}, "format": {"JSON"}, "charset": {"utf-8"}, "sign_type": {"RSA2"}, "timestamp": {time.Now().In(cst).Format("2006-01-02 15:04:05")}, "version": {"1.0"}, "biz_content": {`{"bill_type":"trade","bill_date":"` + day + `"}`}}
	var fields []string
	for k := range vals {
		fields = append(fields, k+"="+vals.Get(k))
	}
	sort.Strings(fields)
	vals.Set("sign", g.sign(strings.Join(fields, "&")))
	req := must(http.NewRequest("POST", "https://openapi.alipay.com/gateway.do", strings.NewReader(vals.Encode())))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded;charset=utf-8")
	body, _ := g.send(req)
	var response struct {
		Data json.RawMessage `json:"alipay_data_dataservice_bill_downloadurl_query_response"`
		Sign string          `json:"sign"`
	}
	demand(json.Unmarshal(body, &response) == nil, "invalid Alipay envelope")
	g.verify(response.Data, response.Sign)
	var info struct {
		Code string
		URL  string `json:"bill_download_url"`
	}
	demand(json.Unmarshal(response.Data, &info) == nil && info.Code == "10000", "Alipay bill unavailable")
	u := downloadURL(info.URL, "billdownload.alipay.com", "billdownload.alipayobjects.com", "openapi.alipay.com")
	file, _ := g.send(must(http.NewRequest("GET", u.String(), nil)))
	return detail(file)
}
func detail(data []byte) []byte {
	zr := must(zip.NewReader(bytes.NewReader(data), int64(len(data))))
	demand(len(zr.File) <= 32, "too many files")
	var detail []byte
	for _, f := range zr.File {
		if !strings.HasSuffix(strings.ToLower(f.Name), ".csv") {
			continue
		}
		r := must(f.Open())
		b := bounded(r)
		r.Close()
		if !utf8.Valid(b) {
			b = must(simplifiedchinese.GB18030.NewDecoder().Bytes(b))
		}
		if bytes.Contains(b, []byte("支付宝交易号")) && bytes.Contains(b, []byte("商户订单号")) {
			demand(detail == nil, "multiple detail files")
			detail = b
		}
	}
	demand(detail != nil, "no detail CSV")
	return detail
}
