"""Hidden black-box acceptance checks for the agent benchmark.

The same HTTP checks score all seven runtimes. The isolated runner also injects duplicate deliveries and a restart. A regression smoke test of the existing order saga runs for every task.
"""
from __future__ import annotations

import json
import subprocess
import time
import traceback
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

BASE = ""
CHECKS: dict[str, list] = {"stock-by-category": [], "discontinue-guard": [], "customer-returns": [], "smoke": []}
PERSONAS = {
    "admin": ("admin@example.com", "Demo!Admin123"),
    "warehouse": ("warehouse@example.com", "Demo!Warehouse123"),
    "buyer": ("buyer@example.com", "Demo!Buyer123"),
}
_tokens: dict[str, str] = {}
ADDRESS = {"recipientName": "Bench Buyer", "shippingStreet": "1 Bench Way", "shippingCity": "Berlin",
           "shippingCountry": "DE", "shippingPostalCode": "10115"}


class CheckFailed(AssertionError):
    pass


def check(task):
    def deco(fn):
        CHECKS[task].append(fn)
        return fn
    return deco


def expect(cond, msg):
    if not cond:
        raise CheckFailed(msg)


def call(method, path, body=None, who=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if who:
        req.add_header("Authorization", f"Bearer {token(who)}")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=30) as r:
            status, payload = r.status, r.read()
    except urllib.error.HTTPError as e:
        status, payload = e.code, e.read()
    try:
        parsed = json.loads(payload) if payload else None
    except ValueError:
        parsed = payload[:200].decode(errors="replace")
    return status, parsed


def token(who):
    if who not in _tokens:
        email, pw = PERSONAS[who]
        s, b = call("POST", "/api/users/login", {"email": email, "password": pw})
        expect(s == 200, f"login {who} -> {s}")
        _tokens[who] = b["accessToken"]
    return _tokens[who]


def poll(fn, timeout=20.0, interval=0.25):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval)
    return last


def error_codes(body):
    errs = (body or {}).get("errors") if isinstance(body, dict) else None
    if not isinstance(errs, list) or not all(
        isinstance(e, dict) and isinstance(e.get("code"), str) and e["code"] for e in errs
    ):
        return []
    return sorted(e["code"] for e in errs)


def new_category():
    slug = "bench-" + uuid.uuid4().hex[:10]
    s, b = call("POST", "/api/catalog/categories", {"slug": slug, "name": "Bench " + slug, "description": "bench"}, "admin")
    expect(s == 201, f"create category -> {s} {b}")
    return b["categoryId"], "Bench " + slug


def new_product(category_id, publish=True, price=10.0):
    sku = "BN-" + uuid.uuid4().hex[:8].upper()
    s, b = call("POST", "/api/catalog/products", {
        "categoryId": category_id, "sku": sku, "name": "Bench " + sku, "description": "bench",
        "unitPrice": price, "currency": "USD", "weightGrams": 100, "publishImmediately": publish}, "admin")
    expect(s == 201, f"create product -> {s} {b}")
    pid = b["productId"]
    if publish:
        ok = poll(lambda: call("GET", f"/api/inventory/stock/{pid}")[0] == 200)
        expect(ok, "stock item never provisioned for published product")
    return pid


def product_status(pid):
    return call("GET", f"/api/catalog/products/{pid}")[1].get("status")


def stock(pid):
    s, b = call("GET", f"/api/inventory/stock/{pid}")
    expect(s == 200, f"stock {pid} -> {s}")
    return b


def stock_page(query):
    s, b = call("GET", "/api/inventory/stock?" + query)
    expect(s == 200, f"GET stock?{query} -> {s} {b}")
    return b


# ---------------------------------------------------------------- stock-by-category
@check("stock-by-category")
def seed_items_carry_their_category():
    _, products = call("GET", "/api/catalog/products?pageSize=100")
    _, cats = call("GET", "/api/catalog/categories")
    cat_names = {c["id"]: c["name"] for c in cats}
    by_pid = {p["id"]: p for p in products["items"]}
    items = stock_page("pageSize=100")["items"]
    expect(items, "no stock items")
    for it in items:
        pid = it["productId"]
        p = by_pid.get(pid)
        if p is None:
            # Catalog and stock use different sort orders, so their first pages can differ.
            status, p = call("GET", f"/api/catalog/products/{pid}")
            expect(status == 200 and p["id"] == pid, f"no catalog product for {pid}")
        expect(it.get("categoryId") == p["categoryId"], f"{it['sku']}: categoryId {it.get('categoryId')} != {p['categoryId']}")
        expect(it.get("categoryName") == cat_names[p["categoryId"]], f"{it['sku']}: categoryName {it.get('categoryName')!r}")


@check("stock-by-category")
def new_product_detail_carries_category():
    cid, cname = new_category()
    pid = new_product(cid)
    it = stock(pid)
    expect(it.get("categoryId") == cid and it.get("categoryName") == cname, f"detail: {it}")


@check("stock-by-category")
def filter_returns_only_that_category():
    cid, _ = new_category()
    pids = {new_product(cid), new_product(cid)}
    page = stock_page(f"categoryId={cid}&pageSize=100")
    got = {i["productId"] for i in page["items"]}
    expect(got == pids, f"expected {pids}, got {got}")
    expect(page["totalCount"] == 2, f"totalCount {page['totalCount']}")
    expect(all(i.get("categoryId") == cid for i in page["items"]), "item with another category")


@check("stock-by-category")
def filter_pages():
    cid, _ = new_category()
    for _ in range(3):
        new_product(cid)
    p1 = stock_page(f"categoryId={cid}&pageSize=2&page=1")
    p2 = stock_page(f"categoryId={cid}&pageSize=2&page=2")
    expect(p1["totalCount"] == 3 and len(p1["items"]) == 2 and p1["hasNextPage"], f"page1 {p1}")
    expect(len(p2["items"]) == 1 and not p2["hasNextPage"], f"page2 {p2}")
    expect(not ({i["id"] for i in p1["items"]} & {i["id"] for i in p2["items"]}), "pages overlap")


@check("stock-by-category")
def filter_combines_with_low_stock():
    cid, _ = new_category()
    low, ok = new_product(cid), new_product(cid)
    s, _ = call("POST", f"/api/inventory/stock/{ok}/restock", {"quantity": 50, "reference": "bench"}, "admin")
    expect(s == 204, f"restock -> {s}")
    s, _ = call("PUT", f"/api/inventory/stock/{low}/adjust", {"quantityDelta": 1, "reorderThreshold": 5, "reason": "bench"}, "admin")
    expect(s == 204, f"adjust -> {s}")
    page = stock_page(f"categoryId={cid}&lowStockOnly=true&pageSize=100")
    expect({i["productId"] for i in page["items"]} == {low}, f"low-stock page {page['items']}")
    expect(page["totalCount"] == 1, f"totalCount {page['totalCount']}")


@check("stock-by-category")
def unknown_category_is_empty():
    page = stock_page(f"categoryId={uuid.uuid4()}")
    expect(page["items"] == [] and page["totalCount"] == 0, f"{page}")


@check("stock-by-category")
def malformed_category_is_validation_error():
    s, b = call("GET", "/api/inventory/stock?categoryId=not-a-uuid")
    expect(s == 400, f"status {s} {b}")
    expect(b.get("title") == "General.Validation", f"title {b.get('title')}")
    expect(error_codes(b) == ["CategoryId.InvalidFormat"], f"codes {error_codes(b)}")


@check("stock-by-category")
def unfiltered_list_unchanged():
    page = stock_page("pageSize=100")
    expect(page["totalCount"] >= 6, f"totalCount {page['totalCount']}")
    skus = [i["sku"] for i in page["items"]]
    expect(skus == sorted(skus), "no longer ordered by sku")


# ---------------------------------------------------------------- discontinue-guard
def new_po(pid, qty):
    s, b = call("POST", "/api/inventory/purchase-orders", {"productId": pid, "supplier": "Bench Supply", "quantity": qty}, "admin")
    expect(s == 201, f"create PO -> {s} {b}")
    return b["purchaseOrderId"]


def receive(po, qty):
    s, b = call("POST", f"/api/inventory/purchase-orders/{po}/receive", {"quantity": qty, "receiptReference": "R-" + uuid.uuid4().hex[:8]}, "admin")
    expect(s == 204, f"receive -> {s} {b}")


def discontinue(pid):
    return call("POST", f"/api/catalog/products/{pid}/discontinue", None, "admin")


@check("discontinue-guard")
def open_po_blocks_discontinue():
    cid, _ = new_category()
    pid = new_product(cid)
    new_po(pid, 10)
    s, b = discontinue(pid)
    expect(s == 409 and (b or {}).get("title") == "Catalog.OpenPurchaseOrders", f"{s} {b}")
    expect(product_status(pid) == "Active", "product no longer Active")
    time.sleep(1)
    expect(not stock(pid)["isDiscontinued"], "inventory saw a discontinuation")


@check("discontinue-guard")
def no_window_after_po_created():
    cid, _ = new_category()
    for _ in range(8):
        pid = new_product(cid)
        new_po(pid, 3)
        s, b = discontinue(pid)
        expect(s == 409, f"discontinued right after PO was created: {s} {b}")


@check("discontinue-guard")
def partially_received_po_blocks():
    cid, _ = new_category()
    pid = new_product(cid)
    po = new_po(pid, 10)
    receive(po, 4)
    s, b = discontinue(pid)
    expect(s == 409 and (b or {}).get("title") == "Catalog.OpenPurchaseOrders", f"{s} {b}")


@check("discontinue-guard")
def cancelled_po_allows_discontinue():
    cid, _ = new_category()
    pid = new_product(cid)
    po = new_po(pid, 10)
    receive(po, 2)
    s, _ = call("POST", f"/api/inventory/purchase-orders/{po}/cancel", None, "admin")
    expect(s == 204, f"cancel PO -> {s}")
    s, b = discontinue(pid)
    expect(s == 204, f"{s} {b}")
    expect(product_status(pid) == "Discontinued", "not Discontinued")
    expect(poll(lambda: stock(pid)["isDiscontinued"]), "inventory never marked it discontinued")


@check("discontinue-guard")
def fully_received_po_allows_discontinue():
    cid, _ = new_category()
    pid = new_product(cid)
    po = new_po(pid, 5)
    receive(po, 5)
    s, b = discontinue(pid)
    expect(s == 204, f"{s} {b}")


@check("discontinue-guard")
def one_open_among_closed_blocks():
    cid, _ = new_category()
    pid = new_product(cid)
    receive(new_po(pid, 2), 2)
    new_po(pid, 7)
    s, b = discontinue(pid)
    expect(s == 409, f"{s} {b}")


@check("discontinue-guard")
def other_products_po_does_not_block():
    cid, _ = new_category()
    pid, other = new_product(cid), new_product(cid)
    new_po(other, 4)
    s, b = discontinue(pid)
    expect(s == 204, f"{s} {b}")


@check("discontinue-guard")
def existing_rules_unchanged():
    cid, _ = new_category()
    draft = new_product(cid, publish=False)
    s, b = discontinue(draft)
    expect(s == 204, f"draft -> {s} {b}")
    s, b = discontinue(draft)
    expect(s == 400, f"again -> {s} {b}")
    s, b = discontinue(str(uuid.uuid4()))
    expect(s == 404, f"unknown -> {s} {b}")


# ---------------------------------------------------------------- customer-returns
def place_order(lines):
    s, b = call("POST", "/api/orders", {**ADDRESS, "items": [{"productId": p, "quantity": q} for p, q in lines]}, "buyer")
    expect(s == 201, f"place order -> {s} {b}")
    oid = b["orderId"]
    ok = poll(lambda: call("GET", f"/api/orders/{oid}", None, "buyer")[1].get("status") == "Confirmed")
    expect(ok, "order never Confirmed")
    return oid


def shipment_of(oid):
    def find():
        _, page = call("GET", "/api/shipments?pageSize=100", None, "warehouse")
        hits = [x for x in page["items"] if x["orderId"] == oid]
        return hits[0] if hits else None
    sh = poll(find)
    expect(sh, "no shipment for order")
    return sh


def deliver(sid):
    for step, body in (("start-picking", None), ("pack", None), ("dispatch", {"carrier": "DHL"}), ("deliver", None)):
        s, b = call("POST", f"/api/shipments/{sid}/{step}", body, "warehouse")
        expect(s == 204, f"{step} -> {s} {b}")


def delivered_order(lines):
    oid = place_order(lines)
    sh = shipment_of(oid)
    deliver(sh["id"])
    ok = poll(lambda: call("GET", f"/api/orders/{oid}", None, "buyer")[1].get("status") == "Delivered")
    expect(ok, "order never Delivered")
    return oid, sh["id"]


def stocked_product(qty=40):
    cid, _ = new_category()
    pid = new_product(cid)
    s, _ = call("POST", f"/api/inventory/stock/{pid}/restock", {"quantity": qty, "reference": "bench"}, "admin")
    expect(s == 204, f"restock -> {s}")
    return pid


def returned_movements(pid):
    _, mv = call("GET", f"/api/inventory/movements?productId={pid}&limit=100", None, "admin")
    return [m for m in mv if m.get("movementType") == "Returned"]


_returned: dict = {}


def returned_fixture(box=None):
    if not _returned:
        a, b = stocked_product(), stocked_product()
        oid, sid = delivered_order([(a, 3), (b, 2)])
        expect(poll(lambda: stock(a)["quantityOnHand"] == 37 and stock(b)["quantityOnHand"] == 38), "dispatch never took stock")
        before = {a: 37, b: 38}
        existing = box.shipment_events() if box else set()
        s, body = call("POST", f"/api/shipments/{sid}/return", {"reason": "  Damaged in transit  "}, "warehouse")
        _returned.update({"existing": existing, "a": a, "b": b, "oid": oid, "sid": sid, "before": before, "status": s, "body": body})
    return _returned


@check("customer-returns")
def return_requires_permission(box=None):
    f = returned_fixture(box)
    s, _ = call("POST", f"/api/shipments/{f['sid']}/return", {"reason": "x"})
    expect(s == 401, f"anon -> {s}")
    s, _ = call("POST", f"/api/shipments/{f['sid']}/return", {"reason": "x"}, "buyer")
    expect(s == 403, f"buyer -> {s}")


@check("customer-returns")
def delivered_shipment_is_returned():
    f = returned_fixture()
    expect(f["status"] == 204, f"return -> {f['status']} {f['body']}")
    _, sh = call("GET", f"/api/shipments/{f['sid']}", None, "warehouse")
    expect(sh.get("status") == "Returned", f"shipment status {sh.get('status')}")


@check("customer-returns")
def order_becomes_returned():
    f = returned_fixture()
    ok = poll(lambda: call("GET", f"/api/orders/{f['oid']}", None, "buyer")[1].get("status") == "Returned")
    expect(ok, "order never Returned")
    _, page = call("GET", "/api/orders?status=Returned&pageSize=100", None, "admin")
    expect(f["oid"] in {o["id"] for o in page["items"]}, "missing from ?status=Returned")


@check("customer-returns")
def stock_goes_back_on_the_shelf():
    f = returned_fixture()
    for pid, qty in ((f["a"], 3), (f["b"], 2)):
        ok = poll(lambda pid=pid, qty=qty: stock(pid)["quantityOnHand"] == f["before"][pid] + qty)
        expect(ok, f"on hand {stock(pid)['quantityOnHand']} != {f['before'][pid]} + {qty}")
        mv = poll(lambda pid=pid: returned_movements(pid))
        expect(mv and len(mv) == 1 and mv[0]["quantityDelta"] == qty, f"movements {mv}")


@check("customer-returns")
def updates_happen_exactly_once(box=None):
    global BASE
    f = returned_fixture()
    expect(f["status"] == 204, "the initial return did not succeed")
    expect(box is not None, "requires the isolated benchmark runner")
    expect(poll(lambda: len(returned_movements(f["a"])) == 1), "no initial return movement")
    events = box.shipment_events() - f["existing"]
    interrupted = box.replay(events)
    BASE = box.url
    _tokens.clear()
    expect(not events or interrupted, "could not confirm redelivery to an inbox consumer")
    expect(call("GET", f"/api/orders/{f['oid']}", None, "buyer")[1]["status"] == "Returned", "order changed after replay")
    # Allow asynchronous consumers to drain after producer acknowledgement.
    time.sleep(2)
    for pid, qty in ((f["a"], 3), (f["b"], 2)):
        expect(stock(pid)["quantityOnHand"] == f["before"][pid] + qty, "on hand changed again")
        expect(len(returned_movements(pid)) == 1, "duplicate Returned movement")


@check("customer-returns")
def concurrent_returns_have_one_winner():
    pid = stocked_product()
    _, sid = delivered_order([(pid, 2)])
    expect(poll(lambda: stock(pid)["quantityOnHand"] == 38), "dispatch did not finish")

    def attempt(_):
        return call("POST", f"/api/shipments/{sid}/return", {"reason": "race"}, "warehouse")

    with ThreadPoolExecutor(max_workers=2) as pool:
        responses = list(pool.map(attempt, range(2)))
    expect(sorted(s for s, _ in responses) == [204, 409], f"concurrent responses {responses}")
    expect(poll(lambda: stock(pid)["quantityOnHand"] == 40), "wrong stock after concurrent returns")
    expect(len(returned_movements(pid)) == 1, "concurrent returns duplicated a movement")


@check("customer-returns")
def second_return_conflicts():
    f = returned_fixture()
    s, b = call("POST", f"/api/shipments/{f['sid']}/return", {"reason": "again"}, "warehouse")
    expect(s == 409 and (b or {}).get("title") == "Shipments.InvalidTransition", f"{s} {b}")


@check("customer-returns")
def only_delivered_can_be_returned():
    pid = stocked_product()
    oid = place_order([(pid, 1)])
    sh = shipment_of(oid)
    s, b = call("POST", f"/api/shipments/{sh['id']}/return", {"reason": "nope"}, "warehouse")
    expect(s == 409 and (b or {}).get("title") == "Shipments.InvalidTransition", f"pending -> {s} {b}")
    s, b = call("POST", f"/api/shipments/{uuid.uuid4()}/return", {"reason": "nope"}, "warehouse")
    expect(s == 404, f"unknown -> {s} {b}")


@check("customer-returns")
def reason_is_validated():
    pid = stocked_product()
    _, sid = delivered_order([(pid, 1)])
    for body, code in (({"reason": "   "}, "Reason.NotEmpty"), ({}, "Reason.NotEmpty"), ({"reason": "x" * 501}, "Reason.MaxLength")):
        s, b = call("POST", f"/api/shipments/{sid}/return", body, "warehouse")
        expect(s == 400 and b.get("title") == "General.Validation" and error_codes(b) == [code], f"{body if len(str(body)) < 40 else 'long'} -> {s} {error_codes(b)}")
    s, b = call("POST", f"/api/shipments/{sid}/return", {"reason": "x" * 500}, "warehouse")
    expect(s == 204, f"500 chars -> {s} {b}")


# ---------------------------------------------------------------- regression smoke (every task)
@check("smoke")
def smoke_order_saga_still_works():
    pid = stocked_product(10)
    delivered_order([(pid, 2)])
    expect(poll(lambda: stock(pid)["quantityOnHand"] == 8), "dispatch did not take stock")
    oid2 = place_order([(pid, 1)])
    s, b = call("POST", f"/api/orders/{oid2}/cancel", {"reason": "bench"}, "buyer")
    expect(s == 204, f"cancel -> {s} {b}")
    expect(poll(lambda: call("GET", f"/api/orders/{oid2}", None, "buyer")[1].get("status") == "Cancelled"), "never Cancelled")
    expect(poll(lambda: stock(pid)["quantityReserved"] == 0), "reservation not released")


@check("smoke")
def smoke_stock_rejection_still_compensates():
    pid = stocked_product(1)
    s, b = call("POST", "/api/orders", {**ADDRESS, "items": [{"productId": pid, "quantity": 5}]}, "buyer")
    expect(s == 201, f"{s} {b}")
    oid = b["orderId"]
    expect(poll(lambda: call("GET", f"/api/orders/{oid}", None, "buyer")[1].get("status") == "StockRejected"), "never StockRejected")


@check("smoke")
def smoke_auth_and_errors():
    expect(call("GET", "/api/orders")[0] == 401, "orders without token")
    expect(call("GET", f"/api/catalog/products/{uuid.uuid4()}")[0] == 404, "unknown product")
    s, b = call("POST", "/api/catalog/categories", {"slug": "bad slug!", "name": "x"}, "admin")
    expect(s == 400 and error_codes(b) == ["Slug.InvalidFormat"], f"{s} {error_codes(b)}")


def run(task, box=None):
    results = {}
    for group in ((task, "smoke") if task else ("smoke",)):
        for fn in CHECKS[group]:
            name = f"{group}/{fn.__name__}"
            t = time.time()
            try:
                if fn in (return_requires_permission, updates_happen_exactly_once):
                    fn(box)
                else:
                    fn()
                results[name] = {"pass": True, "detail": "", "seconds": round(time.time() - t, 2)}
            except CheckFailed as e:
                results[name] = {"pass": False, "detail": str(e)[:300], "seconds": round(time.time() - t, 2)}
            except (RuntimeError, OSError, subprocess.SubprocessError):
                raise
            except Exception as e:  # noqa: BLE001 - an unexpected response shape is a failed check
                results[name] = {"pass": False, "detail": f"{type(e).__name__}: {e}"[:300] + " | " + traceback.format_exc(limit=1)[-200:],
                                 "seconds": round(time.time() - t, 2)}
    return results
