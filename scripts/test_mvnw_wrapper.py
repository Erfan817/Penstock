#!/usr/bin/env python3
"""Regression tests for the Unix Maven Wrapper's verified-ZIP extraction.

The tests run the repository's root ``mvnw`` against a tiny locally generated
Maven distribution ZIP. A narrow PATH sandbox exposes only the POSIX tools
that mvnw needs; a per-test curl stub supplies the local ZIP without network
access. ``unzip`` and ``jar`` are exposed only by the tests that opt in.
"""

from __future__ import annotations

import hashlib
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import unittest
import zipfile


REPO_ROOT = Path(__file__).resolve().parents[1]
MVNW = REPO_ROOT / "mvnw"
WRAPPER_PROPERTIES = REPO_ROOT / ".mvn" / "wrapper" / "maven-wrapper.properties"
DISTRIBUTION_URL = (
    "https://example.invalid/apache-maven-3.9.16/"
    "apache-maven-3.9.16-bin.zip"
)
DISTRIBUTION_DIR = "apache-maven-3.9.16"


# Commands that mvnw (and the local curl stub) may use. Host directories are
# never added to PATH and nothing is copied by scanning a directory: each name
# below is resolved explicitly and verified by POSIX bash. Network downloaders
# and extractors are deliberately absent from this base allowlist.
REQUIRED_BASE_TOOLS = (
    "sh",  # run mvnw and the extracted bin/mvn script
    "uname",  # OS detection
    "dirname",
    "basename",
    "tr",
    "mktemp",
    "mkdir",
    "rm",
    "chmod",
    "mv",
    "cp",  # the curl fixture stub copies the generated ZIP
)
CHECKSUM_TOOLS = ("sha256sum", "shasum")
WINDOWS_TOOLS = ("cygpath",)  # mvnw converts JAVA_HOME on Git Bash
EXTRACTOR_TOOLS = ("unzip", "jar")


def find_bash() -> str:
    """Locate a POSIX bash; on Windows prefer the Git for Windows shell."""
    candidates = []
    if os.environ.get("MVNW_TEST_BASH"):
        candidates.append(os.environ["MVNW_TEST_BASH"])
    if os.name == "nt":
        candidates.extend([
            str(Path(os.environ.get("ProgramFiles", r"C:\Program Files"))
                / "Git" / "bin" / "bash.exe"),
            str(Path(os.environ.get("ProgramFiles", r"C:\Program Files"))
                / "Git" / "usr" / "bin" / "bash.exe"),
            str(Path(os.environ.get("LOCALAPPDATA", ""))
                / "Programs" / "Git" / "bin" / "bash.exe"),
        ])
    which = shutil.which("bash")
    if which:
        candidates.append(which)
    candidates.extend(["/bin/bash", "/usr/bin/bash"])
    for candidate in candidates:
        if not candidate or not Path(candidate).is_file():
            continue
        try:
            probe = subprocess.run(
                [candidate, "-c", "command -v dirname >/dev/null"],
                capture_output=True, timeout=15,
            )
        except (OSError, subprocess.TimeoutExpired):
            continue
        if probe.returncode == 0:
            return candidate
    raise unittest.SkipTest("no POSIX bash available to run mvnw wrapper tests")


BASH = find_bash()


def to_posix(path: Path) -> str:
    if os.name != "nt":
        return str(path)
    result = subprocess.run(
        [BASH, "-c", 'cygpath -u "$1"', "_", str(path)],
        capture_output=True, text=True, check=True,
    )
    return result.stdout.strip()


def resolve_posix_tools(names: tuple[str, ...]) -> dict[str, str]:
    """Resolve explicitly named commands and return bash-verified POSIX paths."""
    script = "\n".join([
        "for name; do",
        '  target=$(command -v "$name" 2>/dev/null) || continue',
        '  case "$target" in /*) ;; *) continue ;; esac',
        '  if [ -f "$target" ] && [ -x "$target" ]; then',
        '    printf "%s\\t%s\\n" "$name" "$target"',
        "  fi",
        "done",
    ])
    probe = subprocess.run(
        [BASH, "-c", script, "_", *names],
        capture_output=True, text=True, check=True,
    )
    tools = {}
    for line in probe.stdout.splitlines():
        name, target = line.split("\t", 1)
        tools[name] = target
    return tools


def write_tool_wrapper(directory: Path, name: str, target: str) -> None:
    """Expose one verified command without exposing its whole host directory."""
    wrapper = directory / name
    wrapper.write_text(
        "#!/bin/sh\nexec " + shlex.quote(target) + ' "$@"\n',
        encoding="utf-8", newline="\n",
    )
    os.chmod(wrapper, 0o755)


def write_distribution_zip(path: Path, top_level: str = DISTRIBUTION_DIR) -> str:
    """Write a tiny distribution and return its SHA-256 digest."""
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        executable = zipfile.ZipInfo(f"{top_level}/bin/mvn")
        executable.external_attr = 0o100755 << 16
        archive.writestr(executable, '#!/bin/sh\necho FAKE-MAVEN-OK "$@"\n')
        archive.writestr(f"{top_level}/lib/marker.txt", "tiny Maven distribution\n")
    return hashlib.sha256(path.read_bytes()).hexdigest()


class MvnwWrapperTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._temp = tempfile.TemporaryDirectory(prefix="mvnw-wrapper-test-")
        cls.root = Path(cls._temp.name)

        requested = REQUIRED_BASE_TOOLS + CHECKSUM_TOOLS
        if os.name == "nt":
            requested += WINDOWS_TOOLS
        resolved = resolve_posix_tools(requested)
        missing = [name for name in REQUIRED_BASE_TOOLS if name not in resolved]
        if os.name == "nt":
            missing.extend(name for name in WINDOWS_TOOLS if name not in resolved)
        if not any(name in resolved for name in CHECKSUM_TOOLS):
            missing.append(" or ".join(CHECKSUM_TOOLS))
        if missing:
            raise unittest.SkipTest(
                "missing POSIX tools required by mvnw wrapper tests: "
                + ", ".join(missing)
            )

        cls.tool_paths = resolved
        cls.usrbin = cls.root / "usr-bin"
        cls.usrbin.mkdir()
        for name, target in resolved.items():
            write_tool_wrapper(cls.usrbin, name, target)

        # Extraction is opt-in: each directory contains only the selected tool.
        extractors = resolve_posix_tools(EXTRACTOR_TOOLS)
        cls.unzip_path = extractors.get("unzip")
        cls.unzipbin = cls.root / "unzip-bin"
        cls.unzipbin.mkdir()
        if cls.unzip_path is not None:
            write_tool_wrapper(cls.unzipbin, "unzip", cls.unzip_path)

        cls.jar_path = extractors.get("jar")
        cls.jarbin = cls.root / "jar-bin"
        cls.jarbin.mkdir()
        if cls.jar_path is not None:
            write_tool_wrapper(cls.jarbin, "jar", cls.jar_path)

    @classmethod
    def tearDownClass(cls):
        cls._temp.cleanup()

    def require_unzip(self):
        if self.unzip_path is None:
            self.skipTest("unzip is required for this mvnw wrapper test")

    def require_jar(self):
        if self.jar_path is None:
            self.skipTest("JDK jar tool is required for this mvnw wrapper test")

    def make_project(self, sha: str, url: str = DISTRIBUTION_URL) -> Path:
        project = self.root / f"project-{self._testMethodName}"
        wrapper = project / ".mvn" / "wrapper"
        wrapper.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(MVNW, project / "mvnw")
        (wrapper / "maven-wrapper.properties").write_text(
            "\n".join([
                "wrapperVersion=3.3.4",
                "distributionType=only-script",
                f"distributionUrl={url}",
                f"distributionSha256Sum={sha}",
                "",
            ]),
            encoding="utf-8", newline="\n",
        )
        return project

    def make_curl_stub(self, fixture: Path, expected_url: str, name: str) -> Path:
        stub = self.root / f"stub-{name}"
        stub.mkdir()
        log = self.root / f"curl-{name}.log"
        script = "\n".join([
            "#!/bin/sh",
            f"expected={shlex.quote(expected_url)}",
            f"fixture={shlex.quote(to_posix(fixture))}",
            f"log={shlex.quote(to_posix(log))}",
            'out=""',
            'url=""',
            'while [ "$#" -gt 0 ]; do',
            '  case "$1" in',
            '    -o) out="$2"; shift 2 ;;',
            '    -*) shift ;;',
            '    *) url="$1"; shift ;;',
            '  esac',
            'done',
            'printf "%s\\n" "$url" >> "$log"',
            'if [ "$url" != "$expected" ]; then',
            '  echo "unexpected URL: $url" >&2',
            '  exit 22',
            'fi',
            'cp -- "$fixture" "$out"',
            "",
        ])
        curl = stub / "curl"
        curl.write_text(script, encoding="utf-8", newline="\n")
        os.chmod(curl, 0o755)
        return stub

    def run_mvnw(self, project: Path, path_entries: list[Path],
                 user_home: Path, *, java_home: str | None = None):
        tmpdir = self.root / "tmp"
        tmpdir.mkdir(exist_ok=True)
        path = self.sandbox_path(path_entries)
        script = "\n".join([
            f"export PATH={shlex.quote(path)}",
            f"export TMPDIR={shlex.quote(to_posix(tmpdir))}",
            "exec sh ./mvnw --version",
        ])
        env = {k: v for k, v in os.environ.items()
               if not k.upper().startswith("MVNW_")}
        env.pop("JAVA_HOME", None)
        if java_home is not None:
            env["JAVA_HOME"] = java_home
        env["MAVEN_USER_HOME"] = to_posix(user_home)
        return subprocess.run(
            [BASH, "-c", script], cwd=str(project), env=env,
            capture_output=True, text=True, timeout=60,
        )

    @staticmethod
    def sandbox_path(entries: list[Path]) -> str:
        return ":".join(to_posix(entry) for entry in entries)

    def sandbox_which(self, entries: list[Path], command: str) -> str | None:
        script = "\n".join([
            f"export PATH={shlex.quote(self.sandbox_path(entries))}",
            f"command -v {shlex.quote(command)} 2>/dev/null",
        ])
        result = subprocess.run(
            [BASH, "-c", script], capture_output=True, text=True,
        )
        if result.returncode != 0:
            return None
        return result.stdout.strip() or None

    def distribution_files(self, user_home: Path):
        return list(user_home.rglob("bin/mvn"))

    def test_repository_properties_lock_the_zip_and_sha(self):
        properties = {}
        for line in WRAPPER_PROPERTIES.read_text(encoding="utf-8").splitlines():
            if "=" in line:
                key, value = line.split("=", 1)
                properties[key.strip()] = value.strip()
        self.assertTrue(properties.get("distributionUrl", "").endswith("-bin.zip"))
        self.assertRegex(properties.get("distributionSha256Sum", ""), r"^[0-9a-f]{64}$")

    def test_with_unzip_uses_the_original_unzip_path(self):
        self.require_unzip()
        root = self.root / "with-unzip"
        root.mkdir()
        archive = root / "apache-maven-3.9.16-bin.zip"
        sha = write_distribution_zip(archive)
        project = self.make_project(sha)
        stub = self.make_curl_stub(archive, DISTRIBUTION_URL, "with-unzip")
        user_home = root / "m2"

        result = self.run_mvnw(project, [stub, self.unzipbin, self.usrbin], user_home)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("FAKE-MAVEN-OK --version", result.stdout)
        self.assertEqual((self.root / "curl-with-unzip.log").read_text().splitlines(),
                         [DISTRIBUTION_URL])
        self.assertEqual(len(self.distribution_files(user_home)), 1)

    def test_without_unzip_uses_jar_to_extract_the_same_zip(self):
        self.require_jar()
        root = self.root / "without-unzip"
        root.mkdir()
        archive = root / "apache-maven-3.9.16-bin.zip"
        sha = write_distribution_zip(archive)
        project = self.make_project(sha)
        stub = self.make_curl_stub(archive, DISTRIBUTION_URL, "without-unzip")
        user_home = root / "m2"

        self.assertIsNone(self.sandbox_which([stub, self.usrbin, self.jarbin], "unzip"))
        result = self.run_mvnw(project, [stub, self.usrbin, self.jarbin], user_home)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("FAKE-MAVEN-OK --version", result.stdout)
        self.assertEqual((self.root / "curl-without-unzip.log").read_text().splitlines(),
                         [DISTRIBUTION_URL])
        files = self.distribution_files(user_home)
        self.assertEqual(len(files), 1)
        self.assertTrue(os.access(files[0], os.X_OK))
        self.assertFalse((project / DISTRIBUTION_DIR).exists())
        self.assertEqual(files[0].parent.parent.joinpath("mvnw.url").read_text().strip(),
                         DISTRIBUTION_URL)

    def test_without_unzip_rejects_a_sha_mismatch_before_extracting(self):
        root = self.root / "bad-sha"
        root.mkdir()
        archive = root / "apache-maven-3.9.16-bin.zip"
        write_distribution_zip(archive)
        project = self.make_project("0" * 64)
        stub = self.make_curl_stub(archive, DISTRIBUTION_URL, "bad-sha")
        user_home = root / "m2"

        result = self.run_mvnw(project, [stub, self.usrbin, self.jarbin], user_home)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Failed to validate Maven distribution SHA-256", result.stderr)
        self.assertNotIn("FAKE-MAVEN-OK", result.stdout)
        self.assertEqual(self.distribution_files(user_home), [])

    def test_without_unzip_or_jar_reports_a_clear_error(self):
        root = self.root / "no-extractor"
        root.mkdir()
        archive = root / "apache-maven-3.9.16-bin.zip"
        sha = write_distribution_zip(archive)
        project = self.make_project(sha)
        stub = self.make_curl_stub(archive, DISTRIBUTION_URL, "no-extractor")
        user_home = root / "m2"

        result = self.run_mvnw(project, [stub, self.usrbin], user_home)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("unzip is unavailable and no JDK jar tool was found", result.stderr)
        self.assertNotIn("FAKE-MAVEN-OK", result.stdout)

    def test_without_unzip_handles_a_snapshot_top_level_directory(self):
        self.require_jar()
        root = self.root / "snapshot"
        root.mkdir()
        archive = root / "apache-maven-3.9.16-bin.zip"
        sha = write_distribution_zip(archive, "apache-maven-3.9.16-SNAPSHOT")
        project = self.make_project(sha)
        stub = self.make_curl_stub(archive, DISTRIBUTION_URL, "snapshot")
        user_home = root / "m2"

        result = self.run_mvnw(project, [stub, self.usrbin, self.jarbin], user_home)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("FAKE-MAVEN-OK --version", result.stdout)
        self.assertEqual(len(self.distribution_files(user_home)), 1)

    def test_sandbox_exposes_only_the_allowlisted_tools(self):
        self.assertEqual(set(os.listdir(self.usrbin)), set(self.tool_paths))
        base = [self.usrbin]
        for command in ("wget", "curl", "unzip", "jar"):
            self.assertIsNone(
                self.sandbox_which(base, command),
                f"base sandbox unexpectedly exposes {command}",
            )
        for command in self.tool_paths:
            self.assertIsNotNone(
                self.sandbox_which(base, command),
                f"allowlisted tool {command} is not visible",
            )

        full = [self.usrbin, self.unzipbin, self.jarbin]
        self.assertIsNone(self.sandbox_which(full, "wget"))
        self.assertIsNone(self.sandbox_which(full, "curl"))
        self.assertEqual(
            self.sandbox_which(full, "unzip") is not None,
            self.unzip_path is not None,
        )
        self.assertEqual(
            self.sandbox_which(full, "jar") is not None,
            self.jar_path is not None,
        )

        stub = self.make_curl_stub(
            self.root / "isolation-unused.zip", DISTRIBUTION_URL, "isolation"
        )
        self.assertIsNotNone(self.sandbox_which([self.usrbin, stub], "curl"))
        self.assertIsNone(self.sandbox_which([self.usrbin, stub], "wget"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
