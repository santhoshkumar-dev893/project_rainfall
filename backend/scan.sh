#!/usr/bin/env bash
# Usage: ./scan.sh <ORG_ID> [recordId]
# Runs the scan, saves the proposal, and if a record id (Account or Contact) is given approves it and fetches that record's 360.
set -euo pipefail
ORG=${1:?org id}; BASE=${BASE:-http://localhost:8080}/api/v1/tenants/$ORG
mkdir -p out
curl -sf -X POST "$BASE/setup/scan" | tee out/proposal.json | python3 -m json.tool
if [ -n "${2:-}" ]; then
  curl -sf -X POST "$BASE/setup/approve" > /dev/null
  curl -sf "$BASE/customers/$2/360" | tee out/customer-360.json | python3 -m json.tool
fi
echo "Saved to backend/out/"
