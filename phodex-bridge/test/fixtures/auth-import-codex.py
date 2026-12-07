#!/usr/bin/python3
"""Offline stdio fixture for the normal auth import CLI; never contacts a provider."""
import json
import sys
for line in sys.stdin:
    request = json.loads(line)
    if 'id' not in request:
        continue
    method = request['method']
    if method == 'initialize':
        result = {'userAgent': 'auth-import-fixture'}
    elif method == 'account/read':
        assert request['params']['refreshToken'] is False
        result = {'account': {'type': 'chatgpt', 'email': 'fixture@example.test', 'planType': 'plus'}}
    elif method == 'account/rateLimits/read':
        result = {'rateLimits': {'primary': {'usedPercent': 100}}}
    else:
        raise RuntimeError('Unexpected RPC ' + method)
    print(json.dumps({'id': request['id'], 'result': result}), flush=True)
