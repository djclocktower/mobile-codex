#!/usr/bin/env python3
"""Bound the lifetime of an explicitly approved Android shell command and its jobs."""
import os
import signal
import subprocess
import sys

def main():
    command = sys.stdin.buffer.readline(32001).decode('utf-8')
    import json
    command = json.loads(command)['command']
    if os.name == 'nt':
        return windows(command)
    # The phone's shell where it exists; otherwise this is a PC host with its own.
    shell = '/system/bin/sh' if os.path.exists('/system/bin/sh') else '/bin/sh'
    child = subprocess.Popen([shell, '-c', command], start_new_session=True, stdin=subprocess.DEVNULL)
    def stop(*_):
        try:
            os.killpg(child.pid, signal.SIGTERM)
            os.killpg(child.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        return child.wait(timeout=60)
    except subprocess.TimeoutExpired:
        return 124
    finally:
        stop()
        try:
            os.killpg(child.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
        child.wait()

def windows(command):
    """A Windows PC host: the command and everything it started end together."""
    hidden = 0x08000000
    child = subprocess.Popen([os.environ.get('ComSpec', 'cmd.exe'), '/d', '/s', '/c', command], stdin=subprocess.DEVNULL, creationflags=hidden | 0x00000200)
    def stop(*_):
        subprocess.run(['taskkill', '/pid', str(child.pid), '/T', '/F'], capture_output=True, creationflags=hidden)
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        return child.wait(timeout=60)
    except subprocess.TimeoutExpired:
        return 124
    finally:
        stop()
        child.wait()

if __name__ == '__main__':
    sys.exit(main())
