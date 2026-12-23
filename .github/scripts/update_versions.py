import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import urllib.request

REPO = "dylan0728-web/Market"
TAG = "market-update"
VERSION_FILE = pathlib.Path("versions.json")
API_URL = f"https://api.github.com/repos/{REPO}/releases/tags/{TAG}"


def request(url, token=None, accept=None):
    headers = {
        "User-Agent": "HY-Market-Version-Updater",
        "Cache-Control": "no-cache, no-store",
        "Pragma": "no-cache",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if accept:
        headers["Accept"] = accept

    req = urllib.request.Request(url, headers=headers)
    last_error = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=120) as response:
                return response.read()
        except Exception as error:
            last_error = error
            if attempt == 2:
                raise
    raise last_error


def find_apkanalyzer():
    found = shutil.which("apkanalyzer")
    if found:
        return found

    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        candidate = pathlib.Path(sdk) / "cmdline-tools" / "latest" / "bin" / "apkanalyzer"
        if candidate.exists():
            return str(candidate)
        for candidate in (pathlib.Path(sdk) / "cmdline-tools").glob("*/bin/apkanalyzer"):
            if candidate.exists():
                return str(candidate)

    raise RuntimeError("Could not find Android SDK apkanalyzer")


def asset_fingerprint(asset):
    digest = asset.get("digest")
    if digest:
        return digest.lower()
    return f"size:{asset.get('size', 0)}|updated:{asset.get('updated_at', '')}"


def main():
    token = os.environ.get("GITHUB_TOKEN")
    if not token:
        raise RuntimeError("Missing GITHUB_TOKEN")

    apkanalyzer = find_apkanalyzer()
    print("Reading market-update release...")
    release_data = json.loads(
        request(API_URL, token, "application/vnd.github+json").decode("utf-8")
    )

    old_data = {}
    if VERSION_FILE.exists():
        old_data = json.loads(VERSION_FILE.read_text(encoding="utf-8"))

    versions = old_data.get("versions", {})
    if not isinstance(versions, dict):
        versions = {}
    versions = {
        name: str(version).strip()
        for name, version in versions.items()
        if name.lower() != "hy.apk"
        and isinstance(version, (str, int, float))
        and str(version).strip()
    }

    asset_digests = old_data.get("asset_digests", {})
    if not isinstance(asset_digests, dict):
        asset_digests = {}

    apk_assets = [
        asset for asset in release_data.get("assets", [])
        if asset.get("name", "").lower().endswith(".apk")
        and asset.get("name", "").lower() != "hy.apk"
    ]
    print(f"Found {len(apk_assets)} APKs assets")

    failures = []
    for asset in apk_assets:
        name = asset["name"]
        asset_url = asset.get("url")
        fingerprint = asset_fingerprint(asset)

        if not asset_url:
            failures.append(f"{name}: No API download URL")
            continue

        if asset_digests.get(name) == fingerprint and versions.get(name):
            print(f"Skipping unchanged: {name} = {versions[name]}")
            continue

        apk_path = None
        try:
            print(f"\nUpdating: {name}")
            print(f"Asset ID: {asset.get('id')}")
            print(f"Uploaded at: {asset.get('updated_at')}")
            data = request(asset_url, token, "application/octet-stream")

            if not data.startswith(b"PK"):
                raise RuntimeError("Downloaded content is not a valid APK ZIP file")

            actual_sha256 = hashlib.sha256(data).hexdigest()
            expected_digest = asset.get("digest")
            if expected_digest:
                expected_digest = expected_digest.split(":", 1)[-1].lower()
                if actual_sha256.lower() != expected_digest:
                    raise RuntimeError("SHA256 mismatch; refusing to update the version record")

            with tempfile.NamedTemporaryFile(suffix=".apk", delete=False) as temp:
                temp.write(data)
                apk_path = temp.name

            result = subprocess.run(
                [apkanalyzer, "manifest", "version-name", apk_path],
                capture_output=True,
                text=True,
                timeout=90
            )
            version = result.stdout.strip()
            if result.returncode != 0 or not version:
                raise RuntimeError(result.stderr.strip() or "Could not read APK version")

            versions[name] = version
            asset_digests[name] = fingerprint
            print(f"Updated successfully: {name} = {version}")

        except Exception as error:
            message = f"{name}: {error}"
            failures.append(message)
            print(f"::warning::{message}")
        finally:
            if apk_path and os.path.exists(apk_path):
                os.unlink(apk_path)

    output = {
        "versions": versions,
        "asset_digests": asset_digests
    }
    VERSION_FILE.write_text(
        json.dumps(output, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8"
    )

    print(f"\nDone. versions.json contains  {len(versions)}  valid versions")
    if failures:
        print(f"::warning::{len(failures)} APKs have not been updated yet and will be retried automatically in the next run")
        for failure in failures:
            print(f"::warning::{failure}")


if __name__ == "__main__":
    main()
