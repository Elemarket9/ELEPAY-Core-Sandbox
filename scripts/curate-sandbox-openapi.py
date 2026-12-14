#!/usr/bin/env python3
"""Emit the public sandbox contract from an authorized full Springdoc export."""
import json
import sys
from pathlib import Path

# Explicit methods, not prefixes. New backend operations never publish by default.
OPERATIONS = """
POST /v1/auth/sandbox/access
POST /v1/auth/sandbox/fund-wallet
POST /v1/auth/sandbox/wallet-recipient
POST /v1/auth/sandbox/waiter
GET /v1/public/fees/quote
POST /v1/public/merchant-codes/{code}/checkouts
GET /v1/public/checkouts/{reference}
POST /v1/public/checkouts/{reference}/pay
GET /v1/public/checkouts/{reference}/status
POST /v1/checkouts/{reference}/pay/wallet
GET /v1/merchants/{merchantId}/checkouts
POST /v1/merchants/{merchantId}/checkouts
GET /v1/merchants/{merchantId}/checkouts/{reference}
POST /v1/merchants/{merchantId}/checkouts/{reference}/allocations/{line}/refunds
POST /v1/merchants/{merchantId}/checkouts/{reference}/deliveries
GET /v1/merchants/{merchantId}/transactions
GET /v1/merchants/{merchantId}/settlements
GET /v1/merchants/{id}/balances
GET /v1/merchants/{id}/events
GET /v1/wallet
GET /v1/wallet/operations
POST /v1/wallet/transfers/preview
POST /v1/wallet/transfers/confirmed
GET /v1/pos/orders/{orderId}
GET /v1/pos/orders/{orderId}/splits
POST /v1/pos/orders/{orderId}/splits/even
POST /v1/pos/orders/{orderId}/splits/items
POST /v1/pos/orders/{orderId}/splits/seats
POST /v1/pos/orders/{orderId}/splits/{splitKey}/pay
POST /v1/pos/orders/{orderId}/receipt
""".strip().splitlines()

def build(source):
    out = {
        "openapi": source["openapi"],
        "info": {"title": "ELEPAY Core Sandbox API", "version": "1.0",
                 "description": "Supported sandbox integrations. Test funds and payment fixtures only."},
        "servers": [{"url": "https://elepay.elevoratrading.com", "description": "Public sandbox"}],
        "paths": {}, "components": {}
    }
    source_components = source["components"]

    def copy_component(group, name):
        dest = out["components"].setdefault(group, {})
        if name not in dest:
            dest[name] = source_components[group][name]
            crawl(dest[name])

    def crawl(node):
        if isinstance(node, dict):
            if "$ref" in node:
                ref = node["$ref"]
                if not ref.startswith("#/components/") or len(ref.split("/")) != 4:
                    raise ValueError(f"Unsupported reference in public contract: {ref}")
                _, _, group, name = ref.split("/")
                copy_component(group, name)
            for requirement in node.get("security", []):
                for name in requirement:
                    copy_component("securitySchemes", name)
            for value in node.values():
                crawl(value)
        elif isinstance(node, list):
            for value in node:
                crawl(value)

    for line in OPERATIONS:
        verb, path = line.split()
        entry = source["paths"][path]
        operation = dict(entry[verb.lower()])
        if path.startswith("/v1/public/") or path == "/v1/auth/sandbox/access":
            operation["security"] = []
        elif "security" not in operation:
            operation["security"] = [{"oidc": []}] if path.startswith(("/v1/auth/", "/v1/wallet", "/v1/checkouts/")) else source["security"]
        selected = out["paths"].setdefault(path, {})
        if "parameters" in entry:
            selected["parameters"] = entry["parameters"]
        selected[verb.lower()] = operation
    crawl(out["paths"])
    return out

if __name__ == "__main__":
    source, output = map(Path, sys.argv[1:])
    output.write_text(json.dumps(build(json.loads(source.read_text())), indent=2, sort_keys=True) + "\n")
