#!/usr/bin/env python3
"""Repeats a drop's draw from its published data and checks the result. Needs only Python 3.

    checks/verify_draw.py DROP_ID [SERVER]
"""
import hashlib
import hmac
import json
import os
import sys
import urllib.request

DRAND = os.environ.get("DRAND_URL", "https://api.drand.sh")


def get(url):
    with urllib.request.urlopen(url, timeout=10) as response:
        return json.load(response)


def draw(seed, randomness, entries):
    """Both values are hex. Returns the entry IDs in the order of the draw."""
    key = hashlib.sha256(bytes.fromhex(seed) + bytes.fromhex(randomness)).digest()
    return sorted(entries, key=lambda entry: hmac.digest(key, entry.encode(), "sha256"))


def main():
    drop, server = sys.argv[1], (sys.argv[2:] or ["http://localhost:8080"])[0]
    data = get(f"{server}/api/drops/{drop}/draw")
    if not data["seed"]:
        sys.exit("The organizer has not revealed the seed yet.")
    # Ask drand itself, not the server we are checking.
    randomness = get(f"{DRAND}/{data['drandChain']}/public/{data['drandRound']}")["randomness"]

    checks = {
        "the seed matches the fingerprint published before the drop":
            hashlib.sha256(bytes.fromhex(data["seed"])).hexdigest() == data["seedHash"],
        "drand confirms the public random number": randomness == data["drandRandomness"],
        f"repeating the draw gives the same order for all {len(data['entries'])} entries":
            draw(data["seed"], randomness, data["entries"]) == data["order"],
    }
    for name, passed in checks.items():
        print("ok  " if passed else "FAIL", name)
    sys.exit(not all(checks.values()))


if __name__ == "__main__":
    main()
