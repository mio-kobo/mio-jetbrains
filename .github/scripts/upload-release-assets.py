"""Prepare release assets, then finalize after Marketplace succeeds; never create a tag."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess


def require(condition, message):
    if not condition:
        raise ValueError(message)


def gh(*args):
    return subprocess.check_output(["gh", *args])


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--finalize", action="store_true")
    args = parser.parse_args(argv)
    repository = os.environ["GITHUB_REPOSITORY"]
    platform = repository.removeprefix("mio-kobo/mio-")
    tag = os.environ["RELEASE_TAG"]
    require(platform in ("vscode", "jetbrains"), "Unexpected repository")
    require(os.environ["GITHUB_EVENT_NAME"] == "push" and
            os.environ["GITHUB_REF"] == "refs/tags/" + tag and
            re.fullmatch(platform + r"-V(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", tag),
            "Only a stable independent tag push can change Releases")
    version = tag.split("-V", 1)[1]
    package = Path("release") / f"mio-{platform}-{version}.{'vsix' if platform == 'vscode' else 'zip'}"
    checksum = package.with_name(package.name + ".sha256")
    files = [package, checksum]
    require(set(Path("release").iterdir()) == set(files), "Expected one package and its SHA256")
    require(checksum.read_text() == f"{hashlib.sha256(package.read_bytes()).hexdigest()}  {package.name}\n",
            "Invalid local checksum")
    # Distinguish absent release from network/auth failure; all API errors propagate.
    pages = json.loads(gh("api", f"repos/{repository}/releases?per_page=100", "--paginate", "--slurp"))
    matches = [r for page in pages for r in page if r["tag_name"] == tag]
    require(len(matches) <= 1, "Ambiguous Release")
    if not matches:
        require(not args.finalize, "Prepared draft Release missing")
        # --verify-tag is essential: gh must never synthesize a missing Git tag.
        gh("release", "create", tag, "--repo", repository, "--verify-tag", "--draft",
           "--title", tag, "--generate-notes", "--target", os.environ["GITHUB_SHA"])
        current = json.loads(gh("release", "view", tag, "--repo", repository,
                                "--json", "databaseId,isDraft,isPrerelease"))
        release_id = current["databaseId"]
        require(current["isDraft"] and not current["isPrerelease"], "Expected stable draft")
        draft = True
    else:
        current = matches[0]
        require(not current["prerelease"], "Refusing prerelease Release")
        release_id, draft = current["id"], current["draft"]
    endpoint = f"repos/{repository}/releases/{release_id}"
    pages = json.loads(gh("api", endpoint + "/assets?per_page=100", "--paginate", "--slurp"))
    existing = {asset["name"]: asset for page in pages for asset in page}
    missing = []
    # Validate every collision before any upload. A retry cannot replace different bytes.
    for path in files:
        if path.name in existing:
            remote = gh("api", f"repos/{repository}/releases/assets/{existing[path.name]['id']}",
                        "-H", "Accept: application/octet-stream")
            require(hashlib.sha256(remote).digest() == hashlib.sha256(path.read_bytes()).digest(),
                    f"Refusing to replace different existing asset: {path.name}")
        else:
            missing.append(str(path))
    if args.finalize:
        require(not missing, "Release assets are incomplete")
        if draft:
            gh("release", "edit", tag, "--repo", repository, "--draft=false")
    elif missing:
        require(draft, "Refusing to change assets of an already published Release")
        gh("release", "upload", tag, *missing, "--repo", repository)
    print(f"Release {tag}: {'finalized' if args.finalize else 'assets verified'}")


if __name__ == "__main__":
    main()
