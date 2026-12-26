#!/usr/bin/env python3

import argparse
import hashlib
import hmac
import time
import uuid
import urllib.request
import urllib.error
from decimal import Decimal
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--order-id", required=True, type=uuid.UUID)
parser.add_argument("--amount", required=True, type=Decimal)
args = parser.parse_args()

if not args.amount.is_finite() or not (
    Decimal("0.01") <= args.amount <= Decimal("9999999999.99")
):
    parser.error("Invalid payment amount")

if args.amount != args.amount.quantize(Decimal("0.01")):
    parser.error("Amount must have at most two decimal places")

root = Path(__file__).resolve().parents[2]

secret = next(
    (
        line.split("=", 1)[1]
        for line in (root / ".env").read_text().splitlines()
        if line.startswith("TOMATO_PAYMENT_WEBHOOK_SECRET=")
    ),
    ""
)

if not secret:
    raise SystemExit("Payment webhook secret is missing.")

body = (
    f'{{"id":"aws-demo-{uuid.uuid4()}",'
    f'"type":"payment.succeeded",'
    f'"data":{{"order_id":"{args.order_id}",'
    f'"amount":{args.amount:.2f}}}}}'
).encode("utf-8")

timestamp = str(int(time.time()))

signature = hmac.new(
    secret.encode("utf-8"),
    timestamp.encode("utf-8") + b"." + body,
    hashlib.sha256
).hexdigest()

request = urllib.request.Request(
    "http://127.0.0.1:8080/api/payments/webhook",
    data=body,
    headers={
        "Content-Type": "application/json",
        "X-Signature": f"t={timestamp},v1={signature}"
    },
    method="POST"
)

try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print("HTTP", response.status)
        print(response.read().decode())
except urllib.error.HTTPError as error:
    print("HTTP", error.code)
    print(error.read().decode())
    raise SystemExit(1)
