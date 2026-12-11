import pathlib
import re
import sys

config = pathlib.Path(sys.argv[1]).resolve()
text = config.read_text()
updated, count = re.subn(
    r'(?m)^    payments:\n      path: .*\n      editors: \[shared-editor\]\n',
    '', text)
if count != 1:
    raise SystemExit('Expected exactly one disposable payments registry entry in server.yaml.')
config.write_text(updated)
print(config)
