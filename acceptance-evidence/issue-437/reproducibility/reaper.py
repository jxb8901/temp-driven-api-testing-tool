import ctypes
import os
import pathlib
import signal
import subprocess
import sys

pid_file = pathlib.Path(sys.argv[1])
libc = ctypes.CDLL(None, use_errno=True)
if libc.prctl(36, 1, 0, 0, 0) == -1:
    raise OSError(ctypes.get_errno(), "PR_SET_CHILD_SUBREAPER")
child = subprocess.Popen(sys.argv[2:])
pid_file.write_text(str(child.pid))

def terminate(_signal, _frame):
    try:
        os.kill(child.pid, signal.SIGTERM)
    except ProcessLookupError:
        pass

signal.signal(signal.SIGTERM, terminate)
signal.signal(signal.SIGINT, terminate)
status = 0
while True:
    try:
        pid, result = os.waitpid(-1, 0)
    except ChildProcessError:
        break
    if pid == child.pid:
        status = os.waitstatus_to_exitcode(result)
sys.exit(status if status >= 0 else 128 - status)
