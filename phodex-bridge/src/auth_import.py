"""Validate imported credentials in an isolated Codex home before committing them."""
import json
import re
import tempfile
import time
from pathlib import Path


def validate_import(api, raw, auth, error_type):
    # Retain failed validations privately: Codex may have renewed credentials even
    # when a subsequent request or commit fails. Never discard that generation.
    root = api.m.STATE / 'import-validation'
    root.mkdir(mode=0o700, exist_ok=True)
    if len(list(root.iterdir())) >= 10:
        raise error_type('RECOVERY_REQUIRED', 'Inspect retained import validations before importing again')
    work = Path(tempfile.mkdtemp(dir=root))
    rpc = None
    failure = None
    updated = auth
    validated = raw
    try:
        api.m.atomic(work / 'auth.json', raw)
        (work / 'config.toml').write_text('cli_auth_credentials_store = "file"\n')
        api.stage = 'import_initialize'
        rpc = api.m.RPC(work)
        rpc.call(1, 'initialize', {'clientInfo': {'name': 'remodex_auth_import', 'version': '1.0'},
                                  'capabilities': {'experimentalApi': True}})
        rpc.send({'method': 'initialized', 'params': {}})
        api.stage = 'import_account'
        account = rpc.call(2, 'account/read', {'refreshToken': False}).get('account')
        if not isinstance(account, dict) or account.get('type') != 'chatgpt':
            raise error_type('IMPORT_ACCOUNT_UNCONFIRMED', 'Codex did not confirm a ChatGPT account')
        api.stage = 'import_rate_limits'
        quota = rpc.call(3, 'account/rateLimits/read', {})
        if not isinstance(quota, dict) or not (isinstance(quota.get('rateLimits'), dict) or
                                               isinstance(quota.get('rateLimitsByLimitId'), dict)):
            raise error_type('IMPORT_QUOTA_UNCONFIRMED', 'Codex returned no verifiable quota response')
    except Exception as error:
        error.profile_stage = api.stage
        failure = error
    finally:
        def secondary(error):
            nonlocal failure
            error.profile_stage = api.stage
            if failure is None:
                failure = error
            else:
                failure.suppressed = getattr(failure, 'suppressed', []) + [error]
        api.stage = 'import_validation_cleanup'
        if rpc:
            try:
                rpc.close()
            except Exception as error:
                secondary(error)
        api.stage = 'import_verify'
        try:
            validated, updated = api.read(work / 'auth.json')
            if api.m.identity(updated) != api.m.identity(auth):
                raise error_type('IDENTITY_CHANGED', 'Validation changed account identity; credential retained for recovery')
            claims = api.token_claims(updated)
            if claims.get('exp') is not None and claims['exp'] <= time.time():
                raise error_type('IMPORT_TOKEN_EXPIRED', 'The validated credential is still expired; sign in again or supply a current authorization')
            account_claims = claims.get('https://api.openai.com/auth') or {}
            account_id = account_claims.get('chatgpt_account_id') if isinstance(account_claims, dict) else None
            if account_id is not None and account_id != updated['tokens']['account_id']:
                raise error_type('IDENTITY_CHANGED', 'Token account identity does not match the authorization account')
        except Exception as error:
            secondary(error)
        if failure:
            if rpc:
                stderr = api.redact(rpc.errors.decode(errors='replace'))
                failure.runtime_diagnostic = {'stderr': stderr, 'truncated': rpc.truncated,
                    'httpStatuses': re.findall(r'\b(?:status[=: ]*|HTTP\s+)([45]\d{2})\b',
                                              re.sub(r'\x1b\[[0-9;]*m', '', stderr))}
            api.stage = getattr(failure, 'profile_stage', api.stage)
            try:
                api.m.save_json(work / 'failure.json', api.error(failure))
            except Exception as error:
                error.profile_stage = 'import_failure_record'
                failure.suppressed = getattr(failure, 'suppressed', []) + [error]
    if failure:
        raise failure
    return validated, updated, work
