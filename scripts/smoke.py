"""Launch the packaged M0 application, exercise HTTP boundaries, then terminate it.

Run with Python 3 after Maven verify. No external network or third-party packages.
"""

import argparse
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener


def available_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=Path(
        "penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar"))
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    application_port = available_port()
    management_port = available_port()
    while management_port == application_port:
        management_port = available_port()
    opener = build_opener(ProxyHandler({}))

    def request(port, path, method="GET"):
        url = f"http://127.0.0.1:{port}{path}"
        try:
            with opener.open(Request(url, method=method), timeout=3) as response:
                return response.status, response.read()
        except HTTPError as error:
            with error:
                return error.code, error.read()

    with tempfile.TemporaryFile(mode="w+b") as output:
        process = subprocess.Popen([
            "java", "-jar", str(jar), f"--server.port={application_port}",
            f"--management.server.port={management_port}",
            "--server.address=127.0.0.1", "--management.server.address=127.0.0.1",
        ], stdout=output, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 45
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(f"Application exited with {process.returncode}")
                try:
                    status, body = request(management_port, "/actuator/health/readiness")
                    if status == 200 and json.loads(body).get("status") == "UP":
                        break
                except (URLError, TimeoutError, ConnectionError):
                    pass
                time.sleep(0.25)
            else:
                raise RuntimeError("Readiness timed out after 45 seconds")

            for path in ("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"):
                status, body = request(management_port, path)
                health = json.loads(body)
                if status != 200 or health.get("status") != "UP" or "components" in health or "details" in health:
                    raise AssertionError(f"Unexpected health response at {path}")
                print(f"GET {path} -> {status}, UP")

            status, body = request(management_port, "/actuator/prometheus")
            if status != 200 or b"jvm_memory_used_bytes" not in body:
                raise AssertionError("Prometheus JVM metrics unavailable")
            print(f"GET management /actuator/prometheus -> {status}, JVM metrics present")

            for port, path in (
                (application_port, "/actuator/prometheus"),
                (application_port, "/v1/models"),
                (application_port, "/admin/api/v1/channels"),
                (management_port, "/actuator/env"),
            ):
                status, _ = request(port, path)
                if status not in (401, 403):
                    raise AssertionError(f"Expected access denial for {path}, got {status}")
                print(f"GET port {port} {path} -> {status}, denied")
            print("Packaged application smoke checks passed")
        except BaseException:
            output.seek(0)
            print(output.read().decode("utf-8", errors="replace"))
            raise
        finally:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)


if __name__ == "__main__":
    main()
