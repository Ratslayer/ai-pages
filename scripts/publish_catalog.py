"""Build the source matrix and publish a signed catalog from completed builds."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener

SOURCES = Path("catalog-sources.json")
SHELL = Path("shell")
PUBLIC_KEY_FILE = Path("app/src/main/assets/ai-pages-public.txt")
ASSETS = ("index.html", "app.js", "style.css")
MAX_SIZE = 6_000_000
CATALOG_FILE = "catalog.json"


def sources():
    entries = json.loads(SOURCES.read_text(encoding="utf-8"))
    if not isinstance(entries, list) or not entries:
        raise ValueError("List at least one tool in catalog-sources.json.")
    ids = set()
    for entry in entries:
        if not isinstance(entry, dict) or set(entry) - {"accepts", "minCatalog", "legacyAccepts"} != {"id", "title", "repository", "ref", "private"}:
            raise ValueError("Each source must provide id, title, repository, ref and private.")
        tool_id = entry["id"]
        if not isinstance(tool_id, str) or not re.fullmatch(r"[a-z][a-z0-9-]{0,39}", tool_id) or tool_id in ids:
            raise ValueError("Tool IDs must be unique and match [a-z][a-z0-9-]{0,39}.")
        accepts = entry.get("accepts", [])
        if not isinstance(accepts, list) or any(not isinstance(m, str) or not re.fullmatch(r"[a-z0-9.+-]+/[a-z0-9.+-]+", m) for m in accepts):
            raise ValueError(f"Invalid accepted MIME types for {tool_id}.")
        ids.add(tool_id)
        title = entry["title"]
        if not isinstance(title, str) or not title.strip() or len(title.encode("utf-16-le")) > 160:
            raise ValueError(f"Invalid title for {tool_id}.")
        repo = entry["repository"]
        ref = entry["ref"]
        if not isinstance(repo, str) or not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repo):
            raise ValueError(f"Invalid source repository for {tool_id}.")
        if not isinstance(ref, str) or not ref.strip() or not isinstance(entry["private"], bool):
            raise ValueError(f"Invalid source ref or privacy setting for {tool_id}.")
    return entries


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()


def read_asset(file):
    if not file.is_file() or file.is_symlink():
        raise ValueError(f"Missing build output {file}.")
    if file.stat().st_size > MAX_SIZE:
        raise ValueError(f"Build output {file} exceeds the catalog size limit.")
    return file.read_text(encoding="utf-8")


def published_pages(envelope):
    if not envelope:
        return {}
    try:
        catalog = json.loads(base64.b64decode(json.loads(envelope)["payload"], validate=True))
        return {page["id"]: page for page in catalog["pages"]}
    except (KeyError, TypeError, ValueError):
        return {}


def signed_catalog(entries, artifacts, key, previous_pages):
    pages = []
    for entry in entries:
        tool_id = entry["id"]
        directory = artifacts / f"page-{tool_id}"
        files = {name: read_asset(directory / name) for name in ASSETS}
        previous = previous_pages.get(tool_id, {})
        version = previous.get("version")
        if type(version) is not int or version < 1:
            version = 1
        elif files != previous.get("files") or entry.get("accepts", []) != previous.get("accepts", []):
            version += 1
        pages.append({"id": tool_id, "title": entry["title"], "version": version, "files": files})

        if entry.get("accepts"):
            pages[-1]["accepts"] = entry["accepts"]

    bridge = read_asset(SHELL / "bridge.js")
    style = read_asset(SHELL / "style.css")
    versions = {page["id"]: page["version"] for page in pages}
    shell = {}
    design = json.loads(read_asset(SHELL / "home" / "ai-pages-home.json"))
    if design.get("schema") != 1 or not all(isinstance(design.get(key), str) and design[key].strip()
                                              for key in ("html", "css")):
        raise ValueError("Invalid default Home layout.")
    for name in ("home", "settings"):
        script = bridge + "\n"
        if name == "home":
            # The Android bridge already lists tool IDs, so Home can display versions on existing APKs.
            script += f"const toolVersions = {json_bytes(versions).decode()};\n"
        shell[name] = {
            "index.html": design["html"] if name == "home" else read_asset(SHELL / name / "index.html"),
            "app.js": script + read_asset(SHELL / name / "app.js"),
            "style.css": design["css"] if name == "home" else style,
        }
    catalog = {"bridgeVersion": 1, "pages": pages, "shell": shell}
    revision = hashlib.sha256(json_bytes(catalog)).hexdigest()
    payload = json_bytes({"revision": revision, **catalog})
    signature = subprocess.run(
        ["openssl", "dgst", "-sha256", "-sign", str(key)],
        input=payload, capture_output=True, check=True,
    ).stdout
    envelope = json_bytes({
        "payload": base64.b64encode(payload).decode(),
        "signature": base64.b64encode(signature).decode(),
    })
    if len(envelope) > (900_000 if CATALOG_FILE == "catalog.json" else MAX_SIZE):
        raise ValueError("The catalog exceeds the Android shell's size limit.")
    return revision, envelope


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, newurl):
        return None


def github(method, body=None):
    repository = os.environ["GITHUB_REPOSITORY"]
    request = Request(
        f"https://api.github.com/repos/{repository}/contents/feed/{CATALOG_FILE}",
        data=None if body is None else json_bytes(body),
        headers={
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}",
            "Content-Type": "application/json",
            "X-GitHub-Api-Version": "2022-11-28",
        },
        method=method,
    )
    with build_opener(NoRedirect()).open(request, timeout=30) as response:
        return json.load(response)


def publish(entries, artifacts):
    private_key = os.environ.get("AI_PAGES_SIGNING_KEY", "").strip()
    if not private_key:
        raise ValueError("Set the AI_PAGES_SIGNING_KEY Actions secret in AI Pages.")
    try:
        existing = github("GET")
    except HTTPError as error:
        if error.code != 404:
            raise
        existing = None
    previous_envelope = b""
    if existing:
        if existing.get("content"):
            previous_envelope = base64.b64decode(existing["content"])
        else:
            # GitHub omits inline Contents data for files larger than 1 MiB.
            blob_url = f"https://api.github.com/repos/{os.environ['GITHUB_REPOSITORY']}/git/blobs/{existing['sha']}"
            request = Request(blob_url, headers={"Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}"})
            with build_opener(NoRedirect()).open(request, timeout=30) as response:
                previous_envelope = base64.b64decode(json.load(response)["content"])
    elif CATALOG_FILE != "catalog.json" and Path("feed/catalog.json").exists():
        previous_envelope = Path("feed/catalog.json").read_bytes()

    with tempfile.TemporaryDirectory() as directory:
        key = Path(directory) / "private.pem"
        key.touch(mode=0o600)
        key.write_text(private_key + "\n", encoding="utf-8")
        expected = base64.b64decode("".join(PUBLIC_KEY_FILE.read_text(encoding="utf-8").split()), validate=True)
        actual = subprocess.run(
            ["openssl", "pkey", "-in", str(key), "-pubout", "-outform", "DER"],
            capture_output=True, check=True,
        ).stdout
        if actual != expected:
            raise ValueError("AI_PAGES_SIGNING_KEY does not match the public key committed to AI Pages.")
        revision, envelope = signed_catalog(entries, artifacts, key, published_pages(previous_envelope))

    if existing and previous_envelope == envelope:
        print("The catalog is already up to date.")
        return
    body = {
        "branch": "main",
        "message": f"Publish tool catalog ({revision[:12]})",
        "content": base64.b64encode(envelope).decode(),
    }
    if existing:
        body["sha"] = existing["sha"]
    github("PUT", body)
    print(f"Published {len(entries)} tool(s) to feed/{CATALOG_FILE}.")


def main():
    global CATALOG_FILE
    parser = argparse.ArgumentParser()
    parser.add_argument("--artifacts", type=Path)
    args = parser.parse_args()
    entries = sources()
    if args.artifacts is None:
        print(json_bytes(entries).decode())
    else:
        legacy = [dict(entry, accepts=entry.get("legacyAccepts", entry.get("accepts", [])))
                  for entry in entries if entry.get("minCatalog", 1) == 1]
        publish(legacy, args.artifacts)
        CATALOG_FILE = "catalog-v2.json"
        publish(entries, args.artifacts)


if __name__ == "__main__":
    main()
