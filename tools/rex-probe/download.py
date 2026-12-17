"""Show how a client lists a directory and downloads a file through a terminal block.

Usage:
  python download.py URL

Makes a directory of test files under /tmp, runs a program in it, lists it with list_dir and reads
files with download_begin and a rex.data.bytes.v1 data connection. Creates a session called
rax-download and destroys it at the end. Point it only at a server you started for testing.
"""

import asyncio
import os
import shutil
import sys
import tempfile
import uuid

import websockets

from rexwire import Control, RexError, open_bytes, parse_welcome

# download_begin needs API revision 13.
REVISION = {"api_revision": 14, "api_min_revision": 11}


async def read_stream(url, ticket, stop_after=None):
    ws, first = await open_bytes(url, ticket)
    print("  handshake ->", parse_welcome(first) if first[0] == 0x81 else first.hex())
    got, sizes = bytearray(), []
    try:
        while True:
            m = await asyncio.wait_for(ws.recv(), 5)
            sizes.append(len(m))
            got.extend(m)
            if stop_after is not None and len(got) >= stop_after:
                await ws.close()
                print("  closed by the client after", len(got), "bytes")
                return got
    except asyncio.TimeoutError:
        print("  nothing more within 5 s, connection:", ws.state.name)
    except websockets.ConnectionClosed as e:
        print("  closed", e.rcvd.code if e.rcvd else None, repr(e.rcvd.reason) if e.rcvd else None)
    print("  messages:", len(sizes), "largest:", max(sizes, default=0), "empty:", sizes.count(0),
          "last sizes:", sizes[-3:])
    return got


async def download(url, c, sid, bid, path, **extra):
    try:
        r = await c.block_call(sid, bid, "download_begin", {"ref": f"download:{uuid.uuid4()}", "path": path, **extra})
    except RexError as e:
        print("  download_begin", repr(path), "-> error", e)
        return None
    print("  download_begin", repr(path), "->", {k: v for k, v in r.items() if k != "ticket"})
    return r


async def main(url):
    root = tempfile.mkdtemp(prefix="rax-download-", dir="/tmp")
    big = os.urandom(300_000)
    with open(os.path.join(root, "notes.txt"), "w") as f:
        f.write("hello\n")
    with open(os.path.join(root, "big file.bin"), "wb") as f:
        f.write(big)
    open(os.path.join(root, "empty"), "w").close()
    open(os.path.join(root, ".hidden"), "w").close()
    os.mkdir(os.path.join(root, "sub"))
    with open(os.path.join(root, "sub", "inner.txt"), "w") as f:
        f.write("inner\n")
    os.symlink("notes.txt", os.path.join(root, "link-to-file"))
    os.symlink("sub", os.path.join(root, "link-to-dir"))
    os.symlink("nowhere", os.path.join(root, "broken-link"))
    with open(os.path.join(root, "secret"), "w") as f:
        f.write("x")
    os.chmod(os.path.join(root, "secret"), 0)

    c = Control(url)
    w = await c.connect(REVISION)
    print("negotiated revision:", w.get("api_revision"))
    cr = await c.request("session.create", {"label": "rax-download", "initial_windows": [
        {"layout": {"block": {"flavor": "com.superlogical.terminal.shell",
                              "options": {"shell": "none", "command": ["/bin/sleep", "600"], "cwd": root}}}}]})
    sid, bid = cr["session_id"], cr["initial_windows"][0]["block_ids"][0]
    await c.request("session.attach", {"session_id": sid})
    try:
        print("list_dir of the working directory, with files:")
        r = await c.block_call(sid, bid, "list_dir", {"path": "", "files": True})
        print(" ", r)
        print("list_dir without files:")
        print(" ", await c.block_call(sid, bid, "list_dir", {"path": ""}))
        for path in ["sub", "link-to-dir", "notes.txt", "missing", "~", "..", "secret"]:
            r = await c.block_call(sid, bid, "list_dir", {"path": path, "files": True, "limit": 3})
            print("list_dir", repr(path), "->", {**r, "entries": (r["entries"] or [])[:3]})

        for title, path in [("a small file:", "notes.txt"), ("a file of 300 KB:", os.path.join(root, "big file.bin")),
                            ("an empty file:", os.path.join(root, "empty")), ("through a link:", "link-to-file"),
                            ("a relative path again:", "notes.txt")]:
            print(title)
            r = await download(url, c, sid, bid, path)
            if r:
                got = await read_stream(url, r["ticket"])
                print("  bytes:", bytes(got) if len(got) < 100 else len(got),
                      "same as the file:", bytes(got) == open(os.path.join(root, path), "rb").read())
        print("the client leaves early:")
        r = await download(url, c, sid, bid, os.path.join(root, "big file.bin"))
        await read_stream(url, r["ticket"], stop_after=1)
        print("an unchanged file, asked for again with its version:")
        await asyncio.sleep(1.5)
        r = await download(url, c, sid, bid, os.path.join(root, "notes.txt"))
        if r and r.get("version"):
            await download(url, c, sid, bid, os.path.join(root, "notes.txt"), if_none_match=r["version"])
        print("refused:")
        for name in ["missing", "sub", "secret", "broken-link"]:
            await download(url, c, sid, bid, os.path.join(root, name))
        try:
            await c.block_call(sid, bid, "download_begin", {"ref": "download:nope", "path": "notes.txt"})
        except RexError as e:
            print("  bad ref -> error", e)
    finally:
        await c.request("session.destroy", {"session_id": sid})
        await c.close()
        os.chmod(os.path.join(root, "secret"), 0o600)
        shutil.rmtree(root)


if __name__ == "__main__":
    asyncio.run(main(sys.argv[1]))
