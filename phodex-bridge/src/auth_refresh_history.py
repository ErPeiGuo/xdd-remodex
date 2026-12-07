"""Bounded, atomic refresh evidence. Contains metadata/diagnostics, never credentials."""
import datetime as dt
import hashlib
import json
import time
import uuid

MAX_RECORDS = 512
MAX_DAYS = 90


class RefreshHistory:
    def __init__(self, api):
        self.api = api
        # Rolling deployments may load this module with the previous Profiles
        # constructor. The journal must exist before any refresh can rotate tokens.
        if not hasattr(api, 'audit'):
            from auth_audit import CredentialAudit
            api.audit = CredentialAudit(api)
        self.record = None
        self.errors = []

    @property
    def root(self):
        return self.api.m.STATE / 'refresh-history'

    def now(self):
        return dt.datetime.fromtimestamp(time.time(), dt.timezone.utc).isoformat()

    def save(self, record):
        # The API's credential reader registers old AND newly issued secrets for redaction.
        clean = json.loads(self.api.redact(json.dumps(record)))
        if clean.get('diagnostic'):
            clean['diagnostic'] = self.api.bound_refresh_diagnostic(clean['diagnostic'])
        self.api.m.save_json(self.root / (record['id'] + '.json'), clean)

    def records(self):
        if not self.root.exists():
            return []
        rows = []
        for path in self.root.glob('*.json'):
            try:
                rows.append(json.loads(path.read_text()))
            except FileNotFoundError:
                # Read-only callers don't hold the rotation lock; retention can remove a
                # file between enumeration and reading. Other storage/parse errors propagate.
                continue
        return sorted(rows, key=lambda row: (row['startedAt'], row['id']), reverse=True)

    def prune(self):
        cutoff = time.time() - MAX_DAYS * 86400
        for i, row in enumerate(self.records()):
            if i >= MAX_RECORDS - 1 or dt.datetime.fromisoformat(row['startedAt']).timestamp() < cutoff:
                (self.root / (row['id'] + '.json')).unlink()

    def recover(self):
        # Called ONLY with the host manager lock, before starting a new maintenance/refresh.
        # A pending operation here belongs to an interrupted previous owner, never a live one.
        rows = self.records()
        for row in self.legacy_records(rows):
            self.save(row)  # Preserve an unseen old failure before a new result replaces state.
        for row in rows:
            if row['status'] == 'running':
                row.update(status='interrupted', finishedAt=self.now(), diagnostic={
                    'type': 'InterruptedRefresh', 'code': 'REFRESH_INTERRUPTED',
                    'stage': row['stage'], 'message': 'Refresh process ended without a final result; credential outcome is unknown. Inspect the saved file before retrying.'})
                self.save(row)

    def daily(self, report):
        folder = self.api.m.STATE / 'refresh-daily'
        self.api.m.save_json(folder / (report['completedDay'] + '.json'),
                             json.loads(self.api.redact(json.dumps(report))))
        for path in sorted(folder.glob('*.json'), reverse=True)[MAX_DAYS:]:
            path.unlink()

    def stage(self, stage):
        if self.record is None or self.record['stage'] == stage:
            return
        self.record['stage'] = stage
        if stage in ('refresh_committed', 'refresh_current_persisted'):
            self.record['credentialOutcome'] = 'verified_and_saved'
        if len(self.record['stages']) < 64:
            self.record['stages'].append({'stage': stage, 'at': self.now()})
        else:
            self.record['stagesTruncated'] = True
        try:
            self.save(self.record)
        except Exception as error:
            self.errors.append(error)  # Never replace a refresh/commit failure with a logging error.

    def run(self, number, revision, work):
        self.recover()
        self.prune()
        record = {'id': str(uuid.uuid4()), 'profile': number, 'source': getattr(self.api, 'refresh_source', 'manual'),
                  'startedAt': self.now(), 'status': 'running', 'stage': 'refresh_start',
                  'stages': [{'stage': 'refresh_start', 'at': self.now()}], 'requestedRevision': revision, 'attempt': 1}
        # Capture only version/expiry metadata, not tokens or their hashes.
        path = (self.api.m.BASE if number == 'current' else self.api.m.PROFILES / number) / 'auth.json'
        self.api.stage = 'refresh_start'
        self.save(record)  # Must persist BEFORE attempting token rotation.
        self.record, self.errors = record, []
        result = failure = None
        before = None
        try:
            self.api.stage = 'refresh_validate'
            if number != 'current':
                self.api.target(number, revision)
            _, before = self.api.read(path)
            record['before'] = {'lastRefresh': before.get('last_refresh'), 'accessExpiresAt': self.api.m.expiry(before)}
            self.api.audit.emit('refresh_started', slot=number, refreshOperationId=record['id'],
                                source=record['source'], before=self.api.audit.snapshot(path))
            result = work()
            record.update(status='refreshed', credentialOutcome='verified_and_saved')
        except BaseException as error:
            failure = error
            error.refresh_operation_id = record['id']
            record.update(status='failed', diagnostic=self.api.error(error))
        finally:
            try:
                if before is not None:
                    _, after = self.api.read(path)
                    record['after'] = {'lastRefresh': after.get('last_refresh'), 'accessExpiresAt': self.api.m.expiry(after),
                                       'credentialsChanged': before['tokens'] != after['tokens']}
            except Exception as error:
                self.errors.append(error)
            record['finishedAt'] = self.now()
            record['durationMs'] = max(0, int((dt.datetime.fromisoformat(record['finishedAt']) - dt.datetime.fromisoformat(record['startedAt'])).total_seconds()*1000))
            try:
                self.api.audit.emit('refresh_finished', slot=number, refreshOperationId=record['id'],
                                    source=record['source'], outcome=record['status'],
                                    credentialOutcome=record.get('credentialOutcome'),
                                    after=self.api.audit.snapshot(path), diagnostic=record.get('diagnostic'))
            except Exception as error:
                self.errors.append(error)
            if self.errors:
                if failure is not None:
                    failure.suppressed = getattr(failure, 'suppressed', []) + self.errors
                    record['diagnostic'] = self.api.error(failure)
                else:
                    failure = self.errors[0]
                    failure.suppressed = getattr(failure, 'suppressed', []) + self.errors[1:]
                    record.update(status='failed', diagnostic=self.api.error(failure))
            try:
                self.save(record)
            except Exception as error:
                if failure is None:
                    failure = error
                else:
                    failure.suppressed = getattr(failure, 'suppressed', []) + [error]
            self.record = None
        if failure is not None:
            raise failure
        return dict(result, refreshOperationId=record['id'])

    def legacy_records(self, rows):
        # Surface the last pre-upgrade failure without pretending to reconstruct lost history.
        known = {row['profile'] for row in rows}
        legacy = []
        for number, entry in self.api.m.state_read().get('profiles', {}).items():
            last = entry.get('last_result') or {}
            if number in known or last.get('status') != 'failed':
                continue
            at = entry.get('last_attempt')
            stamp = dt.datetime.fromtimestamp(at, dt.timezone.utc).isoformat() if at else '1970-01-01T00:00:00+00:00'
            fingerprint = hashlib.sha256(json.dumps([number, at, last], sort_keys=True).encode()).hexdigest()[:32]
            legacy.append({'id': 'legacy-' + fingerprint, 'profile': number, 'source': 'legacy', 'status': 'failed',
                         'startedAt': stamp, 'finishedAt': stamp, 'stage': (last.get('diagnostic') or {}).get('stage'),
                         'diagnostic': last.get('diagnostic'), 'legacy': True})
        return legacy

    def view(self, operation_id=None):
        rows = self.records()
        rows += self.legacy_records(rows)
        rows.sort(key=lambda row: (row['startedAt'], row['id']), reverse=True)
        # Label is metadata, not credentials. Never read or refresh auth files just to list history.
        for row in rows:
            row['displayName'] = self.api.label(row['profile'])
        if operation_id:
            row = next((row for row in rows if row['id'] == operation_id), None)
            if row is None:
                raise FileNotFoundError('Refresh record expired or does not exist')
            if row.get('diagnostic'):
                row['diagnostic'] = self.api.bound_restart_diagnostic(row['diagnostic'])
            return {'record': row}
        summaries = []
        for row in rows[:MAX_RECORDS]:
            diagnostic = row.get('diagnostic') or {}
            summary = {k: v for k, v in row.items() if k not in ('diagnostic', 'stages', 'requestedRevision', 'before', 'after')}
            summary.update(errorCode=diagnostic.get('code'), errorStage=diagnostic.get('stage'),
                           httpStatuses=diagnostic.get('httpStatuses') or (diagnostic.get('runtime') or {}).get('httpStatuses', []))
            summaries.append(summary)
        return {'records': summaries, 'retentionDays': MAX_DAYS, 'retentionCount': MAX_RECORDS,
                'truncated': len(rows) > MAX_RECORDS}
