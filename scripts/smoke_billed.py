"""Final JAR, disposable PG16/Redis7 and one loopback provider. No deployment credentials."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, ExitStack
import hashlib
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
from threading import Event, Thread
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / 'penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar'
OPENAI = '/v1/chat/completions'
ANTHROPIC = '/v1/messages'


def docker(*args, stdin=None, env=None, timeout=30):
    result = subprocess.run(['docker', *args], input=stdin, text=True, capture_output=True,
                            timeout=timeout, env=env, encoding='utf-8')
    if result.returncode:
        # Never echo SQL, driver diagnostics or generated credentials.
        raise RuntimeError(f'Docker {args[0]} failed (exit {result.returncode})')
    return result.stdout.strip()


@contextmanager
def container(image, port, **env):
    options = [arg for key in env for arg in ('-e', key)]
    cid = docker('run', '-d', '-p', f'127.0.0.1::{port}', *options, image,
                 env={**os.environ, **env}, timeout=120)
    try:
        yield cid, int(docker('port', cid, f'{port}/tcp').split(':')[-1])
    finally:
        docker('rm', '-fv', cid)


def available_port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


def wait_for(check, seconds=20):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(0.1)
    raise TimeoutError('Timed out waiting for expected state')


@contextmanager
def gateway(config, credentials):
    port, metrics = available_port(), available_port()
    while metrics == port:
        metrics = available_port()
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        'PATH', 'SYSTEMROOT', 'WINDIR', 'JAVA_HOME', 'HOME', 'USERPROFILE', 'TEMP', 'TMP', 'LANG'}}
    env['SPRING_APPLICATION_JSON'] = json.dumps({'penstock': config})
    with tempfile.TemporaryDirectory() as work, tempfile.TemporaryFile() as logs:
        process = subprocess.Popen(['java', '-Dio.netty.leakDetection.level=paranoid', '-jar', str(JAR),
                                    f'--server.port={port}', f'--management.server.port={metrics}',
                                    '--server.address=127.0.0.1', '--management.server.address=127.0.0.1'],
                                   stdout=logs, stderr=subprocess.STDOUT, env=env, cwd=work)

        def ready():
            if process.poll() is not None:
                raise RuntimeError('Packaged billed gateway exited before readiness')
            client = HTTPConnection('127.0.0.1', metrics, timeout=2)
            try:
                client.request('GET', '/actuator/health/readiness')
                return client.getresponse().status == 200
            except OSError:
                return False
            finally:
                client.close()

        try:
            wait_for(ready, 60)
            yield port, metrics
        finally:
            process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
            logs.seek(0)
            data = logs.read()
            assert b'LEAK:' not in data and all(c.encode() not in data for c in credentials), 'Sensitive or leak diagnostic'


def run(stack):
    assert JAR.is_file(), 'Build the final JAR first'
    pg, pg_port = stack.enter_context(container('postgres:16-alpine', 5432, POSTGRES_PASSWORD=secrets.token_hex(32)))
    redis, redis_port = stack.enter_context(container('redis:7-alpine', 6379))

    def sql(statement):
        return docker('exec', '-i', pg, 'psql', '-XqAt', '-U', 'postgres', '-v', 'ON_ERROR_STOP=1',
                      '-v', 'runtime_role=billed_runtime', stdin=statement)

    def pg_ready():
        try:
            return docker('exec', pg, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres').endswith('accepting connections')
        except RuntimeError:
            return False

    wait_for(pg_ready, 45)
    migrations = sorted((ROOT / 'penstock-governance/src/main/resources/db/billing').glob('V[1-7]__*.sql'))
    assert len(migrations) == 7
    for migration in migrations:
        sql('BEGIN;\n' + migration.read_text(encoding='utf-8') + '\nCOMMIT;')
    runtime, limiter, pepper, upstream = (secrets.token_hex(32) for _ in range(4))
    sql(f"CREATE ROLE billed_runtime LOGIN PASSWORD '{runtime}';")
    grants = (ROOT / 'penstock-bootstrap/src/test/resources/billed-runtime.sql').read_text(encoding='utf-8')
    sql(grants)
    rules = 'on >' + limiter + ' ~pen:*:rl:* +eval +time +hlen +hgetall +hdel +hincrby +expire +ping +hello'
    assert docker('exec', '-i', redis, 'redis-cli', '--raw', stdin=f'ACL SETUSER billed {rules}\n') == 'OK'
    assert docker('exec', '-i', redis, 'redis-cli', '--raw', stdin='ACL SETUSER default off\n') == 'OK'
    credentials = [runtime, limiter, pepper, upstream, 'test-private-input', 'test-private-output']
    policies = []
    actor = uuid.uuid4()

    def issue(rpm=100, tpm=100000, credit=1000, protocols="'OPENAI','ANTHROPIC'", policy=True):
        tenant, kid = uuid.uuid4(), uuid.uuid4()
        key = 'sk-pen-' + secrets.token_hex(8) + '_' + secrets.token_hex(32)
        digest = hashlib.sha256((key + pepper).encode()).hexdigest()
        sql(f"SELECT billing.open_account('{tenant}'); SELECT billing.add_credit('{tenant}',gen_random_uuid(),{credit});"
            f"SELECT identity.issue_key('{tenant}','{kid}','{actor}','{key[:23]}',decode('{digest}','hex'),"
            f"ARRAY['local'],ARRAY[{protocols}],NULL);")
        if policy:
            policies.append({'tenant-id': str(tenant), 'key-id': str(kid), 'rpm': rpm, 'tpm': tpm})
        credentials.append(key)
        return tenant, kid, key

    valid, disabled, paused, restricted = issue(), issue(), issue(), issue(protocols="'OPENAI'")
    rpm, tpm, poor, missing = issue(rpm=1), issue(tpm=29), issue(credit=1), issue(policy=False)
    sql(f"SELECT identity.disable_key('{disabled[0]}','{disabled[1]}',gen_random_uuid(),'{actor}',1);"
        f"SELECT identity.set_tenant_access('{paused[0]}',gen_random_uuid(),'{actor}',false);")
    scenarios = {name: issue() for name in ('reject', 'disconnect', 'timeout', 'missing', 'over', 'cancel', 'recovery')}
    calls, failures = [], []
    entered, release = Event(), Event()
    mode = 'ok'

    class Provider(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_POST(self):
            action = mode
            calls.append(action)
            body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            if (self.path != OPENAI or body['model'] != 'physical' or body.get('stream')
                    or self.headers.get('Authorization') != 'Bearer ' + upstream
                    or any(k in self.headers for k in ('Idempotency-Key', 'x-api-key', 'x-tenant-id'))
                    or not self.headers.get('traceparent') or not self.headers.get('x-request-id')):
                failures.append('bad outbound request')
            if action in ('hold', 'cancel', 'timeout'):
                entered.set()
                if not release.wait(15):
                    return
            if action in ('disconnect', 'cancel', 'timeout'):
                return
            result = {'id': 'chat-local', 'model': 'physical', 'object': 'chat.completion', 'choices': [
                {'index': 0, 'message': {'role': 'assistant', 'content': 'test-private-output'}, 'finish_reason': 'stop'}]}
            if action not in ('missing', 'recovery'):
                result['usage'] = {'prompt_tokens': 21 if action == 'over' else 5, 'completion_tokens': 3}
            self.send_response(429 if action == 'reject' else 200)
            self.send_header('Retry-After', '999')
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(json.dumps(result).encode())

    provider = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Provider))
    Thread(target=provider.serve_forever, daemon=True).start()
    stack.callback(provider.shutdown)
    stack.callback(release.set)
    config = {'gateway': {'billed-enabled': True, 'first-token-timeout': '4s', 'max-duration': '6s',
                          'models': [{'name': 'local', 'max-output-tokens': 10, 'channels': [{
                              'id': 'fixed', 'protocol': 'OPENAI', 'physical-model': 'physical', 'api-key': upstream,
                              'base-url': f'http://127.0.0.1:{provider.server_port}'}]}]},
              'billing': {'database': 'postgres', 'pepper': pepper, 'limits': policies,
                          'prices': [{'model': 'local', 'channel-id': 'fixed', 'version': 'v1', 'input-token-limit': 20,
                                      'input-price': 1000000, 'output-price': 2000000}],
                          'postgres': {'host': '127.0.0.1', 'port': pg_port, 'tls': False,
                                       'username': 'billed_runtime', 'password': runtime},
                          'redis': {'host': '127.0.0.1', 'port': redis_port, 'tls': False,
                                    'username': 'billed', 'password': limiter}}}
    port, metrics = stack.enter_context(gateway(config, credentials))

    def send(subject=valid, operation=None, path=OPENAI, target=port, extra=(), **params):
        client = HTTPConnection('127.0.0.1', target, timeout=15)
        payload = json.dumps({'messages': [{'role': 'user', 'content': 'test-private-input'}],
                              'model': 'local', 'max_tokens': 10, **params}).encode()
        client.putrequest('POST', path)
        client.putheader('Content-Type', 'application/json')
        client.putheader('Content-Length', str(len(payload)))
        client.putheader('x-request-id', str(uuid.uuid4()))
        client.putheader('x-tenant-id', str(uuid.uuid4()))
        if operation != '':
            client.putheader('Idempotency-Key', str(operation or uuid.uuid4()))
        if path == ANTHROPIC:
            client.putheader('x-api-key', subject[2])
            client.putheader('anthropic-version', '2023-06-01')
        else:
            client.putheader('Authorization', 'Bearer ' + subject[2])
        for name, value in extra:
            client.putheader(name, value)
        client.endheaders(payload)
        return client

    def expect(status, *args, code=None, retry=None, **kwargs):
        client = send(*args, **kwargs)
        try:
            response = client.getresponse()
            data = response.read()
            actual = response.getheader('x-penstock-error-code')
            assert response.status == status, f'Expected {status}, got {response.status} ({actual})'
            assert code is None or actual == code, f'Expected {code}, got {actual}'
            assert response.getheader('x-penstock-mode') is None
            advice = response.getheader('Retry-After')
            if retry:
                assert int(advice) in retry
            else:
                assert advice is None
            if status == 200:
                assert json.loads(data)['model'] == 'local' and b'test-private-output' in data
            else:
                assert all(c.encode() not in data for c in credentials)
        finally:
            client.close()

    def state(subject, operation):
        return sql(f"SELECT state,held_micros,balance_micros FROM billing.request JOIN billing.account USING(tenant_id) "
                   f"WHERE tenant_id='{subject[0]}' AND request_id='{operation}';")

    expect(403, target=metrics)
    expect(403, path='/v1/models')
    expect(400, operation='')
    expect(400, extra=[('Idempotency-Key', str(uuid.uuid4()))])
    expect(400, operation=str(uuid.uuid4()).upper())
    expect(400, stream=True, code='UNSUPPORTED_CONVERSION')
    expect(400, max_tokens=11)
    expect(413, messages=[{'role': 'user', 'content': 'x' * (10 * 1024 * 1024)}], code='PAYLOAD_TOO_LARGE')
    expect(401, (None, None, 'sk-pen-' + secrets.token_hex(8) + '_' + secrets.token_hex(32)))
    expect(401, disabled, code='KEY_DISABLED')
    expect(403, paused, code='PERMISSION_DENIED')
    expect(403, restricted, path=ANTHROPIC)
    expect(403, model='forbidden')
    expect(503, missing, code='DEPENDENCY_UNAVAILABLE')
    expect(402, poor, code='QUOTA_EXHAUSTED')
    expect(429, tpm, code='TPM_LIMIT_EXCEEDED', retry=[61], extra=[('x-tpm-limit', '1000000')])
    sql('REVOKE EXECUTE ON FUNCTION billing.settle(uuid,uuid) FROM billed_runtime;')
    expect(503, code='DEPENDENCY_UNAVAILABLE')
    sql(grants)
    assert not calls and sql('SELECT count(*) FROM billing.request') == '0'
    print('Ingress, runtime grants, authorization, TPM and balance: no dispatch')

    op = uuid.uuid4()
    expect(200, rpm, op, path=ANTHROPIC)
    expect(429, rpm, op, code='RPM_LIMIT_EXCEEDED', retry=range(1, 62))
    assert len(calls) == 1 and state(rpm, op) == 'SETTLED|0|989'
    mode = 'hold'
    with ThreadPoolExecutor(1) as pool:
        future = pool.submit(expect, 200, valid, op)
        try:
            assert entered.wait(10) and state(valid, op) == 'DISPATCHED|40|1000'
            expect(409, valid, op, code='BILLING_REQUEST_CONFLICT')
            assert state(valid, op) == 'DISPATCHED|40|1000'
        finally:
            release.set()
        future.result(timeout=10)
    assert state(valid, op) == 'SETTLED|0|989'
    expect(409, valid, op, path=ANTHROPIC, max_tokens=9, code='BILLING_REQUEST_CONFLICT')
    assert len(calls) == 2
    assert sql(f"SELECT input_tokens,output_tokens,final_usage FROM billing.checkpoint WHERE tenant_id='{valid[0]}'") == '5|3|t'
    assert sql(f"SELECT count(*) FROM billing.event WHERE tenant_id='{valid[0]}' AND kind='SETTLE'") == '1'
    print('Both protocols, concurrent ownership, replay, cross-tenant scope, evidence and settlement: passed')

    for mode, subject in scenarios.items():
        op = uuid.uuid4()
        before = len(calls)
        entered.clear()
        release.clear()
        if mode == 'recovery':
            # Simulate unavailable cleanup after dispatch, then advance the test lease as fixture owner.
            sql("CREATE FUNCTION public.fail_cleanup() RETURNS trigger LANGUAGE plpgsql AS $$BEGIN "
                "RAISE EXCEPTION 'test cleanup unavailable'; END$$; CREATE TRIGGER fail_cleanup BEFORE UPDATE "
                "ON billing.request FOR EACH ROW WHEN (NEW.state='UNKNOWN') EXECUTE FUNCTION public.fail_cleanup();")
        if mode == 'cancel':
            client = send(subject, op)
            try:
                assert entered.wait(10)
            finally:
                client.close()
            wait_for(lambda: state(subject, op) == 'UNKNOWN|40|1000', 3)
        else:
            expect(504 if mode == 'timeout' else 503, subject, op)
        release.set()
        if mode == 'recovery':
            assert state(subject, op) == 'DISPATCHED|40|1000'
            sql(f"DROP TRIGGER fail_cleanup ON billing.request; UPDATE billing.request SET expires_at=now() "
                f"WHERE request_id='{op}'; SELECT billing.recover(1);")
        assert state(subject, op) == 'UNKNOWN|40|1000'
        expect(409, subject, op, code='BILLING_REQUEST_CONFLICT')
        expect(503, subject, code='DEPENDENCY_UNAVAILABLE')
        assert len(calls) == before + 1 and calls[-1] == mode
        print(f'{mode}: one attempt, UNKNOWN and retained hold')
    assert not failures
    before = len(calls)
    # Stop only the disposable Redis server. The JAR has no management credentials.
    docker('stop', '-t', '3', redis)
    expect(503, code='DEPENDENCY_UNAVAILABLE')
    assert len(calls) == before and sql(f"SELECT count(*) FROM billing.request WHERE tenant_id='{valid[0]}'") == '1'
    print('Redis disconnect: no reservation or dispatch')


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Assertions are required')
    with ExitStack() as resources:
        run(resources)
    print('Packaged billed gateway smoke checks passed')
