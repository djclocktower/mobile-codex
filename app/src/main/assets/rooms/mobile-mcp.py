#!/usr/bin/env python3
"""Private stdio MCP relay. The Android host owns tools, scopes and approvals."""
import json
import os
import sys
import urllib.request
import urllib.error

def relay(config, payload):
    request = urllib.request.Request(
        'http://127.0.0.1:%d/' % int(config['port']), json.dumps(payload).encode(),
        {'Authorization': 'Bearer ' + config['token'], 'Content-Type': 'application/json'})
    try:
        # The app is on this device: a proxy set for the user's programs must not get to see this.
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=86400) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError(json.load(error).get('error', 'Tool access denied')) from None

def content(value):
    """What teammates said since the last call travels with any result, as a text of its own."""
    notes = value.pop('teamNotes', '')
    text = value['teamText'] if 'teamText' in value else json.dumps(value, ensure_ascii=False)
    return [{'type': 'text', 'text': part} for part in (text, notes) if part]

def main():
    if os.name == 'nt':
        # MCP messages are UTF-8; Windows would otherwise read and write the system's legacy code page.
        for stream in (sys.stdin, sys.stdout):
            stream.reconfigure(encoding='utf-8', errors='replace')
    with open(sys.argv[1], encoding='utf-8') as handle:
        config = json.load(handle)['mcp']
    attachment_server = sys.argv[2:] == ['attachments']
    for line in sys.stdin:
        if len(line) > 2 * 1024 * 1024:
            break
        request = json.loads(line)
        if 'id' not in request:
            continue
        try:
            method = request.get('method')
            if method == 'initialize':
                result = {'protocolVersion': '2024-11-05', 'capabilities': {'tools': {}},
                          'serverInfo': {'name': 'mobile', 'version': '1.0.0'}}
            elif method == 'ping':
                result = {}
            elif method == 'tools/list':
                result = relay(config, {'action': 'list', 'attachmentServer': attachment_server})
            elif method == 'tools/call':
                params = request.get('params', {})
                value = relay(config, {'action': 'call', 'name': params.get('name'),
                                       'arguments': params.get('arguments', {}), 'attachmentServer': attachment_server})
                result = value if attachment_server else {'content': content(value)}
            else:
                raise RuntimeError('Unsupported MCP method')
            response = {'jsonrpc': '2.0', 'id': request['id'], 'result': result}
        except Exception as error:
            response = {'jsonrpc': '2.0', 'id': request['id'], 'result': {
                'isError': True, 'content': [{'type': 'text', 'text': str(error)}]}}
        print(json.dumps(response, ensure_ascii=False), flush=True)

if __name__ == '__main__':
    main()
