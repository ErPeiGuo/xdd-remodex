"""Private, bounded credential provenance journal. Called under manager.lock.

Observations establish what was on disk, never who refreshed it. Host-local HMAC
references correlate generations without logging credentials or login identifiers.
"""
from contextlib import contextmanager
import hashlib
import hmac
import json
import os
from pathlib import Path
import time
import uuid

MAX_EVENTS = 2048
MAX_EVENT_BYTES = 32768
MAX_AGE_SECONDS = 90 * 86400


class CredentialAudit:
    def __init__(self, api):
        self.api = api
        self.m = api.m
        self.operation_id = str(uuid.uuid4())
        self.operation = 'internal'
        self.profile = None
        self._key = None

    @property
    def root(self):
        return self.m.STATE / 'credential-audit'

    def reference(self, kind, value):
        if self._key is None:
            path = self.root / 'key'
            self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
            if not path.exists():
                self.m.atomic(path, os.urandom(32))
            self._key = path.read_bytes()
            if len(self._key) != 32:
                raise ValueError('Invalid credential audit correlation key')
        return hmac.new(self._key, (kind + ':' + json.dumps(value, sort_keys=True)).encode(), hashlib.sha256).hexdigest()

    def version(self, raw, auth):
        tokens = auth['tokens']
        return {'accountRef': self.reference('account', self.m.identity(auth)),
                'loginRef': self.reference('login', [self.m.access_claim(auth, 'sub'), self.m.access_claim(auth, 'session_id')]),
                'credentialRef': self.reference('credentials', tokens),
                'fileRef': self.reference('file', raw.hex()),
                'accessRef': self.reference('access', tokens['access_token']),
                'refreshRef': self.reference('refresh', tokens['refresh_token']),
                'lastRefresh': auth.get('last_refresh'),
                'issuedAt': self.m.access_claim(auth, 'iat'), 'expiresAt': self.m.expiry(auth)}

    def snapshot(self, path):
        path = Path(path)
        try:
            before = path.stat()
            raw, auth = self.api.read(path)
        except FileNotFoundError:
            return {'path': str(path), 'exists': False}
        after = path.stat()
        if (before.st_dev, before.st_ino, before.st_mtime_ns, before.st_size) != (
                after.st_dev, after.st_ino, after.st_mtime_ns, after.st_size):
            raise RuntimeError('Authorization changed during audit observation; read not confirmed')
        return {'path': str(path), 'exists': True, 'sizeBytes': after.st_size,
                'modifiedAtNs': after.st_mtime_ns, **self.version(raw, auth)}

    def emit(self, event, **fields):
        folder = self.root / 'events'
        folder.mkdir(mode=0o700, parents=True, exist_ok=True)
        now = time.time()
        record = {'event': event, 'operation': self.operation, 'operationId': self.operation_id,
                  'profile': self.profile, 'at': self.m.timestamp(now), 'pid': os.getpid(),
                  'stage': self.api.stage, **fields}
        record = json.loads(self.api.redact(json.dumps(record)))
        encoded = json.dumps(record, ensure_ascii=False, indent=2).encode()
        if len(encoded) > MAX_EVENT_BYTES:
            record = {k: record[k] for k in ('event', 'operation', 'operationId', 'profile', 'at', 'pid', 'stage')}
            record.update(truncated=True, diagnosticPrefix=encoded[:8192].decode(errors='replace'))
        # Trim before adding: total retained payload <= 64 MiB, plus bounded state.
        paths = sorted(folder.glob('*.json'), reverse=True)
        for index, path in enumerate(paths):
            if index >= MAX_EVENTS - 1 or path.stat().st_mtime < now - MAX_AGE_SECONDS:
                path.unlink()
        self.m.save_json(folder / (f'{time.time_ns():020d}-' + str(uuid.uuid4()) + '.json'), record)

    def state(self):
        try:
            return json.loads((self.root / 'observations.json').read_text())
        except FileNotFoundError:
            return {'files': {}}

    def observe(self):
        state = self.state()
        files = {'current': self.m.BASE / 'auth.json', **{
            number: self.m.PROFILES / number / 'auth.json' for number in self.api.registered()}}
        current = {}
        for name, path in files.items():
            try:
                current[name] = self.snapshot(path)
            except Exception as error:
                # A corrupt unrelated slot must not block replacing/removing it.
                # Preserve the failed observation; do not pretend the slot is absent.
                current[name] = {'path': str(path), 'observationError':
                                 self.api.bound_restart_diagnostic(self.api.error(error))}
        previous = state.get('files', {})
        for name in sorted(previous.keys() | current.keys()):
            if previous.get(name) != current.get(name):
                self.emit('file_observed', slot=name, before=previous.get(name), after=current.get(name),
                          writer='not_attributed', observation='baseline' if name not in previous else 'changed')
        now = time.time()
        if now - state.get('heartbeatAt', 0) >= 3600:
            self.emit('observation_heartbeat', slots=len(current), intervalSeconds=60)
            state['heartbeatAt'] = now
        state['files'] = current
        state['lastObservedAt'] = self.m.timestamp(now)
        self.m.save_json(self.root / 'observations.json', state)

    def decision(self, name, fields):
        state = self.state()
        previous = state.setdefault('decisions', {}).get(name, {})
        signature = self.reference('decision', fields)
        if previous.get('signature') != signature or time.time() - previous.get('at', 0) >= 3600:
            self.emit(name, **fields)
            state['decisions'][name] = {'signature': signature, 'at': time.time()}
            self.m.save_json(self.root / 'observations.json', state)

    @contextmanager
    def operation_scope(self, operation, profile=None, operation_id=None):
        self.operation, self.profile = operation, profile
        if operation_id:
            self.operation_id = operation_id
        detailed = operation not in ('maintenance', 'list', 'status', 'restart-history', 'check')
        if detailed:
            self.emit('operation_started')
        failure = None
        try:
            self.observe()
            yield
        except BaseException as error:
            failure = error
            try:
                self.emit('operation_failed', diagnostic=self.api.bound_restart_diagnostic(self.api.error(error)))
            except Exception as secondary:
                error.suppressed = getattr(error, 'suppressed', []) + [secondary]
            raise
        finally:
            try:
                self.observe()
                if detailed and failure is None:
                    # Only means the handler returned; queued/failed domain results
                    # are recorded separately, not relabelled as successful switches.
                    self.emit('operation_returned')
            except Exception as secondary:
                if failure is None:
                    raise
                failure.suppressed = getattr(failure, 'suppressed', []) + [secondary]

    @contextmanager
    def write_scope(self, path, raw, kind, source=None):
        """Write-ahead evidence plus read-back, including failed writes after rename."""
        # Parse/validate before callers reach this scope; register all new secrets.
        auth = json.loads(raw)
        self.api.secrets.update(v for v in auth['tokens'].values() if isinstance(v, str) and v)
        before = self.snapshot(path)
        expected = self.version(raw, auth)
        write_id = str(uuid.uuid4())
        self.emit('write_planned', writeId=write_id, kind=kind, source=source,
                  before=before, expected=expected, destination=str(path))
        audit_phase = 'write_commit'
        try:
            yield
            audit_phase = 'write_readback'
            after = self.snapshot(path)
            if after.get('fileRef') != expected['fileRef']:
                raise RuntimeError('Credential write read-back did not match the intended file')
            audit_phase = 'write_record'
            self.emit('write_verified', writeId=write_id, kind=kind, after=after)
        except BaseException as error:
            evidence = {'writeId': write_id, 'kind': kind, 'auditPhase': audit_phase,
                        'diagnostic': self.api.bound_restart_diagnostic(self.api.error(error))}
            try:
                after = self.snapshot(path)
                evidence.update(after=after, intendedFilePresent=after.get('fileRef') == expected['fileRef'])
            except Exception as secondary:
                error.suppressed = getattr(error, 'suppressed', []) + [secondary]
                evidence['diagnostic'] = self.api.bound_restart_diagnostic(self.api.error(error))
            try:
                self.emit('write_failed', **evidence)
            except Exception as secondary:
                error.suppressed = getattr(error, 'suppressed', []) + [secondary]
            raise

    def commit(self, path, raw, kind, source=None):
        with self.write_scope(path, raw, kind, source):
            self.m.atomic(path, raw)

    def sync(self, path, raw, auth, *, dry=False):
        saved_raw, saved = self.api.read(path)
        source, destination = self.version(raw, auth), self.version(saved_raw, saved)
        old_time, new_time = self.m.credential_time(saved), self.m.credential_time(auth)
        will_write = (not dry and self.m.identity(saved) == self.m.identity(auth)
                      and old_time is not None and new_time is not None and new_time > old_time
                      and not (auth['tokens'] == saved['tokens'] and old_time == new_time))
        try:
            if will_write:
                with self.write_scope(path, raw, 'sync_current_to_library', str(self.m.BASE / 'auth.json')):
                    result = self.m.sync_active_snapshot(path, raw, auth, dry=dry)
            else:
                result = self.m.sync_active_snapshot(path, raw, auth, dry=dry)
            if result != 'already_synced':
                # Stable conflicts are recorded hourly; writes are always recorded.
                state = self.state()
                decisions = state.setdefault('syncDecisions', {})
                key = str(path)
                decision = [source['fileRef'], destination['fileRef'], result]
                prior = decisions.get(key, {})
                if will_write or prior.get('decision') != decision or time.time() - prior.get('at', 0) >= 3600:
                    self.emit('sync_decision', source=source, destination=destination, outcome=result, dryRun=dry)
                    decisions[key] = {'decision': decision, 'at': time.time()}
                    state['syncDecisions'] = dict(sorted(decisions.items(), key=lambda x: x[1]['at'])[-512:])
                    self.m.save_json(self.root / 'observations.json', state)
            return result
        except BaseException as error:
            try:
                self.emit('sync_failed', source=source, destination=destination,
                          diagnostic=self.api.bound_restart_diagnostic(self.api.error(error)))
            except Exception as secondary:
                error.suppressed = getattr(error, 'suppressed', []) + [secondary]
            raise

    def read_events(self, limit=50):
        """Host CLI only, bounded; no pairing/phone API exposes correlation references."""
        paths = sorted((self.root / 'events').glob('*.json'), reverse=True)[:limit]
        rows = []
        for path in paths:
            try:
                rows.append(json.loads(path.read_text()))
            except FileNotFoundError:
                continue  # A locked writer may prune while this read-only CLI runs.
        return {'events': rows, 'limit': limit, 'maxEvents': MAX_EVENTS, 'maxDays': 90}
