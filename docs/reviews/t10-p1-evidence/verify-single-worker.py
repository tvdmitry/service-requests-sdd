import sys
from pathlib import Path

sys.path.insert(0, str(Path.cwd() / 'tools'))
import dev

run_service = dev.service

def serial_browser(compose, name, *command):
    if name == 'e2e' and not command:
        command = ('npx', 'playwright', 'test', '--workers=1')
    return run_service(compose, name, *command)

dev.service = serial_browser
raise SystemExit(dev.main())
