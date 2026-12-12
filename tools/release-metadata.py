import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone


def metadata(apk, sdk_tools, name, repo, tag, changes):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", name):
        raise SystemExit("Set APK_BASENAME, for example WuradOS-Store")
    if not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repo):
        raise SystemExit("Invalid GITHUB_REPOSITORY")
    signer = [str(sdk_tools / "apksigner")]
    aapt = sdk_tools / "aapt"
    if os.name == "nt":
        java = pathlib.Path(os.environ["JAVA_HOME"]) / "bin/java.exe"
        signer = [str(java), "-jar", str(sdk_tools / "lib/apksigner.jar")]
        aapt = sdk_tools / "aapt.exe"
    signature = subprocess.check_output(
        [*signer, "verify", "--print-certs", str(apk)], text=True
    )
    certificates = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", signature, re.M)
    if len(certificates) != 1:
        raise SystemExit("Exactly one signing certificate is required")
    badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
    package, code, version = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M).groups()
    if tag != f"v{version}" or not re.fullmatch(r"v\d+\.\d+\.\d+(?:-[a-zA-Z0-9.]+)?", tag):
        raise SystemExit("Tag must match APK versionName, for example v1.2.0 or v1.2.0-beta.1")
    checksum = hashlib.sha256()
    with apk.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            checksum.update(chunk)
    filename = f"{name}.apk"
    return {
        "packageName": package,
        "repository": repo,
        "certificateSha256": certificates[0],
        "release": {
            "version": version,
            "versionCode": int(code),
            "apkUrl": f"https://github.com/{repo}/releases/download/{tag}/{filename}",
            "size": apk.stat().st_size,
            "sha256": checksum.hexdigest(),
            "changes": changes,
            "publishedAt": datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z"),
            "channel": "experimental" if "-" in tag else "stable",
        },
    }, filename


def main():
    apk, output = map(pathlib.Path, sys.argv[1:])
    tag = os.environ["GITHUB_REF_NAME"]
    notes = pathlib.Path("release-notes") / f"{tag}.md"
    if not re.fullmatch(r"v\d+\.\d+\.\d+(?:-[a-zA-Z0-9.]+)?", tag) or not notes.is_file():
        raise SystemExit("Add release-notes/<tag>.md before tagging the release")
    changes = notes.read_text(encoding="utf-8").strip()
    if not changes:
        raise SystemExit("Release notes are empty")
    sdk_tools = pathlib.Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    result, filename = metadata(apk, sdk_tools, os.environ["APK_BASENAME"], os.environ["GITHUB_REPOSITORY"], tag, changes)
    output.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(apk, output / filename)
    (output / "release-metadata.json").write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    (output / "notes.md").write_text(changes + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
