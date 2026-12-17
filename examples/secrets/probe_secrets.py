"""Runs inside a sandbox: what code there can and cannot do with an injected key. Prints no secret and no response body,
only status codes, counts and yes/no answers. Run with: python3 probe_secrets.py"""

import json
import os
import pathlib
import ssl
import urllib.error
import urllib.request

PREFIX = "sk-" + "or-"  # what an OpenRouter key starts with; built at run time so this file does not match itself


def call(url: str, auth: str | None = None) -> tuple[int | str, dict | None | str]:
    """Fetch *url* (optionally with an Authorization header) without leaking its body.

    Returns (status, parsed JSON or None), or ("refused", exception type name) on connection errors.
    """
    # Cloudflare in front of some APIs refuses Python's default user agent; any explicit one passes.
    headers = {"User-Agent": "c8-sandbox-probe/1"}
    if auth:
        headers["Authorization"] = auth
    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            body = r.read()
            try:
                return r.status, json.loads(body)
            except ValueError:
                return r.status, None
    except urllib.error.HTTPError as e:
        return e.code, None
    except (urllib.error.URLError, ssl.SSLError, OSError) as e:
        return "refused", type(getattr(e, "reason", e)).__name__


def report(what: str, result: object) -> None:
    """Print one probe outcome as a fixed-width line."""
    print(f"{what:58} {result}")


# 1. The key is not in the sandbox: not in the environment, not in any file under the workspace or the trust bundle.
report("key in the environment", any(PREFIX in v for v in os.environ.values()))
hits = 0
for root in ("/workspace", "/run/ate", "/tmp", "/etc"):
    for p in pathlib.Path(root).rglob("*"):
        try:
            if p.name != "probe_secrets.py" and p.is_file() and p.stat().st_size < 5_000_000 and PREFIX.encode() in p.read_bytes():
                hits += 1
        except OSError:
            pass
report("files containing the key (workspace, /run/ate, /tmp, /etc)", hits)

# 2. A placeholder header on the allowed host: the gateway swaps in the key, the API answers.
status, body = call("https://eu.openrouter.ai/api/v1/models/user", "placeholder")
models = len(body["data"]) if isinstance(body, dict) and "data" in body else None
report("allowed host, placeholder header", f"HTTP {status}, models listed: {models}")

# 3. The allowed host without the header: nothing is injected, the API refuses.
status, _ = call("https://eu.openrouter.ai/api/v1/models/user")
report("allowed host, no header", f"HTTP {status}")

# 4. Hosts outside the policy: the global OpenRouter host, any other site.
for url in ("https://openrouter.ai/api/v1/models/user", "https://example.com/"):
    status, why = call(url, "placeholder")
    report(f"not allowed: {url.split('/')[2]}", f"{status} {why or ''}".strip())

# 5. The response to the allowed call holds no key either (the API does not echo it).
status, body = call("https://eu.openrouter.ai/api/v1/models/user", "placeholder")
report("key in the API's response", PREFIX in json.dumps(body))
