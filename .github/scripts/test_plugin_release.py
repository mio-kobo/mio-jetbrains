"""Offline tests for release validation, including malformed and mismatched artifacts."""
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import subprocess
import unittest
from unittest.mock import patch
import zipfile

spec = importlib.util.spec_from_file_location("release", Path(__file__).with_name("plugin-release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class ReleaseTests(unittest.TestCase):
    def test_history_gate_fails_closed(self):
        # A fake Git command exercises the shell gate without creating commits/tags.
        with tempfile.TemporaryDirectory() as directory:
            git = Path(directory) / "git"
            git.write_text('''#!/bin/sh
case "$1" in
  fetch) exit "${FETCH_RESULT:-0}" ;;
  rev-parse)
    if [ "$2" = HEAD ]; then echo "${HEAD_RESULT:-trusted-sha}"; else echo trusted-sha; fi ;;
  merge-base) exit "${ANCESTOR_RESULT:-0}" ;;
  *) exit 99 ;;
esac
''')
            git.chmod(0o755)
            environment = {**os.environ, "PATH": directory + os.pathsep + os.environ["PATH"],
                           "GITHUB_EVENT_NAME": "push", "RELEASE_TAG": "jetbrains-V0.6.2",
                           "GITHUB_REPOSITORY": "mio-kobo/mio-jetbrains", "GITHUB_SHA": "trusted-sha",
                           "GITHUB_REF": "refs/tags/jetbrains-V0.6.2"}
            for overrides, expected in [({}, True), ({"FETCH_RESULT": "1"}, False),
                                        ({"HEAD_RESULT": "different-sha"}, False),
                                        ({"ANCESTOR_RESULT": "1"}, False),
                                        ({"GITHUB_EVENT_NAME": "pull_request"}, False),
                                        ({"RELEASE_TAG": ""}, False),
                                        ({"GITHUB_REF": "refs/heads/main"}, False),
                                        ({"GITHUB_REPOSITORY": "someone/fork"}, False),
                                        ({"GITHUB_SHA": "moved-tag"}, False),
                                        ({"GITHUB_EVENT_NAME": "workflow_dispatch"}, False)]:
                with self.subTest(overrides=overrides):
                    result = subprocess.run(["bash", str(release.ROOT / ".github/scripts/check-release-history.sh")],
                                            env={**environment, **overrides}, capture_output=True)
                    self.assertEqual(result.returncode == 0, expected)

    def test_strict_semver_and_independent_tags(self):
        for platform in ["vscode", "jetbrains"]:
            for version in ["0.0.0", "10.20.30", "1.2.3-alpha.1", "1.2.3+build.007"]:
                self.assertEqual(release.tag_version(platform, platform + "-V" + version), version)
            for tag in ["1.2.3", "V1.2.3", "v01.2.3", "v1.2.3-01", "v1.2.3\n",
                        "v1.2.3/evil", "v0.3.0", ("jetbrains" if platform == "vscode" else "vscode") + "-V0.6.1"]:
                with self.subTest(tag=tag), self.assertRaises(ValueError):
                    release.tag_version(platform, tag)

    def test_malformed_own_prefix_versions(self):
        for platform in ["vscode", "jetbrains"]:
            for version in ["", "1", "1.2", "01.2.3", "1.02.3", "1.2.03", "1.2.3-01", "1.2.3-alpha.01",
                            "1.2.3-", "1.2.3+", "1.2.3+a..b", "1.2.3\n", "1.2.3/evil", "１.2.3"]:
                with self.subTest(platform=platform, version=version), self.assertRaises(ValueError):
                    release.tag_version(platform, platform + "-V" + version)

    def test_source_versions(self):
        release.check_source("jetbrains", "0.6.2", "0.6.2")
        with self.assertRaises(ValueError):
            release.check_source("jetbrains", "0.6.2", "0.6.1")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            plugin = root
            plugin.mkdir(parents=True, exist_ok=True)
            package = {"publisher": "exmikupro", "name": "mio-language-support", "version": "0.3.1"}
            (plugin / "package.json").write_text(json.dumps(package))
            lock = {"version": "0.3.1", "packages": {"": {"version": "0.3.1"}}}
            with patch.object(release, "ROOT", root):
                (plugin / "package-lock.json").write_text(json.dumps(lock))
                release.check_source("vscode", "0.3.1")
                with self.assertRaises(ValueError):
                    release.check_source("vscode", "0.3.2")
                lock["packages"][""]["version"] = "0.3.0"
                (plugin / "package-lock.json").write_text(json.dumps(lock))
                with self.assertRaises(ValueError):
                    release.check_source("vscode", "0.3.1")

    def test_final_vsix_manifest_and_packaged_json(self):
        for xml_version, package_version, publisher, expected in [
            ("0.3.1", "0.3.1", "exmikupro", True),
            ("0.3.0", "0.3.1", "exmikupro", False),
            ("0.3.1", "0.3.0", "exmikupro", False),
            ("0.3.1", "0.3.1", "someone-else", False),
        ]:
            with self.subTest(xml_version=xml_version, package_version=package_version, publisher=publisher):
                data = io.BytesIO()
                with zipfile.ZipFile(data, "w") as archive:
                    archive.writestr("extension.vsixmanifest", f'<PackageManifest xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011"><Metadata><Identity Id="mio-language-support" Publisher="{publisher}" Version="{xml_version}" /></Metadata></PackageManifest>')
                    archive.writestr("extension/package.json", json.dumps({"version": package_version, "publisher": publisher, "name": "mio-language-support"}))
                data.seek(0)
                if expected:
                    release.check_archive("vscode", "0.3.1", data)
                else:
                    with self.assertRaises(ValueError):
                        release.check_archive("vscode", "0.3.1", data)

    def test_jetbrains_archive_version_and_identity(self):
        for identity, version, expected in [("com.exmikupro.mio", "0.6.2", True), ("other.plugin", "0.6.2", False), ("com.exmikupro.mio", "0.6.1", False)]:
            jar = io.BytesIO()
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/plugin.xml", f"<idea-plugin><id>{identity}</id><version>{version}</version><vendor>exmikupro</vendor><idea-version since-build=\"253\"/></idea-plugin>")
            bundle = io.BytesIO()
            with zipfile.ZipFile(bundle, "w") as archive:
                archive.writestr("mio/lib/mio.jar", jar.getvalue())
            bundle.seek(0)
            if expected:
                release.check_archive("jetbrains", "0.6.2", bundle)
            else:
                with self.assertRaises(ValueError):
                    release.check_archive("jetbrains", "0.6.2", bundle)

    def test_duplicate_jetbrains_in_older_page(self):
        pages = [{"xmlId": "com.exmikupro.mio", "vendor": {"name": "exmikupro"}}, [{"version": "0.6.3"}] * 100, [{"version": "0.6.2"}]]
        with patch.object(release, "request_json", side_effect=pages) as request, self.assertRaisesRegex(ValueError, "Already published"):
            release.check_unpublished("jetbrains", "0.6.2")
        self.assertIn("offset=100", request.call_args.args[0])

    def test_duplicate_vscode(self):
        data = {"results": [{"extensions": [{"publisher": {"publisherName": "exmikupro"}, "extensionName": "mio-language-support", "versions": [{"version": "0.3.1"}, {"version": "0.3.0"}]}]}]}
        with patch.object(release, "request_json", return_value=data), self.assertRaisesRegex(ValueError, "Already published"):
            release.check_unpublished("vscode", "0.3.0")
        with patch.object(release, "request_json", return_value=data):
            release.check_unpublished("vscode", "0.3.2")

    def test_marketplace_failure_is_not_ignored(self):
        for platform in ["jetbrains", "vscode"]:
            with patch.object(release, "request_json", side_effect=OSError("network down")), self.assertRaises(OSError):
                release.check_unpublished(platform, "1.2.3")


    def test_stable_gate_rejects_prerelease_and_metadata(self):
        for version in ["1.2.3-alpha.1", "1.2.3+build"]:
            with patch("sys.argv", ["plugin-release", "jetbrains", "jetbrains-V" + version,
                                    "--gradle-version", version, "--stable"]), self.assertRaises(ValueError):
                release.main()

    def test_jetbrains_vendor_and_compatibility_are_fixed(self):
        for vendor, since, until in [("other", "253", ""), ("exmikupro", "252", ""),
                                      ("exmikupro", "253", ' until-build="253.*"')]:
            jar = io.BytesIO()
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/plugin.xml", f'<idea-plugin><id>com.exmikupro.mio</id><version>1.2.3</version><vendor>{vendor}</vendor><idea-version since-build="{since}"{until}/></idea-plugin>')
            bundle = io.BytesIO()
            with zipfile.ZipFile(bundle, "w") as archive:
                archive.writestr("mio/lib/mio.jar", jar.getvalue())
            bundle.seek(0)
            with self.assertRaises(ValueError):
                release.check_archive("jetbrains", "1.2.3", bundle)

    def test_signing_cannot_change_tested_payload(self):
        def bundle(entries):
            data = io.BytesIO()
            with zipfile.ZipFile(data, "w") as archive:
                for name, content in entries:
                    archive.writestr(name, content)
            data.seek(0)
            return data
        original = [("mio/lib/plugin.jar", b"tested jar")]
        release.check_signed_payload(bundle(original), bundle(original))
        for entries in [[("mio/lib/plugin.jar", b"different jar")],
                        original + [("mio/extra.jar", b"injected")], []]:
            with self.subTest(entries=entries), self.assertRaises(ValueError):
                release.check_signed_payload(bundle(original), bundle(entries))

    def test_release_assets_and_finalization(self):
        import hashlib
        asset_spec = importlib.util.spec_from_file_location("assets", Path(__file__).with_name("upload-release-assets.py"))
        assets = importlib.util.module_from_spec(asset_spec)
        asset_spec.loader.exec_module(assets)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "release").mkdir()
            package = root / "release/mio-jetbrains-1.2.3.zip"
            package.write_bytes(b"tested archive")
            checksum = package.with_name(package.name + ".sha256")
            checksum.write_text(f"{hashlib.sha256(package.read_bytes()).hexdigest()}  {package.name}\n")
            environment = {"GITHUB_EVENT_NAME": "push", "GITHUB_SHA": "trusted-sha",
                           "GITHUB_REF": "refs/tags/jetbrains-V1.2.3",
                           "GITHUB_REPOSITORY": "mio-kobo/mio-jetbrains", "RELEASE_TAG": "jetbrains-V1.2.3"}
            original = Path.cwd()
            try:
                os.chdir(root)
                existing = [[{"id": 42, "tag_name": environment["RELEASE_TAG"], "draft": True, "prerelease": False}]]
                one_asset = [[{"name": package.name, "id": 1}]]
                for remote, succeeds in [(package.read_bytes(), True), (b"different bytes", False)]:
                    responses = [json.dumps(existing).encode(), json.dumps(one_asset).encode(), remote, b""]
                    with patch.dict(os.environ, environment), patch.object(assets, "gh", side_effect=responses) as api:
                        if succeeds:
                            assets.main([])
                            args = api.call_args.args
                            self.assertNotIn("--clobber", args)
                            self.assertIn(str(checksum.relative_to(root)), args)
                            self.assertNotIn(str(package.relative_to(root)), args)
                        else:
                            with self.assertRaisesRegex(ValueError, "different existing asset"):
                                assets.main([])
                            self.assertEqual(api.call_count, 3)
                both_assets = [[{"name": package.name, "id": 1}, {"name": checksum.name, "id": 2}]]
                responses = [json.dumps(existing).encode(), json.dumps(both_assets).encode(), package.read_bytes(), checksum.read_bytes(), b""]
                with patch.dict(os.environ, environment), patch.object(assets, "gh", side_effect=responses) as api:
                    assets.main(["--finalize"])
                    self.assertIn("--draft=false", api.call_args.args)
                # Dry run must fail before calling any GitHub API, even with credentials available.
                with patch.dict(os.environ, {**environment, "GITHUB_EVENT_NAME": "workflow_dispatch"}), patch.object(assets, "gh") as api:
                    with self.assertRaises(ValueError):
                        assets.main([])
                    api.assert_not_called()
                # New releases are drafts and require a pre-existing tag.
                responses = [b"[[]]", b"", b'{"databaseId": 42, "isDraft": true, "isPrerelease": false}', b"[[]]", b""]
                with patch.dict(os.environ, environment), patch.object(assets, "gh", side_effect=responses) as api:
                    assets.main([])
                    create = api.call_args_list[1].args
                    self.assertIn("--verify-tag", create)
                    self.assertIn("--draft", create)
                # Finalization cannot publish a release with missing assets.
                with patch.dict(os.environ, environment), patch.object(assets, "gh", side_effect=[json.dumps(existing).encode(), b"[[]]"]) as api:
                    with self.assertRaisesRegex(ValueError, "incomplete"):
                        assets.main(["--finalize"])
                    self.assertEqual(api.call_count, 2)
                # Published releases cannot have missing files added on retry.
                published = [[{**existing[0][0], "draft": False}]]
                with patch.dict(os.environ, environment), patch.object(assets, "gh", side_effect=[json.dumps(published).encode(), b"[[]]"]) as api:
                    with self.assertRaisesRegex(ValueError, "already published"):
                        assets.main([])
                    self.assertEqual(api.call_count, 2)
                # API errors must never be interpreted as a missing release.
                with patch.dict(os.environ, environment), patch.object(assets, "gh", side_effect=OSError("network down")) as api:
                    with self.assertRaises(OSError):
                        assets.main([])
                    self.assertEqual(api.call_count, 1)
            finally:
                os.chdir(original)

if __name__ == "__main__":
    unittest.main()
