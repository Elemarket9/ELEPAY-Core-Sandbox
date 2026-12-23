"""End-to-end acceptance journey against a running ELEPAY service.

Run the service with the sandbox and dev profiles (simulated rails, dev tokens):
    java -jar target/elepay-core-*.jar --spring.profiles.active=sandbox,dev
    python3 scripts/acceptance.py

Every money movement here uses SIMULATED rails; nothing is a live result.
"""
import base64
import json
import os
import sys
import uuid
from urllib.error import HTTPError
from urllib.request import Request, urlopen

BASE = os.environ.get("ELEPAY_URL", "http://127.0.0.1:8080")
RUN = uuid.uuid4().hex[:8]


def call_raw(method, path, token=None, body=None, key=None):
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if key:
        headers["Idempotency-Key"] = key
    data = None if body is None else json.dumps(body).encode()
    request = Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urlopen(request, timeout=20) as response:
            status, payload = response.status, response.read()
    except HTTPError as error:
        status, payload = error.code, error.read()
    return status, (json.loads(payload) if payload else None)


def call(method, path, token=None, body=None, key=None, expect=200):
    status, parsed = call_raw(method, path, token=token, body=body, key=key)
    if expect is not None and status != expect:
        raise AssertionError(f"{method} {path}: expected {expect}, got {status}: {parsed}")
    return parsed


def token(subject, *roles):
    return call("POST", "/dev/token", body={"subject": subject, "roles": list(roles)})["accessToken"]


def phone():
    return "233" + str(200000000 + uuid.uuid4().int % 700000000)


ops = token(f"ops-{RUN}", "ops")


def ghana_card_check_digit(digits):
    """Compute Luhn check digit matching GhanaCardVerificationService.calculateLuhnCheckDigit."""
    total = 0
    alternate = True
    for ch in reversed(digits):
        n = int(ch)
        if alternate:
            n *= 2
            if n > 9:
                n = (n % 10) + 1
        total += n
        alternate = not alternate
    return (total * 9) % 10


def merchant(owner, name, kind, fee_bps):
    m = call("POST", "/v1/merchants", owner, {"legalName": name, "tradingName": name, "kind": kind,
                                              "contactPhone": "0241234567"})
    # Exercise the same real KYB gate as a merchant in production. These are generated
    # test fixtures used only with the isolated sandbox/dev service, not real identity documents.
    base = f"/v1/merchants/{m['id']}/kyb"
    staff = f"/v1/ops/merchants/{m['id']}"
    review = {"decision": "approve", "feeBps": fee_bps}
    assert call("POST", staff + "/review", ops, review, expect=409)["code"] == "kyb_not_submitted"
    current = call("GET", base, owner)
    digits = f"{uuid.UUID(m['id']).int % 10**9:09d}"
    check_digit = ghana_card_check_digit(digits)
    call("PUT", base + "/profile", owner, {
        "businessType": "LIMITED_COMPANY", "registrationNumber": "CS" + digits,
        "tin": "C0" + digits, "industry": "GENERAL_RETAIL",
        "description": "Isolated acceptance test fixture", "digitalAddress": "GA-183-8164",
        "city": "Accra", "region": "Greater Accra", "expectedMonthlyVolumePesewas": 500_000,
        "averageTicketPesewas": 5_000, "sellsOnline": False
    })
    person = call("POST", base + "/people", owner, {
        "fullName": "Acceptance Testperson", "director": True, "ownershipBps": 10_000,
        "dateOfBirth": "1985-04-12", "nationality": "GH",
        "idNumber": f"GHA-{digits}-{check_digit}", "pep": False
    })["people"][0]["id"]
    pdf = base64.b64encode(b"%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF").decode()
    for doc_type in ("CERTIFICATE_OF_INCORPORATION", "COMPANY_EXTRACT", "PERSON_ID"):
        upload = {"documentType": doc_type, "fileName": doc_type.lower() + ".pdf", "contentBase64": pdf}
        if doc_type == "PERSON_ID":
            upload["personId"] = person
        call("POST", base + "/documents", owner, upload)
    submitted = call("POST", base + "/submission", owner, {
        "termsVersion": current["termsVersion"], "acceptTerms": True,
        "confirmAllOwnersListed": True, "confirmInformationTrue": True
    })
    assert submitted["status"] == "SUBMITTED"
    assert call("POST", staff + "/review", ops, review, expect=409)["code"] == "kyb_documents_not_accepted"
    for doc in submitted["documents"]:
        call("POST", staff + "/kyb/documents/" + doc["id"] + "/review", ops, {"decision": "accept"})
    assert call("POST", staff + "/review", ops, review)["status"] == "active"
    return m


def balances(owner, merchant_id):
    return call("GET", f"/v1/merchants/{merchant_id}/balances", owner)


# ---- recipient name confirmation -----------------------------------------------------------
sender_subject, recipient_phone = f"sender-{RUN}", phone()
call("POST", "/v1/ops/customers", ops, {"subject": sender_subject, "phone": phone(), "displayName": "Kofi Sender"})
call("POST", "/v1/ops/customers", ops, {"subject": f"recipient-{RUN}", "phone": recipient_phone, "displayName": "Ama Mensah"})
sender = token(sender_subject)
local = call("POST", "/v1/wallet/recipients/lookup", sender, {"rail": "wallet", "phone": "0" + recipient_phone[3:]})
intl = call("POST", "/v1/wallet/recipients/lookup", sender, {"rail": "wallet", "phone": "+" + recipient_phone})
assert local["verifiedName"] == intl["verifiedName"] == "Ama M***"
print("Name confirmation: local and +233 formats show the same verified name")

# ---- fund GH₵150 through a top-up and confirm through rail recovery --------------------------
topup = call("POST", "/v1/wallet/topups", sender, {"amount": 15000, "method": "momo", "phone": "0245550005",
                                                   "network": "demo"}, key=str(uuid.uuid4()))
assert topup["status"] == "pending"
call("POST", "/v1/ops/rails/recover", ops)
wallet = call("GET", "/v1/wallet", sender)
available = next(a["balance"] for a in wallet["accounts"] if a["bucket"] == "available")
assert available == 15000, available
print("Funded GH₵150 via simulated MoMo top-up")

# ---- marketplace checkout --------------------------------------------------------------------
owners = {k: token(f"{k}-{RUN}") for k in ("mp", "a", "b", "d")}
mp = merchant(owners["mp"], f"ELEMARKET {RUN}", "marketplace", 0)
a = merchant(owners["a"], f"Seller A {RUN}", "merchant", 150)
b = merchant(owners["b"], f"Seller B {RUN}", "merchant", 100)
d = merchant(owners["d"], f"ELESEND {RUN}", "delivery", 0)
for seller, owner in ((a, owners["a"]), (b, owners["b"]), (d, owners["d"])):
    call("POST", f"/v1/merchants/{mp['id']}/sellers", owners["mp"], {"merchantCode": seller["merchantCode"]})
    call("POST", f"/v1/merchants/{seller['id']}/marketplaces/{mp['id']}/accept", owner)
order = call("POST", f"/v1/merchants/{mp['id']}/checkouts", owners["mp"], {
    "orderReference": f"ELM-{RUN}",
    "allocations": [{"merchantId": a["id"], "kind": "sale", "amount": 8000},
                    {"merchantId": b["id"], "kind": "sale", "amount": 5000},
                    {"merchantId": d["id"], "kind": "delivery", "amount": 2000}]}, key=str(uuid.uuid4()))
reference = order["reference"]
pay_key = str(uuid.uuid4())
first = call("POST", f"/v1/checkouts/{reference}/pay/wallet", sender, key=pay_key)
assert call("POST", f"/v1/checkouts/{reference}/pay/wallet", sender, key=pay_key) == first
call("POST", f"/v1/checkouts/{reference}/pay/wallet", sender, key=str(uuid.uuid4()), expect=409)
print("Paid GH₵150 once across seller A, seller B and delivery; duplicate and repeat payments refused")

call("GET", f"/v1/merchants/{a['id']}/balances", owners["b"], expect=404)
call("POST", f"/v1/merchants/{b['id']}/checkouts/{reference}/allocations/1/refunds", owners["b"],
     {"amount": 5000, "reason": "Seller cancelled"}, key=str(uuid.uuid4()))
call("POST", f"/v1/merchants/{mp['id']}/checkouts/{reference}/deliveries", owners["mp"], {})
call("POST", "/v1/ops/settlements/run", ops, {"ignoreDelay": True, "merchantId": a["id"]})
call("POST", "/v1/ops/settlements/run", ops, {"ignoreDelay": True, "merchantId": d["id"]})
assert balances(owners["a"], a["id"])["available"] == 7880
assert balances(owners["d"], d["id"])["available"] == 2000
assert balances(owners["b"], b["id"])["available"] == 0
wallet = call("GET", "/v1/wallet", sender)
assert next(x["balance"] for x in wallet["accounts"] if x["bucket"] == "available") == 5000
print("Refunded seller B's GH₵50, settled A (GH₵78.80 after agreed fee) and delivery (GH₵20)")

# ---- withdraw settled proceeds ---------------------------------------------------------------
# New settlement destinations enter a 24-hour cooling-off lock by default
# (elepay.security.destination-cooling-off-hours, mandatory >= 24 in production).
# Run the isolated sandbox/dev server with ELEPAY_DESTINATION_COOLING_OFF_HOURS=0 to
# exercise completed payout recovery end-to-end; otherwise verify the cooling-off guard fires.
cooling_off_active = False
for m, owner, amount in ((a, owners["a"], 7880), (d, owners["d"], 2000)):
    dest = call("POST", f"/v1/merchants/{m['id']}/settlement-destinations", owner,
                {"type": "momo", "network": "demo", "accountNumber": "0245550005", "accountName": m["tradingName"]})
    status, payload = call_raw("POST", f"/v1/merchants/{m['id']}/withdrawals", owner,
                               {"amount": amount, "destinationId": dest["id"]}, key=str(uuid.uuid4()))
    if status == 403 and isinstance(payload, dict) and payload.get("code") == "destination_cooling_off_active":
        cooling_off_active = True
    elif status != 200:
        raise AssertionError(
            f"POST /v1/merchants/{m['id']}/withdrawals: expected 200 or 403 destination_cooling_off_active, "
            f"got {status}: {payload}"
        )

if cooling_off_active:
    print("Withdrawal blocked by 24h destination cooling-off lock (expected with default "
          "ELEPAY_DESTINATION_COOLING_OFF_HOURS=24; set =0 in isolated sandbox to test full payout)")
else:
    call("POST", "/v1/ops/rails/recover", ops)
    assert balances(owners["a"], a["id"]) == {"merchantId": a["id"], "currency": "GHS", "pending": 0, "available": 0, "reserved": 0}
    assert balances(owners["d"], d["id"])["available"] == 0
    print("Withdrew all merchant and delivery proceeds")

integrity = call("GET", "/v1/ops/ledger/integrity", ops)
assert integrity["accountsWithDrift"] == 0 and integrity["unbalancedTransactions"] == 0, integrity
assert all(v == 0 for v in integrity["netByCurrency"].values()), integrity
print("Ledger reconciles to zero in every currency")
print("Acceptance journey passed (simulated rails)")
sys.exit(0)
