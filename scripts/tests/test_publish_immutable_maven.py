"""Unit tests for scripts/publish-immutable-maven-repository.ps1."""

import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "publish-immutable-maven-repository.ps1"


def _metadata_xml(group_id: str, artifact_id: str, latest: str, release: str, versions: list[str], updated: str) -> str:
    ver_lines = "\n".join(f"      <version>{v}</version>" for v in versions)
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        "<metadata>\n"
        f"  <groupId>{group_id}</groupId>\n"
        f"  <artifactId>{artifact_id}</artifactId>\n"
        "  <versioning>\n"
        f"    <latest>{latest}</latest>\n"
        f"    <release>{release}</release>\n"
        "    <versions>\n"
        f"{ver_lines}\n"
        "    </versions>\n"
        f"    <lastUpdated>{updated}</lastUpdated>\n"
        "  </versioning>\n"
        "</metadata>\n"
    )


class PublishImmutableMavenRepositoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pwsh = shutil.which("pwsh")
        if not cls.pwsh or not shutil.which("git"):
            raise unittest.SkipTest("PowerShell 7 and Git are required for Maven publish tests")

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="ares-maven-publish-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.remote = self.root / "origin.git"
        self.checkout = self.root / "checkout"
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env.update(
            GIT_CONFIG_NOSYSTEM="1",
            GIT_CONFIG_GLOBAL=os.devnull,
            GIT_AUTHOR_NAME="Maven Test",
            GIT_AUTHOR_EMAIL="maven-test@example.invalid",
            GIT_COMMITTER_NAME="Maven Test",
            GIT_COMMITTER_EMAIL="maven-test@example.invalid",
        )
        self._git(self.root, "init", "--bare", "--quiet", str(self.remote))
        self.checkout.mkdir()
        self._git(self.checkout, "init", "--quiet", "--initial-branch=main")
        self._git(self.checkout, "remote", "add", "origin", str(self.remote))
        (self.checkout / "README.md").write_text("fixture\n", encoding="utf-8")
        self._git(self.checkout, "add", ".")
        self._git(self.checkout, "commit", "--quiet", "-m", "init")
        self._git(self.checkout, "push", "--quiet", "-u", "origin", "main")

    def _git(self, cwd: Path, *args: str) -> str:
        res = subprocess.run(
            ["git", "-C", str(cwd), *args],
            env=self.env,
            capture_output=True,
            text=True,
            check=True,
            timeout=20,
        )
        return res.stdout.strip()

    def _run_publish(self, staged: Path, push: bool = True, expect_ok: bool = True) -> subprocess.CompletedProcess:
        cmd = [
            self.pwsh,
            "-NoProfile",
            "-NonInteractive",
            "-File",
            str(SCRIPT),
            "-StagedRepository",
            str(staged),
            "-RepositoryRoot",
            str(self.checkout),
        ]
        if push:
            cmd.append("-Push")
        res = subprocess.run(cmd, cwd=self.root, env=self.env, capture_output=True, text=True, timeout=30)
        self.assertEqual(res.returncode == 0, expect_ok, res.stdout + res.stderr)
        return res

    def _stage_artifact(self, staged: Path, version: str, pom_body: str, updated: str, versions: list[str] | None = None):
        art_dir = staged / "org/aresfirst/ares/core"
        ver_dir = art_dir / version
        ver_dir.mkdir(parents=True, exist_ok=True)
        (ver_dir / f"core-{version}.pom").write_text(pom_body, encoding="utf-8")
        meta = _metadata_xml("org.aresfirst.ares", "core", version, version, versions or [version], updated)
        (art_dir / "maven-metadata.xml").write_text(meta, encoding="utf-8")
        (art_dir / "maven-metadata.xml.sha256").write_text(
            hashlib.sha256(meta.encode("utf-8")).hexdigest(), encoding="utf-8"
        )

    def test_orphan_publish_idempotency_immutability_and_metadata_rollback_protection(self):
        staged1 = self.root / "staged1"
        self._stage_artifact(staged1, "20.0.9", "<project>20.0.9</project>\n", "20261207120000")
        self._run_publish(staged1, push=True, expect_ok=True)

        # Idempotent re-publish of identical bytes succeeds cleanly.
        self._run_publish(staged1, push=True, expect_ok=True)

        # Mutating an already-published version must be rejected.
        staged_conflict = self.root / "staged-conflict"
        self._stage_artifact(staged_conflict, "20.0.9", "<project>MUTATED</project>\n", "20261207120500")
        conflict_res = self._run_publish(staged_conflict, push=True, expect_ok=False)
        self.assertIn("Immutable Maven content differs", conflict_res.stdout + conflict_res.stderr)

        # Publishing an older version (20.0.7) must merge versions without rolling back latest/release from 20.0.9.
        staged_older = self.root / "staged-older"
        self._stage_artifact(staged_older, "20.0.7", "<project>20.0.7</project>\n", "20261201000000")
        self._run_publish(staged_older, push=True, expect_ok=True)

        meta_text = self._git(self.remote, "show", "maven:org/aresfirst/ares/core/maven-metadata.xml")
        root = ET.fromstring(meta_text)
        self.assertEqual(root.findtext("./versioning/latest"), "20.0.9")
        self.assertEqual(root.findtext("./versioning/release"), "20.0.9")
        self.assertEqual(root.findtext("./versioning/lastUpdated"), "20261207120000")
        versions = [el.text for el in root.findall("./versioning/versions/version")]
        self.assertEqual(versions, ["20.0.7", "20.0.9"])

        meta_sha256 = self._git(self.remote, "show", "maven:org/aresfirst/ares/core/maven-metadata.xml.sha256")
        expected_sha256 = hashlib.sha256((meta_text + "\n").encode("utf-8")).hexdigest()
        self.assertEqual(meta_sha256.strip(), expected_sha256)

    def test_missing_staged_repository_fails_cleanly(self):
        self._run_publish(self.root / "does-not-exist", push=False, expect_ok=False)


if __name__ == "__main__":
    unittest.main()
