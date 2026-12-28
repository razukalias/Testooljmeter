// TsMockServer - a small local REST server for trying the TsRunner JMeter plan.
// No setup needed: run TsMockServer.exe (default port 8099) or  TsMockServer.exe 9000
// HTTPS with a self-signed certificate (to try the "PKIX path building failed" case):  TsMockServer.exe 8443 tls
//
//	GET    /api/health
//	GET    /api/items?q=text&limit=5      list, optional filter and limit
//	GET    /api/items/{id}                one item (404 if missing); HEAD works too
//	POST   /api/items                     create {"name":"..","price":1}  -> 201 + Location
//	PUT    /api/items/{id}                replace {"name":"..","price":1}
//	PATCH  /api/items/{id}                change only the fields you send
//	DELETE /api/items/{id}                -> 204, then 404
//	OPTIONS /api/items[/{id}]             -> 204 + Allow header
//	POST   /api/login                     {"user":"demo","pass":"demo"} -> {"token":".."}
//	GET    /api/secure                    needs "Authorization: Bearer <token>", else 401
//	ANY    /api/echo[/...]                returns method, path, query, headers, body, form fields
//	ANY    /api/status/{code}             answers with that status code
//	ANY    /api/delay/{ms}                waits (max 10000) and answers 200
//	POST   /graphql                       country(code: "SE") { name }
//	POST   /api/reset                     puts the items back to the three seed items
package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

type item map[string]any

var (
	mu     sync.Mutex
	items  map[int]item
	nextID int
)

const demoToken = "tstest-token-7f3a9c"

func reset() {
	items = map[int]item{
		1: {"id": 1, "name": "apple", "price": 10},
		2: {"id": 2, "name": "pear", "price": 12},
		3: {"id": 3, "name": "plum", "price": 8},
	}
	nextID = 4
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func notFound(w http.ResponseWriter, what string) {
	writeJSON(w, http.StatusNotFound, map[string]any{"error": "not found", "what": what})
}

func readBody(r *http.Request) ([]byte, map[string]any) {
	b, _ := io.ReadAll(r.Body)
	var m map[string]any
	if len(b) > 0 {
		_ = json.Unmarshal(b, &m)
	}
	return b, m
}

func idOf(r *http.Request) (int, bool) {
	id, err := strconv.Atoi(r.PathValue("id"))
	return id, err == nil
}

func listItems(w http.ResponseWriter, r *http.Request) {
	q := strings.ToLower(r.URL.Query().Get("q"))
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	mu.Lock()
	ids := make([]int, 0, len(items))
	for id := range items {
		ids = append(ids, id)
	}
	sort.Ints(ids)
	out := []item{}
	for _, id := range ids {
		it := items[id]
		if q != "" && !strings.Contains(strings.ToLower(fmt.Sprint(it["name"])), q) {
			continue
		}
		out = append(out, it)
		if limit > 0 && len(out) >= limit {
			break
		}
	}
	mu.Unlock()
	writeJSON(w, 200, map[string]any{"count": len(out), "items": out})
}

func getItem(w http.ResponseWriter, r *http.Request) {
	id, ok := idOf(r)
	mu.Lock()
	it, found := items[id]
	mu.Unlock()
	if !ok || !found {
		notFound(w, "item "+r.PathValue("id"))
		return
	}
	w.Header().Set("X-Item-Name", fmt.Sprint(it["name"]))
	writeJSON(w, 200, it)
}

func createItem(w http.ResponseWriter, r *http.Request) {
	_, m := readBody(r)
	name, _ := m["name"].(string)
	if name == "" {
		writeJSON(w, 400, map[string]any{"error": "name is required"})
		return
	}
	mu.Lock()
	id := nextID
	nextID++
	it := item{"id": id, "name": name, "price": m["price"]}
	items[id] = it
	mu.Unlock()
	w.Header().Set("Location", fmt.Sprintf("/api/items/%d", id))
	writeJSON(w, 201, it)
}

func replaceItem(w http.ResponseWriter, r *http.Request) {
	id, ok := idOf(r)
	_, m := readBody(r)
	name, _ := m["name"].(string)
	mu.Lock()
	defer mu.Unlock()
	if _, found := items[id]; !ok || !found {
		notFound(w, "item "+r.PathValue("id"))
		return
	}
	if name == "" {
		writeJSON(w, 400, map[string]any{"error": "name is required"})
		return
	}
	it := item{"id": id, "name": name, "price": m["price"]}
	items[id] = it
	writeJSON(w, 200, it)
}

func patchItem(w http.ResponseWriter, r *http.Request) {
	id, ok := idOf(r)
	_, m := readBody(r)
	mu.Lock()
	defer mu.Unlock()
	it, found := items[id]
	if !ok || !found {
		notFound(w, "item "+r.PathValue("id"))
		return
	}
	for k, v := range m {
		if k != "id" {
			it[k] = v
		}
	}
	writeJSON(w, 200, it)
}

func deleteItem(w http.ResponseWriter, r *http.Request) {
	id, ok := idOf(r)
	mu.Lock()
	_, found := items[id]
	delete(items, id)
	mu.Unlock()
	if !ok || !found {
		notFound(w, "item "+r.PathValue("id"))
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func optionsItems(w http.ResponseWriter, r *http.Request) {
	if r.PathValue("id") != "" {
		w.Header().Set("Allow", "GET, HEAD, PUT, PATCH, DELETE, OPTIONS")
	} else {
		w.Header().Set("Allow", "GET, HEAD, POST, OPTIONS")
	}
	w.WriteHeader(http.StatusNoContent)
}

func login(w http.ResponseWriter, r *http.Request) {
	_, m := readBody(r)
	if m["user"] == "demo" && m["pass"] == "demo" {
		writeJSON(w, 200, map[string]any{"token": demoToken, "user": "demo"})
		return
	}
	writeJSON(w, 401, map[string]any{"error": "wrong user or password"})
}

func secure(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Authorization") == "Bearer "+demoToken {
		writeJSON(w, 200, map[string]any{"user": "demo", "secret": "42"})
		return
	}
	w.Header().Set("WWW-Authenticate", "Bearer")
	writeJSON(w, 401, map[string]any{"error": "missing or wrong token"})
}

func echo(w http.ResponseWriter, r *http.Request) {
	raw, _ := io.ReadAll(r.Body)
	var body any = string(raw)
	var parsed any
	if len(raw) > 0 && json.Unmarshal(raw, &parsed) == nil {
		body = parsed
	} else if len(raw) == 0 {
		body = nil
	}
	headers := map[string]string{}
	for k, v := range r.Header {
		headers[strings.ToLower(k)] = strings.Join(v, ", ")
	}
	form := map[string]string{}
	if strings.HasPrefix(r.Header.Get("Content-Type"), "application/x-www-form-urlencoded") {
		if q, err := parseForm(string(raw)); err == nil {
			form = q
		}
	}
	query := map[string]string{}
	for k, v := range r.URL.Query() {
		query[k] = strings.Join(v, ",")
	}
	writeJSON(w, 200, map[string]any{
		"method": r.Method, "path": r.URL.Path, "query": query,
		"headers": headers, "body": body, "form": form,
	})
}

func parseForm(s string) (map[string]string, error) {
	vals, err := url.ParseQuery(s)
	out := map[string]string{}
	for k, v := range vals {
		out[k] = strings.Join(v, ",")
	}
	return out, err
}

func status(w http.ResponseWriter, r *http.Request) {
	code, err := strconv.Atoi(r.PathValue("code"))
	if err != nil || code < 200 || code > 599 || code == 204 || code == 304 {
		writeJSON(w, 400, map[string]any{"error": "use a status code from 200 to 599 (not 204 or 304)"})
		return
	}
	writeJSON(w, code, map[string]any{"status": code})
}

func delay(w http.ResponseWriter, r *http.Request) {
	ms, _ := strconv.Atoi(r.PathValue("ms"))
	if ms < 0 {
		ms = 0
	}
	if ms > 10000 {
		ms = 10000
	}
	time.Sleep(time.Duration(ms) * time.Millisecond)
	writeJSON(w, 200, map[string]any{"waitedMs": ms})
}

var countries = map[string]string{"SE": "Sweden", "NO": "Norway", "DK": "Denmark", "FI": "Finland"}
var codeRe = regexp.MustCompile(`code:\s*"(\w+)"`)

func graphql(w http.ResponseWriter, r *http.Request) {
	_, m := readBody(r)
	query, _ := m["query"].(string)
	name := "?"
	if g := codeRe.FindStringSubmatch(query); g != nil {
		if n, ok := countries[g[1]]; ok {
			name = n
		}
	}
	writeJSON(w, 200, map[string]any{"data": map[string]any{"country": map[string]any{"name": name}}, "variables": m["variables"]})
}

type recorder struct {
	http.ResponseWriter
	code int
}

func (r *recorder) WriteHeader(c int) { r.code = c; r.ResponseWriter.WriteHeader(c) }

func main() {
	port := "8099"
	if len(os.Args) > 1 {
		port = os.Args[1]
	}
	reset()
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{"state": "ok", "time": time.Now().Format(time.RFC3339)})
	})
	mux.HandleFunc("GET /api/items", listItems)
	mux.HandleFunc("POST /api/items", createItem)
	mux.HandleFunc("OPTIONS /api/items", optionsItems)
	mux.HandleFunc("GET /api/items/{id}", getItem)
	mux.HandleFunc("PUT /api/items/{id}", replaceItem)
	mux.HandleFunc("PATCH /api/items/{id}", patchItem)
	mux.HandleFunc("DELETE /api/items/{id}", deleteItem)
	mux.HandleFunc("OPTIONS /api/items/{id}", optionsItems)
	mux.HandleFunc("POST /api/login", login)
	mux.HandleFunc("GET /api/secure", secure)
	mux.HandleFunc("/api/echo", echo)
	mux.HandleFunc("/api/echo/{rest...}", echo)
	mux.HandleFunc("/api/status/{code}", status)
	mux.HandleFunc("/api/delay/{ms}", delay)
	mux.HandleFunc("POST /graphql", graphql)
	mux.HandleFunc("POST /api/reset", func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		reset()
		mu.Unlock()
		writeJSON(w, 200, map[string]any{"reset": true})
	})

	logged := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rec := &recorder{ResponseWriter: w, code: 200}
		t0 := time.Now()
		mux.ServeHTTP(rec, r)
		log.Printf("%-7s %-40s %d  %dms", r.Method, r.URL.RequestURI(), rec.code, time.Since(t0).Milliseconds())
	})

	addr := "127.0.0.1:" + port
	if len(os.Args) > 2 && strings.EqualFold(os.Args[2], "tls") {
		cert := selfSigned()
		srv := &http.Server{Addr: addr, Handler: logged, TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}}}
		fmt.Println("TsMockServer listening on https://" + addr + "  (self-signed certificate: clients must not verify it)")
		fmt.Println("Try https://" + addr + "/api/health   (Ctrl+C or close this window to stop)")
		log.Fatal(srv.ListenAndServeTLS("", ""))
	}
	fmt.Println("TsMockServer listening on http://" + addr)
	fmt.Println("Try http://" + addr + "/api/health   (Ctrl+C or close this window to stop)")
	log.Fatal(http.ListenAndServe(addr, logged))
}

// a throw-away certificate for 127.0.0.1 and localhost, made at start-up
func selfSigned() tls.Certificate {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		log.Fatal(err)
	}
	tpl := x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()), Subject: pkix.Name{CommonName: "TsMockServer"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(365 * 24 * time.Hour),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames: []string{"localhost"}, IPAddresses: nil,
	}
	tpl.IPAddresses = append(tpl.IPAddresses, net.ParseIP("127.0.0.1"))
	der, err := x509.CreateCertificate(rand.Reader, &tpl, &tpl, &key.PublicKey, key)
	if err != nil {
		log.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
}
