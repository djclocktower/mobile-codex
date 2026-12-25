#!/usr/bin/env python3
"""Bound the lifetime of an explicitly approved Android shell command and its jobs."""
import json
import os
import signal
import subprocess
import sys
import threading

def watch(request, stop):
    """Ends the command when whoever started it closes our input: it stopped the command, or is gone itself."""
    def wait():
        # Not through sys.stdin: a thread that waits there would crash Python's own exit.
        while os.read(0, 4096):
            pass
        stop()
    if request.get('watch'):
        threading.Thread(target=wait, daemon=True).start()

def main():
    request = json.loads(sys.stdin.buffer.readline(64001).decode('utf-8'))
    command, limit = request['command'], request.get('timeout', 60)
    if os.name == 'nt':
        return windows(request, command, limit)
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
    watch(request, stop)
    try:
        return child.wait(timeout=limit)
    except subprocess.TimeoutExpired:
        return 124
    finally:
        stop()
        try:
            os.killpg(child.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
        child.wait()

def bind():
    """Puts this program into a job that ends with it. What the command starts is born into it, also what goes on in the background."""
    import ctypes
    import struct
    kernel = ctypes.WinDLL('kernel32')
    kernel.CreateJobObjectW.restype = kernel.GetCurrentProcess.restype = ctypes.c_void_p
    job = ctypes.c_void_p(kernel.CreateJobObjectW(None, None))
    # JOBOBJECT_EXTENDED_LIMIT_INFORMATION with nothing but JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE.
    limits = struct.pack('@qqINNINII6Q4N', 0, 0, 0x2000, *[0] * 16)
    kernel.SetInformationJobObject(job, 9, limits, len(limits))
    kernel.AssignProcessToJobObject(job, ctypes.c_void_p(kernel.GetCurrentProcess()))

def windows(request, command, limit):
    """A Windows PC host: the command and everything it started end together."""
    hidden = 0x08000000
    bind()
    # As one line: a list would have the quotes in the command escaped, which cmd does not understand.
    child = subprocess.Popen(f'"{os.environ.get("ComSpec", "cmd.exe")}" /d /s /c "{command}"', stdin=subprocess.DEVNULL, creationflags=hidden | 0x00000200)
    def stop(*_):
        subprocess.run(['taskkill', '/pid', str(child.pid), '/T', '/F'], capture_output=True, creationflags=hidden)
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    watch(request, stop)
    try:
        return child.wait(timeout=limit)
    except subprocess.TimeoutExpired:
        return 124
    finally:
        stop()
        child.wait()

if __name__ == '__main__':
    sys.exit(main())
