"""Exercise the packaged opt-in development gateway using loopback-only simulated providers.

No real provider, credentials or external network. All test keys are generated per run.
"""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
from threading import Thread
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener


def available_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def main():
    access_key = secrets.token_urlsafe(32)
    provider_key = secrets.token_urlsafe(32)
    calls = []

    class Provider(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_POST(self):
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 10 * 1024 * 1024:
                self.send_error(413)
                return
            payload = json.loads(self.rfile.read(size))
            anthropic = self.path == "/v1/messages"
            supplied = self.headers.get("x-api-key" if anthropic else "Authorization", "")
            expected = provider_key if anthropic else "Bearer " + provider_key
            if not secrets.compare_digest(supplied, expected):
                self.send_error(401)
                return
            calls.append((self.path, payload["model"]))
            usage = {"input_tokens": 5, "output_tokens": 2} if anthropic else {
                "prompt_tokens": 5, "completion_tokens": 2, "total_tokens": 7}
            if anthropic:
                result = {"id": "msg-local", "type": "message", "role": "assistant", "model": "physical",
                          "content": [{"type": "text", "text": "smoke text 世界"}],
                          "stop_reason": "end_turn", "stop_sequence": None, "usage": usage}
            else:
                result = {"id": "chat-local", "object": "chat.completion", "model": "physical",
                          "choices": [{"index": 0, "message": {"role": "assistant", "content": "smoke text 世界"},
                                       "finish_reason": "stop"}], "usage": usage}
            if payload.get("stream"):
                if anthropic:
                    events = [
                        ("message_start", {"type": "message_start", "message": {"id": "msg-local", "type": "message",
                            "role": "assistant", "content": [], "usage": {"input_tokens": 5, "output_tokens": 0}}}),
                        ("content_block_start", {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}}),
                        ("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "smoke text 世界"}}),
                        ("content_block_stop", {"type": "content_block_stop", "index": 0}),
                        ("message_delta", {"type": "message_delta", "delta": {"stop_reason": "end_turn", "stop_sequence": None}, "usage": {"output_tokens": 2}}),
                        ("message_stop", {"type": "message_stop"}),
                    ]
                    wire = "".join("event: " + kind + "\ndata: " + json.dumps(value, ensure_ascii=False) + "\n\n" for kind, value in events)
                else:
                    events = [
                        {"id": "chat-local", "choices": [{"index": 0, "delta": {"role": "assistant"}, "finish_reason": None}]},
                        {"id": "chat-local", "choices": [{"index": 0, "delta": {"content": "smoke text 世界"}, "finish_reason": None}]},
                        {"id": "chat-local", "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]},
                        {"id": "chat-local", "choices": [], "usage": usage},
                    ]
                    wire = "".join("data: " + json.dumps(value, ensure_ascii=False) + "\n\n" for value in events) + "data: [DONE]\n\n"
                content_type = "text/event-stream"
            else:
                wire = json.dumps(result, ensure_ascii=False)
                content_type = "application/json"
            body = wire.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            for index in range(0, len(body), 7):
                self.wfile.write(body[index:index + 7])
                self.wfile.flush()

    with ThreadingHTTPServer(("127.0.0.1", 0), Provider) as provider:
        thread = Thread(target=provider.serve_forever, daemon=True)
        thread.start()
        application_port, management_port = available_port(), available_port()
        while application_port == management_port:
            management_port = available_port()
        models = [{"name": protocol.lower() + "-local", "channels": [{
            "id": protocol.lower(), "protocol": protocol, "base-url": f"http://127.0.0.1:{provider.server_port}",
            "physical-model": "physical-" + protocol.lower(), "api-key": provider_key,
        }]} for protocol in ("OPENAI", "ANTHROPIC")]
        environment = {key: value for key, value in os.environ.items()
                       if not key.startswith(("PENSTOCK_", "SPRING_"))}
        environment["SPRING_APPLICATION_JSON"] = json.dumps({"penstock": {"gateway": {
            "development-enabled": True, "access-key": access_key, "models": models}}})
        opener = build_opener(ProxyHandler({}))

        def request(port, path, payload=None, anthropic=False, authorize=True):
            headers = {}
            if authorize:
                headers["x-api-key" if anthropic else "Authorization"] = access_key if anthropic else "Bearer " + access_key
            if anthropic:
                headers["anthropic-version"] = "2023-06-01"
            data = None
            if payload is not None:
                data = json.dumps(payload).encode()
                headers["Content-Type"] = "application/json"
            try:
                with opener.open(Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers), timeout=10) as result:
                    return result.status, result.read(), result.headers
            except HTTPError as error:
                with error:
                    return error.code, error.read(), error.headers

        process = None
        try:
            with tempfile.TemporaryFile(mode="w+b") as output:
                jar = Path("penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar").resolve(strict=True)
                process = subprocess.Popen(["java", "-jar", str(jar), f"--server.port={application_port}",
                    f"--management.server.port={management_port}", "--server.address=127.0.0.1",
                    "--management.server.address=127.0.0.1"], env=environment, stdout=output, stderr=subprocess.STDOUT)
                try:
                    deadline = time.monotonic() + 45
                    while time.monotonic() < deadline:
                        if process.poll() is not None:
                            raise RuntimeError("Application exited before readiness")
                        try:
                            status, _, _ = request(management_port, "/actuator/health/readiness", authorize=False)
                            if status == 200:
                                break
                        except (URLError, TimeoutError, ConnectionError):
                            pass
                        time.sleep(0.25)
                    else:
                        raise RuntimeError("Readiness timed out")
                    status, _, _ = request(application_port, "/v1/models", authorize=False)
                    assert status == 401, "Missing access key was not denied"
                    status, body, headers = request(application_port, "/v1/models")
                    assert status == 200 and len(json.loads(body)["data"]) == 2
                    assert headers.get("x-penstock-mode") == "unbilled-development"
                    for anthropic in (False, True):
                        for model in ("openai-local", "anthropic-local"):
                            for streaming in (False, True):
                                payload = {"model": model, "messages": [{"role": "user", "content": "test prompt"}],
                                           "max_tokens": 32, "stream": streaming}
                                if streaming and not anthropic:
                                    payload["stream_options"] = {"include_usage": True}
                                path = "/v1/messages" if anthropic else "/v1/chat/completions"
                                status, body, headers = request(application_port, path, payload, anthropic)
                                assert status == 200, f"Gateway call failed: {path}, {model}, {streaming}, {status}"
                                text = body.decode("utf-8")
                                assert "smoke text 世界" in text
                                assert headers.get("x-request-id") and headers.get("traceparent")
                                if streaming:
                                    assert ("message_stop" if anthropic else "[DONE]") in text
                                else:
                                    assert json.loads(body)["model"] == model
                                print(f"{path} -> {model}, stream={streaming}: passed")
                    assert len(calls) == 8, "Unexpected provider call count"
                    assert all(model.startswith("physical-") for _, model in calls)
                    print("Packaged development gateway smoke checks passed")
                except BaseException:
                    output.seek(0)
                    print(output.read().decode("utf-8", errors="replace"))
                    raise
        finally:
            if process is not None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
            provider.shutdown()
            thread.join(timeout=5)


if __name__ == "__main__":
    main()
