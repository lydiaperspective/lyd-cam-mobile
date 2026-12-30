#!/usr/bin/env python3
"""Publish a new Forgejo release without replacing an existing release or tag."""
import hashlib
import json
import os
import re
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

tag = os.environ["RELEASE_TAG"]
if not re.fullmatch(r"v(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})", tag):
    raise SystemExit("Invalid release tag")
server = os.environ["GITHUB_SERVER_URL"].rstrip("/")
repo = os.environ["GITHUB_REPOSITORY"]
sha = os.environ["GITHUB_SHA"]
token = os.environ["RELEASE_TOKEN"]
base = server + "/api/v1/repos/" + "/".join(quote(p, safe="") for p in repo.split("/"))
apk = Path(f"release-out/lyd-cam-{tag}-universal.apk")
sums = Path("release-out/SHA256SUMS.txt")
if sums.read_text().split() != [hashlib.sha256(apk.read_bytes()).hexdigest(), "./" + apk.name]:
    raise SystemExit("APK checksum mismatch")

def request(method, path, payload=None, content_type="application/json"):
    data = json.dumps(payload).encode() if isinstance(payload, dict) else payload
    req = Request(base + path, data=data, method=method, headers={
        "Authorization": "token " + token, "Accept": "application/json",
        "Content-Type": content_type,
    })
    with urlopen(req, timeout=120) as response:
        return json.load(response)

def require_missing(path, description):
    try:
        request("GET", path)
    except HTTPError as exc:
        if exc.code == 404:
            return
        raise
    raise SystemExit(description + " already exists; choose a new version")

quoted_tag = quote(tag, safe="")
require_missing("/releases/tags/" + quoted_tag, "Release")
require_missing("/tags/" + quoted_tag, "Tag")
# Keep the release hidden until both verified assets have been uploaded.
release = request("POST", "/releases", {
    "tag_name": tag, "target_commitish": sha, "name": "LYD Cam " + tag,
    "body": "Signed Android APK and SHA-256 checksum.", "draft": True,
    "prerelease": False,
})
path = "/releases/" + str(release["id"])
try:
    for asset in (apk, sums):
        # Forgejo expects multipart/form-data for release attachments.
        boundary = "lyd-" + os.urandom(16).hex()
        data = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"attachment\"; filename=\"{asset.name}\"\r\n"
                "Content-Type: application/octet-stream\r\n\r\n").encode() + asset.read_bytes() + f"\r\n--{boundary}--\r\n".encode()
        request("POST", path + "/assets?" + urlencode({"name": asset.name}), data,
                "multipart/form-data; boundary=" + boundary)
    published = request("PATCH", path, {"draft": False})
    print("Published:", published.get("html_url", tag))
except Exception:
    print("Publishing incomplete: release may remain as a draft. Inspect it before retrying.")
    raise
