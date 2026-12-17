"""Show how a dial tunnel block carries TCP connections from the server's machine to a client.

Usage:
  python tunnel.py URL

Starts two TCP servers on 127.0.0.1 for the tunnel to reach: one answers HTTP, and one reads until
the end of its input and then says how many bytes it got. Creates a session called rax-tunnel and
destroys it at the end. Point it only at a server you started for testing.
"""

import asyncio
import sys

import websockets

from rexwire import Control, RexError, open_bytes, parse_welcome

# Tunnel blocks need API revision 14.
REVISION = {"api_revision": 14, "api_min_revision": 11}
TUNNEL = "com.superlogical.tunnel"


async def http_server(reader, writer):
    head = await reader.readuntil(b"\r\n\r\n")
    body = b"you sent: " + head.split(b"\r\n")[0] + b"\n"
    writer.write(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n" % len(body) + body)
    await writer.drain()
    writer.close()


async def count_server(reader, writer):
    n = 0
    while chunk := await reader.read(65536):
        n += len(chunk)
    writer.write(b"got %d bytes" % n)
    await writer.drain()
    writer.close()


async def stream(url, c, sid, bid, name, send=(), half_close=False, wait=3):
    """Opens the tunnel's connection [name], sends the messages in [send], and prints what comes back."""
    try:
        tk = await c.request("data.connect", {"session_id": sid, "block_id": bid, "data_ref_id": f"conn:{name}",
                                              "subprotocol": "rex.data.bytes.v1"})
    except RexError as e:
        print("  data.connect -> error", e)
        return None
    ws, first = await open_bytes(url, tk["ticket"])
    if first[0] != 0x81:
        print("  handshake -> rejected", first.hex())
        return None
    print("  handshake -> welcome, resume window", parse_welcome(first)["resume_window_ms"])
    got, sizes = bytearray(), []
    try:
        for m in send:
            await ws.send(m)
        if half_close:
            await ws.send(b"")
        while True:
            m = await asyncio.wait_for(ws.recv(), wait)
            sizes.append(len(m))
            got.extend(m)
    except asyncio.TimeoutError:
        print("  nothing more within", wait, "s, connection:", ws.state.name)
        await ws.close()
    except websockets.ConnectionClosed as e:
        print("  closed", e.rcvd.code if e.rcvd else None, repr(e.rcvd.reason) if e.rcvd else None)
    print("  message sizes:", sizes[:6], "..." if len(sizes) > 6 else "", "bytes:", len(got))
    return bytes(got)


async def main(url):
    web = await asyncio.start_server(http_server, "127.0.0.1", 0)
    counter = await asyncio.start_server(count_server, "127.0.0.1", 0)
    web_port, count_port = web.sockets[0].getsockname()[1], counter.sockets[0].getsockname()[1]

    c = Control(url, name="rax-probe")
    w = await c.connect(REVISION)
    me = w["client"]["id"]
    print("negotiated revision:", w.get("api_revision"), "client:", me)
    cr = await c.request("session.create", {"label": "rax-tunnel", "initial_windows": [
        {"layout": {"block": {"flavor": "com.superlogical.terminal.shell",
                              "options": {"shell": "none", "command": ["/bin/sleep", "600"]}}}}]})
    sid = cr["session_id"]
    await c.request("session.attach", {"session_id": sid})
    await c.drain_events(0.3)

    async def dial(host, port, **extra):
        r = await c.request("session.new_block", {"session_id": sid, "flavor": f"{TUNNEL}.dial", "label": "rax-probe",
                                                  "options": {"host": host, "port": port}, **extra})
        return r["block_id"]

    try:
        print("a dial tunnel to the HTTP server:")
        bid = await dial("127.0.0.1", web_port)
        print("  block:", bid)
        for e in await c.drain_events(0.5):
            print("  event:", e["payload"])
        print("  info:", await c.block_call(sid, bid, "info", creator=TUNNEL))
        view = await c.request("session.view", {"session_id": sid})
        print("  in the view:", bid in str(view), "view keys:", sorted(view.keys()))

        print("an HTTP request through it:")
        print(" ", await stream(url, c, sid, bid, "a", [b"GET /hello HTTP/1.1\r\nHost: x\r\n\r\n"]))
        print("the same connection name again:")
        print(" ", await stream(url, c, sid, bid, "a", [b"GET /again HTTP/1.1\r\nHost: x\r\n\r\n"]))
        print("two connections at once:")
        print(" ", await asyncio.gather(
            stream(url, c, sid, bid, "b", [b"GET /b HTTP/1.1\r\nHost: x\r\n\r\n"]),
            stream(url, c, sid, bid, "c", [b"GET /c HTTP/1.1\r\nHost: x\r\n\r\n"])))

        print("a half-close, then the answer:")
        cid = await dial("127.0.0.1", count_port)
        print(" ", await stream(url, c, sid, cid, "a", [b"x" * 65536, b"y" * 1000], half_close=True))
        print("no half-close:")
        print(" ", await stream(url, c, sid, cid, "b", [b"x" * 10], wait=2))
        print("a message of 65537 bytes:")
        print(" ", await stream(url, c, sid, cid, "c", [b"x" * 65537], half_close=True))
        print("  info:", await c.block_call(sid, cid, "info", creator=TUNNEL))

        print("a port nothing listens on:")
        counter.close()
        await counter.wait_closed()
        print(" ", await stream(url, c, sid, cid, "d", [b"x"]))
        print("a name that does not resolve:")
        nid = await dial("no-such-host.invalid", 80)
        print(" ", await stream(url, c, sid, nid, "a", [b"x"]))
        print("the name localhost:")
        lid = await dial("localhost", web_port)
        print(" ", await stream(url, c, sid, lid, "a", [b"GET /localhost HTTP/1.1\r\nHost: x\r\n\r\n"]))

        print("a second client, which does not own the tunnel:")
        other = Control(url, name="rax-probe-other")
        await other.connect(REVISION)
        await other.request("session.attach", {"session_id": sid})
        print(" ", await stream(url, other, sid, bid, "z", [b"GET /other HTTP/1.1\r\nHost: x\r\n\r\n"]))
        print("  after it takes the tunnel:")
        print("  own_block:", await other.request("session.own_block", {"session_id": sid, "block_ids": [bid], "mode": "take"}))
        print(" ", await stream(url, other, sid, bid, "z", [b"GET /taken HTTP/1.1\r\nHost: x\r\n\r\n"]))
        await other.close()

        print("the owner's connection drops, and it comes back as the same client:")
        token = c.reconnect_token
        await c.drop()
        again = Control(url, name="rax-probe", reconnect_token=token)
        w = await again.connect(REVISION)
        print("  same client:", w["client"]["id"] == me)
        await again.request("session.attach", {"session_id": sid})
        print("  info:", await again.block_call(sid, lid, "info", creator=TUNNEL))
        print(" ", await stream(url, again, sid, lid, "b", [b"GET /resumed HTTP/1.1\r\nHost: x\r\n\r\n"]))
        c = again

        print("it comes back as a new client:")
        await c.drop()
        new = Control(url, name="rax-probe")
        w = await new.connect(REVISION)
        print("  same client:", w["client"]["id"] == me)
        await new.request("session.attach", {"session_id": sid})
        blocks = (await new.request("session.list_blocks", {"session_id": sid}))["blocks"]
        print("  list_blocks:", [{k: b.get(k) for k in ("label", "flavor", "placement", "owner")} for b in blocks if b["block_id"] == lid])
        print(" ", await stream(url, new, sid, lid, "c", [b"GET /new HTTP/1.1\r\nHost: x\r\n\r\n"]))
        c = new

        print("closing a tunnel:")
        print(" ", await c.request("block.close", {"session_id": sid, "block_id": lid}))
        for e in await c.drain_events(0.5):
            print("  event:", e["payload"])
        print("  a stream to the closed tunnel:")
        print(" ", await stream(url, c, sid, lid, "c", [b"x"]))
    finally:
        await c.request("session.destroy", {"session_id": sid})
        await c.close()
        web.close()


if __name__ == "__main__":
    asyncio.run(main(sys.argv[1]))
